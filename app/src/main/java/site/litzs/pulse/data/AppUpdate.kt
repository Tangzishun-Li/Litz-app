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
        mutable.value = UpdateStatus(checking = true)
        scope.launch {
            mutable.value = try {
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
            catch (_: Exception) { UpdateStatus(note = "暂时无法获取正式版本，请检查 GitHub 连接。") }
        }
    }

    @Synchronized fun pause() {
        task?.pause()
    }

    @Synchronized fun download(context: Context) {
        val previous = state.value
        val release = previous.release ?: return
        if (previous.checking || previous.fetching) return
        val app = context.applicationContext
        val transfer = ReleaseDownload(app.cacheDir, release)
        task = transfer
        mutable.value = previous.copy(fetching = true, note = "", file = null)
        scope.launch {
            val next = try {
                val file = transfer.fetch(
                    progress = { bytes -> mutable.update { it.copy(bytes = bytes) } },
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
