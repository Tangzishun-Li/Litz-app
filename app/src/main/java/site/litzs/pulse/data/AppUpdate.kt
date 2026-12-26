package site.litzs.pulse.data

import android.content.Context
import java.io.File
import site.litzs.pulse.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class PreviewStatus(
    val choices: List<Release> = emptyList(),
    val loading: Boolean = false,
    val queried: Boolean = false,
    val unavailable: Boolean = false,
    val issue: String = "",
)

internal data class UpdateStatus(
    val release: Release? = null,
    val bytes: Long = 0,
    val checking: Boolean = false,
    val fetching: Boolean = false,
    val file: File? = null,
    val note: String = "",
    val route: String = "",
    val canSwitch: Boolean = false,
    val connected: Boolean = false,
)

/** Manual transfers survive tab changes and activity recreation. No startup worker.
 * After process death a new check obtains fresh release metadata before any resume.
 */
internal object AppUpdate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(UpdateStatus())
    val state = mutable.asStateFlow()
    private var task: ReleaseDownload? = null
    private val catalog = MutableStateFlow(PreviewStatus())
    val previews = catalog.asStateFlow()

    @Synchronized fun browse(context: Context) {
        val previous = catalog.value
        if (previous.loading || mutable.value.fetching || mutable.value.checking) return
        val network = context.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        catalog.value = previous.copy(loading = true, unavailable = false, issue = "")
        scope.launch {
            val next = try {
                if (network != null && network.activeNetwork == null) throw java.io.IOException("offline")
                PreviewStatus(Releases.previews(), queried = true)
            } catch (e: CancellationException) { throw e }
            catch (e: ReleaseBlocked) { PreviewStatus(queried = true, unavailable = true, issue = e.reason) }
            catch (_: Exception) { previous.copy(loading = false, queried = true, unavailable = true, issue = "") }
            synchronized(this@AppUpdate) {
                val selected = mutable.value.release
                if (selected?.channel != null && !next.unavailable && selected !in next.choices)
                    mutable.value = UpdateStatus(note = "预览列表已更新，请重新选择版本。")
                catalog.value = next
            }
        }
    }

    /** Only the explicit confirmation in the preview picker may start lateral downloads. */
    @Synchronized fun choosePreview(context: Context, release: Release) {
        if (catalog.value.loading || catalog.value.unavailable || release.channel == null || release !in catalog.value.choices ||
            mutable.value.fetching || mutable.value.checking) return
        if (!release.eligibleFrom(BuildConfig.VERSION_NAME)) return
        val amount = ReleaseDownload(context.applicationContext.cacheDir, release).present()
        mutable.value = UpdateStatus(release, amount)
        download(context)
    }

    @Synchronized fun check(context: Context) {
        if (mutable.value.fetching || mutable.value.checking || catalog.value.loading) return
        val cache = context.applicationContext.cacheDir
        val connectivity = context.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        mutable.value = UpdateStatus(checking = true)
        scope.launch {
            mutable.value = try {
                // A VPN or a private route may be working without Android's validated
                // Internet flag. Only skip the two remote attempts if there is no route.
                if (connectivity != null && connectivity.activeNetwork == null) {
                    mutable.value = UpdateStatus(note = "暂时无法获取正式版本，当前没有网络连接。")
                    return@launch
                }
                val r = Releases.latest()
                if (r == null) UpdateStatus(note = "暂未发现更高的正式版本")
                else {
                    val amount = ReleaseDownload(cache, r).present()
                    UpdateStatus(r, amount, note = when (amount) {
                        r.bytes -> "安装包已下载，校验后可安装"
                        0L -> "发现可用版本"
                        else -> "发现上次下载的部分文件，可继续下载"
                    })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ReleaseBlocked) { UpdateStatus(note = e.reason) }
            catch (_: Exception) { UpdateStatus(note = "暂时无法获取正式版本，请检查网络后重试。") }
        }
    }

    @Synchronized fun switchRoute() { task?.next() }

    @Synchronized fun pause() {
        task?.pause()
    }

    @Synchronized fun download(context: Context) {
        val previous = state.value
        val release = previous.release ?: return
        if (previous.checking || previous.fetching || catalog.value.loading) return
        if (release.channel != null && (catalog.value.unavailable || release !in catalog.value.choices)) return
        val app = context.applicationContext
        val mirror = ServiceProfile.routes.takeIf { it.ready }?.let { routes ->
            { PhoneIdentity.request(routes.edge, "/updates/apk/" + release.digest) }
        }
        val transfer = ReleaseDownload(app.cacheDir, release, server=mirror,
            onRoute={ source, index, total ->
                mutable.update { it.copy(route=source.title,canSwitch=index<total,connected=false,
                    note=(if(index>1) "已切换到" else "正在连接") + source.title + "（$index/$total）") }
            })
        task = transfer
        mutable.value = previous.copy(fetching = true, note = "准备下载", file = null,
            connected = false, canSwitch = false, route = "")
        scope.launch {
            val next = try {
                val file = transfer.fetch(
                    progress = { bytes -> mutable.update {
                        if (bytes > it.bytes) it.copy(bytes=bytes,connected=true,note="下载线路  " + it.route)
                        else it.copy(bytes=bytes)
                    } },
                    verifyPackage = { Releases.verify(app, it, release.name,
                        previewSelected = release.channel != null, expectedCode = release.versionCode) },
                )
                val saved = try {
                    UpdatePoints.save(app)
                    true
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                when {
                    saved -> UpdateStatus(release, release.bytes, file = file, note = "校验通过，已保存更新前的设置")
                    release.channel != null -> UpdateStatus(release, release.bytes,
                        note = "设置恢复点创建失败，已暂停切换。请检查存储空间后再校验。")
                    else -> UpdateStatus(release, release.bytes, file = file, note = "校验通过，未能建立恢复点，请先导出备份")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: ReleaseMismatch) {
                UpdateStatus(release, note = "文件内容、版本或签名不一致，已移除异常文件，请重新检查更新。")
            } catch (_: Exception) {
                val saved = transfer.present()
                UpdateStatus(release, saved, note = when {
                    transfer.paused -> "下载已暂停"
                    saved > 0 -> "下载中断，已保留进度。检查网络和存储空间后可继续。"
                    else -> "未能下载，请检查网络和存储空间。"
                })
            }
            synchronized(this@AppUpdate) {
                task = null
                mutable.value = next
            }
        }
    }
}
