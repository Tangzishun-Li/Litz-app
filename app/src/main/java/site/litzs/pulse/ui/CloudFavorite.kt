package site.litzs.pulse.ui

import android.widget.Toast
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

internal const val CLOUD_HEART_HINT =
    "已在网易云「我喜欢的音乐」中。网易云红心由网易云账号管理、本应用只读；本机收藏本机写入，开启收藏同步后匹配项可跨设备同步，取消本机收藏不会改动它。"

internal class CloudFavorite(
    val readOnly: Boolean,
    val local: Boolean,
    val enabled: Boolean,
    val changeLocal: () -> Unit,
    private val explain: () -> Unit,
    val offline: Boolean = false,
    val failed: Boolean = false,
    val retry: (() -> Unit)? = null,
) {
    val liked get() = readOnly || local
    val description get() = if (readOnly) "网易云红心" else "本机收藏"
    val action get() = when {
        readOnly -> "已在网易云红心"
        local -> "移出本机收藏"
        else -> "加入本机收藏"
    }
    val statusNote get() = when {
        failed -> "保存本机收藏失败（本机写入未完成；开启收藏同步后匹配项可跨设备；网易云红心只读（网易云红心不变））；请重试。"
        offline -> "离线或核对失败：显示上次核对的网易云红心（只读）；本机收藏本机写入并可离线使用；开启收藏同步后匹配项可跨设备。重试只重新核对红心。"
        readOnly -> "写入位置：网易云账号「我喜欢的音乐」（本应用只读，取消请在网易云操作）；本机收藏本机写入，开启收藏同步后匹配项可跨设备同步；取消不影响网易云红心。"
        else -> "写入位置：本机收藏库（本机写入，离线可用）；开启收藏同步后，匹配的收藏记录可跨设备同步；网易云红心仍只读且不会改动。"
    }

    fun toggle() {
        if (!enabled) return
        if (readOnly) {
            if (offline) retry?.invoke() else explain()
        } else changeLocal()
    }
}

/** Use a provider key or exactly one verified NAS link. Display names are not identities. */
internal fun Track.cloudSongKey(verified: Map<String, String>): String? {
    if (!song) return null
    val id = when {
        onNas -> verified.entries.singleOrNull { it.value == key }?.key
        source == "netease" && document.isEmpty() -> key
        else -> null
    }
    return id?.takeIf { it.matches(Regex("[a-f0-9]{24}")) }
}

internal suspend fun AccountLibrary.refreshHeartsQuietly() {
    try { syncHearts() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) {
        // Passive lookups do not interrupt playback. Explicit reloading in the playlist shows
        // errors and keeps the last complete snapshot if the connection was interrupted.
    }
}

@Composable
internal fun rememberCloudFavorite(
    pairing: Pairing?, track: Track, account: AccountLibrary? = null,
): CloudFavorite {
    val app = LocalContext.current.applicationContext
    val route by ServiceProfile.revision.collectAsStateWithLifecycle()
    val nas by NasAccess.changes.collectAsStateWithLifecycle()
    val links by DownloadReview.revision.collectAsStateWithLifecycle()
    val catalog by ListeningLibrary.catalogRevision.collectAsStateWithLifecycle()
    val api = account ?: remember(pairing, route) {
        if (Seoul.supports(pairing)) AccountLibrary(app, pairing) else null
    }
    // Keep the verified receipt map across consecutive NAS songs. A route or receipt
    // revision immediately drops the old map before the background read starts.
    val needsReceipts = api != null && track.onNas
    val pointers = key(api, route, nas, links, needsReceipts) {
        val receipts by produceState(emptyMap<String, String>()) {
            if (needsReceipts) {
                value = try {
                    withContext(Dispatchers.IO) {
                        DownloadReview.cloudPointers(app, NasAccess.library(app))
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyMap() }
            }
        }
        receipts
    }
    val key = remember(track.key, track.source, track.kind, track.document, pointers) {
        track.cloudSongKey(pointers)
    }
    var syncOffline by remember(api, key) { mutableStateOf(false) }
    var syncTick by remember(api, key) { mutableIntStateOf(0) }
    // Reuse an in-flight sync while skipping songs. There is no per-track HTTP request.
    LaunchedEffect(api, key != null, syncTick) {
        if (key != null && api != null) {
            syncOffline = try {
                api.syncHearts()
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
        }
    }
    val hearts = api?.cache?.hearts?.collectAsStateWithLifecycle()?.value.orEmpty()
    val cloud = key != null && key in hearts
    var liked by remember(track.key) { mutableStateOf<Boolean?>(null) }
    var saving by remember(track.key) { mutableStateOf(false) }
    var failed by remember(track.key) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(track.key, catalog, saving) {
        if (!saving) liked = try {
            ListeningLibrary.lookup(app, track.key)?.liked == true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }
    val currentKey by rememberUpdatedState(track.key)
    fun notice(text: String) {
        runCatching {
            val show = Runnable {
                if (!scope.isActive || currentKey != track.key || !Part.MUSIC.enabled(app)) return@Runnable
                runCatching { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
            }
            val main = Looper.getMainLooper()
            if (Looper.myLooper() == main) show.run()
            else Handler(main).post(show)
        }
    }
    fun changeLocal() {
        val previous = liked
        if (previous != null && !saving && Part.MUSIC.enabled(app)) {
            saving = true
            failed = false
            scope.launch {
                val saved = try {
                    ListeningLibrary.like(app, track, !previous)
                    true
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    false
                }
                finally { saving = false }
                if (saved) {
                    liked = !previous
                    failed = false
                    notice(
                        if (!previous) "已加入本机收藏（本机写入，离线可用；开启收藏同步后匹配项可跨设备；网易云红心只读且不改）"
                        else "已移出本机收藏（本机写入；开启收藏同步后匹配项可跨设备；网易云红心只读且不变）",
                    )
                } else {
                    failed = true
                    notice("保存本机收藏时出错，请重试（仅重试本机收藏）")
                }
            }
        }
    }
    return CloudFavorite(
        cloud, liked == true, !saving && (cloud || liked != null),
        changeLocal = { changeLocal() },
        explain = { notice(CLOUD_HEART_HINT) },
        offline = syncOffline,
        failed = failed,
        retry = {
            if (failed) changeLocal() else syncTick++
        },
    )
}
