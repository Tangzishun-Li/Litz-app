package site.litzs.pulse.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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

    @Synchronized fun check(context: Context) {
        if (mutable.value.fetching || mutable.value.checking) return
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
        if (previous.checking || previous.fetching) return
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
                    verifyPackage = { Releases.verify(app, it, release.name) },
                )
                val note = try {
                    UpdatePoints.save(app)
                    "校验通过，已保存更新前的设置"
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { "校验通过，未能建立恢复点，请先导出备份" }
                UpdateStatus(release, release.bytes, file = file, note = note)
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
