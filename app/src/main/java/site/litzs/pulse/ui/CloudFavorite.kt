package site.litzs.pulse.ui

import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

internal const val CLOUD_HEART_HINT = "已在网易云「我喜欢的音乐」中，如需取消红心请在网易云操作"

internal class CloudFavorite(
    val readOnly: Boolean,
    val local: Boolean,
    val enabled: Boolean,
    val changeLocal: () -> Unit,
    private val explain: () -> Unit,
) {
    val liked get() = readOnly || local
    val description get() = if (readOnly) "网易云红心" else "本机收藏"
    val action get() = when {
        readOnly -> "已在网易云红心"
        local -> "移出本机收藏"
        else -> "加入本机收藏"
    }

    fun toggle() {
        if (!enabled) return
        if (readOnly) explain() else changeLocal()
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
    // Reuse an in-flight sync while skipping songs. There is no per-track HTTP request.
    LaunchedEffect(api, key != null) {
        if (key != null && api != null) api.refreshHeartsQuietly()
    }
    val hearts = api?.cache?.hearts?.collectAsStateWithLifecycle()?.value.orEmpty()
    val cloud = key != null && key in hearts
    var liked by remember(track.key) { mutableStateOf<Boolean?>(null) }
    var saving by remember(track.key) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(track.key, catalog, saving) {
        if (!saving) liked = try {
            ListeningLibrary.lookup(app, track.key)?.liked == true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }
    fun notice(text: String) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
    return CloudFavorite(cloud, liked == true, !saving && (cloud || liked != null), changeLocal = {
        val previous = liked
        if (previous != null && !saving && Part.MUSIC.enabled(app)) {
            saving = true
            scope.launch {
                try {
                    ListeningLibrary.like(app, track, !previous)
                    liked = !previous
                    if (!previous && key != null) notice("已加入本机收藏")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { notice("保存本机收藏时出错，请重试") }
                finally { saving = false }
            }
        }
    }, explain = { notice(CLOUD_HEART_HINT) })
}
