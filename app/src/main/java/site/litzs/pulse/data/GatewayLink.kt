package site.litzs.pulse.data

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

internal fun interface GatewaySource {
    suspend fun read(): GatewayResult
}

internal class GatewayLink(
    private val current: suspend () -> Boolean,
    private val delivery: Boolean = false,
    private val request: () -> Call,
) : GatewaySource {
    override suspend fun read(): GatewayResult = withContext(Dispatchers.IO) {
        try {
            if (!current()) return@withContext GatewayIssue.UNVERIFIED
            currentCoroutineContext().ensureActive()
            val result = await(request())
            currentCoroutineContext().ensureActive()
            when {
                !current() -> GatewayIssue.UNVERIFIED
                result == GatewayIssue.UNVERIFIED -> result.also { deliveryEvidence.reset() }
                result is GatewayDelivery && !accept(result) -> DeliveryIssue.OLDER
                else -> result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            GatewayIssue.OFFLINE
        } catch (_: Exception) {
            GatewayIssue.UNVERIFIED
        }
    }

    private suspend fun await(call: Call): GatewayResult = suspendCancellableCoroutine { wait ->
        wait.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                wait.resumeWith(Result.success(GatewayIssue.OFFLINE))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (delivery) require(it.request.url == call.request().url &&
                            it.priorResponse == null && it.cacheResponse == null)
                        decode(it, delivery)
                    }
                } catch (_: IOException) {
                    GatewayIssue.OFFLINE
                } catch (_: Exception) {
                    GatewayIssue.INVALID
                }
                wait.resumeWith(Result.success(result))
            }
        })
    }

    companion object {
        private const val LIMIT = 256L * 1024

        private var generation = -1L
        private var order = DeliveryOrder()

        @Synchronized private fun accept(snapshot: GatewayDelivery): Boolean {
            val current = ServiceProfile.revision.value
            if (generation != current) {
                generation = current
                order = DeliveryOrder()
            }
            return order.accept(snapshot)
        }

        fun from(context: Context, settings: SettingsState, delivery: Boolean = false): GatewayLink? {
            val profile = settings.pairing ?: return null
            if (settings.localOnly || !settings.servicesReady || !Seoul.supports(profile)) return null
            val app = context.applicationContext
            val repo = SettingsRepository(app)
            val routes = ServiceProfile.routes
            return GatewayLink({
                Part.DEVICES.enabled(app) && repo.registered() && repo.current().let {
                    it.servicesReady && !it.localOnly && it.pairing == profile
                } && routes === ServiceProfile.routes && profile.url.trimEnd('/') == routes.hub
            }, delivery) { if (delivery) Seoul.deliveryCall(routes) else Seoul.gatewayCall(routes) }
        }

        private fun decode(response: Response, delivery: Boolean): GatewayResult {
            if (delivery) when (response.code) {
                204 -> return DeliveryIssue.EMPTY
                409 -> return DeliveryIssue.OLDER
                502, 503 -> return DeliveryIssue.UNREADABLE
            }
            when (response.code) {
                200 -> Unit
                401, 403 -> return GatewayIssue.UNVERIFIED
                404, 405, 501 -> return GatewayIssue.UNSUPPORTED
                503 -> return GatewayIssue.DISABLED
                in 300..399 -> return GatewayIssue.INVALID
                else -> return GatewayIssue.OFFLINE
            }
            val body = response.body
            val mime = body.contentType()
            require(mime?.type == "application" && mime.subtype == "json")
            val limit = if (delivery) 64L * 1024 else LIMIT
            require(body.contentLength() <= limit)
            val source = body.source()
            require(!source.request(limit + 1))
            val bytes = source.readByteArray()
            return try {
                val raw = bytes.decodeToString(throwOnInvalidSequence = true)
                if (delivery) DeliveryParser.parse(raw) else GatewayParser.parse(raw)
            } catch (_: Exception) {
                GatewayIssue.INVALID
            }
        }
    }
}
