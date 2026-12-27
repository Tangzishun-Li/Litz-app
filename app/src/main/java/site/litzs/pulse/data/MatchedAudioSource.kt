package site.litzs.pulse.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Call
import okhttp3.Request

internal class MatchedUnavailable : IOException("两条同曲线路均未返回有效音频")
internal class MatchedInterrupted(val online: Boolean) : IOException("同曲播放中断")

/** Created by the local resolver only. Each side constructs its own independent request. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class MatchedPlan(
    val entry: String,
    val allowRace: Boolean,
    val fallback: Boolean?,
    val check: () -> Unit,
    val request: (online: Boolean, calls: Call.Factory) -> DataSpec,
    val report: (online: Boolean) -> Unit,
)

/** Two opens, no probe/re-download. The first source with a valid audio prefix is retained
 * for this occurrence. A seek or loader retry may only reopen that same representation.
 * Neither side is ever supplied the other side's URL, HTTP body or headers. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class MatchedAudioSource(
    private val ordinary: DataSource,
    private val http: Call.Factory,
    private val source: (Call.Factory) -> DataSource,
) : DataSource by ordinary {
    private val listeners = mutableSetOf<TransferListener>()
    private var ordinaryBytes = false
    private var ordinaryPlan: MatchedPlan? = null
    private var pin: Boolean? = null
    private var entry: String? = null
    private var active: Branch? = null
    private var spec: DataSpec? = null
    private var plan: MatchedPlan? = null

    private inner class Branch(val online: Boolean) : Call.Factory {
        private var canceled = false
        private var call: Call? = null
        val input = source(this)
        var size = C.LENGTH_UNSET.toLong()
        private val prefix = ByteArray(16)
        private var used = prefix.size

        @Synchronized override fun newCall(request: Request): Call {
            if (canceled) throw InterruptedIOException()
            return http.newCall(request).also { call = it }
        }

        @Synchronized fun cancel() {
            canceled = true
            call?.cancel()
        }

        fun open(candidate: MatchedPlan, verify: Boolean) {
            candidate.check()
            val request = candidate.request(online, this)
            candidate.check()
            size = input.open(request)
            if (!verify) return
            val type = input.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }
                ?.value?.singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
            if (type != null && !type.startsWith("audio/") && type != "application/octet-stream")
                throw IOException()
            var n = 0
            while (n < prefix.size) {
                val count = input.read(prefix, n, prefix.size - n)
                if (count <= 0) throw IOException()
                n += count
            }
            if (!playablePrefix(prefix)) throw IOException()
            used = 0
            candidate.check()
        }

        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (used == prefix.size) return input.read(buffer, offset, length)
            val count = minOf(prefix.size - used, length)
            prefix.copyInto(buffer, offset, used, used + count)
            used += count
            return count
        }
    }

    private fun first(plan: MatchedPlan): Branch {
        val result = CompletableFuture<Branch>()
        val remaining = AtomicInteger(2)
        val branches = listOf(Branch(false), Branch(true))
        var winner: Branch? = null
        try {
            for (branch in branches) Dispatchers.IO.asExecutor().execute {
                var retained = false
                try {
                    branch.open(plan, true)
                    retained = result.complete(branch)
                } catch (_: Exception) {
                    // Do not propagate requests, credentials or a private upstream message.
                } finally {
                    if (remaining.decrementAndGet() == 0) result.completeExceptionally(MatchedUnavailable())
                    if (!retained) runCatching { branch.input.close() }
                }
            }
            val ready = result.get(6, TimeUnit.SECONDS)
            plan.check()
            winner = ready
            return ready
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (_: Exception) {
            plan.check()
            throw MatchedUnavailable()
        } finally {
            result.cancel(false)
            branches.filterNot { it === winner }.forEach { it.cancel() }
            // A ready worker handed over ownership just before a cancellation.
            if (winner == null && !result.isCompletedExceptionally)
                runCatching { result.join().input.close() }
        }
    }

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        ordinary.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val next = dataSpec.customData as? MatchedPlan
        if (next == null) {
            if (pin != null) throw AudioRouteChanged()
            return ordinary.open(dataSpec)
        }
        if (entry != null && entry != next.entry) {
            // A new decoder occurrence is independent even if the recording ID is identical.
            pin = null
            ordinaryBytes = false
        }
        entry = next.entry
        if (ordinaryBytes || pin == null && !next.allowRace && next.fallback == null) {
            // Opening a probe alone does not pin the decoder. Once it has received ordinary
            // bytes, a seek must keep that relay and confirm its new, held receipt.
            next.check()
            val size = ordinary.open(next.request(false, http))
            next.check()
            ordinaryPlan = next
            if (next.allowRace) next.report(false)
            return size
        }
        val race = pin == null && next.allowRace && next.fallback == null && dataSpec.position == 0L &&
            dataSpec.length == C.LENGTH_UNSET.toLong()
        listeners.forEach { it.onTransferInitializing(this, dataSpec, true) }
        val branch = if (race) first(next) else Branch(pin ?: next.fallback ?: false).also {
            try { it.open(next, pin == null && dataSpec.position == 0L && dataSpec.length < 0L) } catch (e: Exception) {
                it.cancel()
                runCatching { it.input.close() }
                next.check()
                if (e is InterruptedIOException && Thread.currentThread().isInterrupted) throw e
                if (next.fallback == null && pin != null) throw MatchedInterrupted(it.online)
                throw MatchedUnavailable()
            }
        }
        active = branch
        pin = branch.online
        spec = dataSpec
        plan = next
        next.report(branch.online)
        listeners.forEach { it.onTransferStart(this, dataSpec, true) }
        return branch.size
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val chosen = active
        if (chosen == null) {
            ordinaryPlan?.check?.invoke()
            val count = ordinary.read(buffer, offset, length)
            ordinaryPlan?.check?.invoke()
            if (count > 0) ordinaryBytes = true
            return count
        }
        if (length == 0) return 0
        val request = requireNotNull(spec)
        val guard = requireNotNull(plan)
        guard.check()
        val count = try { chosen.read(buffer, offset, length) } catch (_: IOException) {
            guard.check()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (guard.fallback != null) throw MatchedUnavailable()
            throw MatchedInterrupted(chosen.online)
        }
        guard.check()
        if (count > 0) listeners.forEach { it.onBytesTransferred(this, request, true, count) }
        return count
    }

    override fun getUri(): Uri? = spec?.uri ?: ordinary.uri
    override fun getResponseHeaders(): Map<String, List<String>> {
        val chosen = active ?: return ordinary.responseHeaders
        return chosen.input.responseHeaders.filterKeys {
            it.lowercase() in setOf("content-type", "content-length", "content-range", "accept-ranges")
        }
    }

    override fun close() {
        val chosen = active ?: run {
            ordinaryPlan = null
            return ordinary.close()
        }
        val previous = requireNotNull(spec)
        active = null
        spec = null
        plan = null
        try { chosen.input.close() } finally { listeners.forEach { it.onTransferEnd(this, previous, true) } }
    }
}
