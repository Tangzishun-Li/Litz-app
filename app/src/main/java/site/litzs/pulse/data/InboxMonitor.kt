package site.litzs.pulse.data

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import site.litzs.pulse.reader.digest

internal enum class ReceiptState(val label:String, val retry:Boolean=false) {
    INDEX("等待飞牛建立索引",true), READY("已关联 · 飞牛播放"),
    CHOOSE("请选择录音版本"), WIFI("等待 Wi-Fi",true), UNREACHABLE("暂时连不上 · 稍后核对",true),
    AUTH("请检查飞牛登录与播放权限"), PAUSED("等待核对"), DETACHED("已手动解除关联")
}

/** Track just the IDs the owner queued. Never submit a new download or scan a disk.
 * The worker input contains no endpoint, title, NAS path, or access key. */
internal object InboxMonitor {
    private const val JOB="music-receipts"
    private const val FLAG="followReceipts"
    private val generation=java.util.concurrent.atomic.AtomicInteger(0)
    val revision=MutableStateFlow(0L)
    fun enabled(c:Context)=Part.MUSIC.enabled(c) && MusicRoutes.prefs(c).getBoolean(FLAG,true)
    fun toggle(c:Context,value:Boolean) {
        MusicRoutes.prefs(c).edit().putBoolean(FLAG,value).apply()
        revision.update {it+1}
        if(!value) stop(c)
    }
    fun stop(c:Context) {
        generation.incrementAndGet()
        WorkManager.getInstance(c).cancelUniqueWork(JOB)
        prefs(c).edit().clear().apply()
    }
    private fun prefs(c:Context)=c.getSharedPreferences("pending-music-checks",0)
    private fun account(c:Context,p:Pairing):String? {
        val owners=NasAccess.library(c).map {it.identity}.sorted()
        return if(owners.isEmpty())null else digest(PhoneIdentity.EDGE+"|"+p.url+"|"+p.token+"|"+owners.joinToString("|"))
    }
    private fun token(scope:String,id:String)=digest(scope+"|"+id)
    private const val AGE=24L*3600*1000
    private fun pending(c:Context,scope:String):Set<String> {
        val storage=prefs(c)
        if(storage.getString("owner",null)!=scope)return emptySet()
        val now=System.currentTimeMillis()
        val editor=storage.edit()
        val valid=storage.all.mapNotNull { (key,value) ->
            if(value !is Long)null else if(now-value in 0L..AGE)key else {editor.remove(key);null}
        }
        editor.apply()
        return valid.toSet()
    }
    suspend fun submitted(c:Context,p:Pairing?,keys:List<String>,remove:Boolean=false)=withContext(Dispatchers.IO) {
        if (p==null || keys.isEmpty() || !enabled(c))return@withContext
        val stamp=account(c,p)?:return@withContext
        val storage=prefs(c)
        val edit=storage.edit()
        if(storage.getString("owner",null)!=stamp)edit.clear()
        edit.putString("owner",stamp)
        keys.distinct().take(100).forEach { key ->
            if (remove) edit.remove(token(stamp,key)) else edit.putLong(token(stamp,key),System.currentTimeMillis())
        }
        if(!enabled(c))return@withContext
        edit.apply()
        if(remove)return@withContext
        val request=OneTimeWorkRequestBuilder<MusicReceiptWorker>()
            .setInitialDelay(24,TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,35,TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag("part-MUSIC").build()
        WorkManager.getInstance(c).enqueueUniqueWork(JOB,ExistingWorkPolicy.REPLACE,request)
    }

    suspend fun check(c:Context,attempt:Int):Boolean=withContext(Dispatchers.IO) {
        val epoch=generation.get()
        if(!enabled(c))return@withContext false
        val p=SettingsRepository(c).current().pairing?:return@withContext false
        val stamp=account(c,p)?:return@withContext false
        val profile=NasAccess.browse(c)?:return@withContext false
        val expected=pending(c,stamp)
        if(expected.isEmpty())return@withContext false
        MusicRoutes.ensureNetwork(c)
        val api=NasMusic(profile)
        var count=0
        // A full page contains 80 entries. Follow only new receipts, bounded per wakeup.
        for (page in 0..3) {
            ensureActive()
            if (!enabled(c) || generation.get()!=epoch || stamp!=prefs(c).getString("owner",null))return@withContext false
            val response=Station.call(p,"/music/library",JSONObject().put("group","done").put("page",page))
            for (song in Track.parse(response)) {
                ensureActive()
                val key=token(stamp,song.key)
                if (key !in expected || !song.song || song.state!="done")continue
                if (generation.get()!=epoch || !enabled(c) || stamp!=account(c,p))return@withContext false
                val state=DownloadReview.automatic(c,api,song)
                if(!state.retry)prefs(c).edit().remove(key).apply()
                if(state==ReceiptState.WIFI || state==ReceiptState.UNREACHABLE || state==ReceiptState.AUTH)
                    return@withContext state.retry
                if(++count>=20)break
            }
            if(count>=20 || !response.optBoolean("more"))break
        }
        if(pending(c,stamp).isEmpty())return@withContext false
        attempt<11
    }
}

class MusicReceiptWorker(c:Context,params:WorkerParameters):CoroutineWorker(c,params) {
    override suspend fun doWork():Result {
        if (runAttemptCount>11 || !InboxMonitor.enabled(applicationContext))return Result.success()
        val later=try { withTimeoutOrNull(110_000) { InboxMonitor.check(applicationContext,runAttemptCount) } ?: true }
            catch(e:CancellationException){throw e}
            catch(_:Exception){true}
        return if (later && runAttemptCount<11 && InboxMonitor.enabled(applicationContext))Result.retry() else Result.success()
    }
}
