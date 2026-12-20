package site.litzs.pulse.rss

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** Serial, account-scoped local intent queue. Work runs off the main thread and survives page teardown;
 * account change, logout or module disable invalidates each task before it commits. */
internal object ReaderIntents {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val lanes = HashMap<String, Lane>()

    private class Lane {
        val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        var worker: Job? = null
        var pending = 0
    }

    fun lock(account: String): Mutex = synchronized(locks) {
        locks[account] ?: Mutex().also { locks[account] = it }
    }

    fun submit(account: String, task: suspend () -> Unit) {
        synchronized(lanes) {
            val lane = lanes[account] ?: Lane().also { lanes[account] = it }
            if (lane.worker?.isActive != true) lane.worker = scope.launch { drain(account, lane) }
            lane.pending++
            lane.queue.trySend(task)
        }
    }

    private suspend fun drain(account: String, lane: Lane) {
        while (true) {
            val task = lane.queue.receive()
            synchronized(lanes) { lane.pending-- }
            try {
                task()
            } catch (_: CancellationException) {
                // Account switch or disable cancels the intent; keep the lane usable for later work.
            } catch (_: Exception) {
                // Each task reports its own failure on the call site; never kill the account lane.
            }
            val exit = synchronized(lanes) {
                if (lane.pending == 0) {
                    if (lanes[account] === lane) lanes.remove(account)
                    lane.worker = null
                    true
                } else false
            }
            if (exit) return
        }
    }
}
