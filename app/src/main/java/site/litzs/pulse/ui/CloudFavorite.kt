package site.litzs.pulse.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

internal class CloudFavorite(
    val liked: Boolean,
    val available: Boolean,
    val enabled: Boolean,
    private val open: () -> Unit,
) {
    val description get() = if (liked) "已收藏" else "未收藏"
    val action get() = if (liked) "已在网易云收藏" else "去网易云收藏"
    fun toggle() { if (available && enabled) open() }
}

/** Only a direct tap may launch a song. Refresh the bound account once on return. */
@Composable
internal fun rememberNeteaseSong(
    api: AccountLibrary?, target: String? = null, onReturn: (() -> Unit)? = null,
): Pair<Boolean, (String) -> Unit> {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var opening by remember(api) { mutableStateOf(false) }
    // A rotation while the provider is foreground must not lose the one return
    // refresh. Save only an opaque, process-local generation marker.
    var pending by rememberSaveable(api) { mutableStateOf<String?>(null) }
    val current by rememberUpdatedState(target)
    val active by rememberUpdatedState(api)
    val refresh by rememberUpdatedState(onReturn)
    fun notice(message: String) {
        if (api === active && Part.MUSIC.enabled(c) && owner.lifecycle.currentState == Lifecycle.State.RESUMED)
            Toast.makeText(c, message, Toast.LENGTH_SHORT).show()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val marker = pending
        pending = null
        if (api != null && marker != null && Part.MUSIC.enabled(c)) {
            scope.launch {
                try {
                    val ticket = api.cache.ticket()
                    if (api.cache.returnMarker(ticket) != marker) return@launch
                    if (refresh != null) refresh?.invoke() else api.syncHearts(force = true)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { notice("收藏刷新失败，请稍后重试") }
            }
        }
    }
    fun openSong(key: String) {
        if (api == null || opening || !Part.MUSIC.enabled(c)) return
        opening = true
        scope.launch {
            try {
                val ticket = api.cache.ticket()
                val url = api.songPage(key)
                ensureActive()
                api.cache.verify(ticket)
                if (active !== api || current != target || !Part.MUSIC.enabled(c) ||
                    owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
                pending = api.cache.returnMarker(ticket)
                c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: CancellationException) { throw e }
            catch (_: NeteaseLoginRequired) {
                notice("请先授权网易云或更新音乐服务")
            } catch (e: Exception) {
                pending = null
                notice(if (e is PulseServiceError && e.message.orEmpty().contains("HTTP 404"))
                    "请更新音乐服务后再试" else "暂时无法打开歌曲，请在网易云中管理收藏")
            } finally { opening = false }
        }
    }
    return (!opening && api != null) to ::openSong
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
    LaunchedEffect(api, key != null) {
        if (key != null && api != null) api.refreshHeartsQuietly()
    }
    val hearts = api?.cache?.hearts?.collectAsStateWithLifecycle()?.value.orEmpty()
    val (ready, open) = rememberNeteaseSong(api, key)
    return CloudFavorite(key != null && key in hearts, key != null && api != null, ready) {
        if (key != null) open(key)
    }
}
