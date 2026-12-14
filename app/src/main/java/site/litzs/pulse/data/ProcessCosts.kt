package site.litzs.pulse.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject

internal data class ProgramCost(val name: String,val cpu: Double,val bytes: Long,val count: Int)
internal data class HostCosts(val at: Long, val cached: Boolean,val total: Int,val skipped: Int,
    val ms: Int,val rows: List<ProgramCost>) {
    fun ordered(cpu: Boolean) = rows.sortedWith(
        if (cpu) compareByDescending<ProgramCost> { it.cpu }.thenByDescending { it.bytes }
        else compareByDescending<ProgramCost> { it.bytes }.thenByDescending { it.cpu }
    )
    companion object {
        fun parse(j: JSONObject): HostCosts {
            val array=j.getJSONArray("rows")
            require(array.length()<=18)
            val values=List(array.length()) { i ->
                val row=array.getJSONObject(i)
                val name=row.getString("name")
                val cpu=row.getDouble("cpu")
                val ram=row.getLong("ram")
                val count=row.getInt("count")
                require(name.length in 1..80 && name.isNotBlank() &&
                    name.none { it.isISOControl() || it in "/\\:=@?" || Character.getType(it)==Character.FORMAT.toInt() })
                require(cpu in 0.0..100.0 && ram in 0..(1L shl 55) && count in 1..1000000)
                ProgramCost(name,cpu,ram,count)
            }
            return HostCosts(j.getLong("at"),j.optBoolean("cached"),j.getInt("total"),
                j.getInt("skipped"),j.getInt("ms"),values).also {
                require(it.at>0 && it.total in values.size..1000000 && it.skipped in 0..1000000 && it.ms in 0..300000)
            }
        }
    }
}

internal object ProcessCosts {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(7,TimeUnit.SECONDS).build()
    fun route(id: String) = when {
        id=="windows" || id=="linux" -> PhoneIdentity.HUB
        id=="seoul" || id.matches(Regex("n[a-f0-9]{16}")) -> PhoneIdentity.EDGE
        else -> throw PulseServiceError("此设备未启用进程摘要")
    }
    suspend fun read(pair: Pairing?, id: String, active: () -> Boolean): HostCosts =
        withContext(Dispatchers.IO) {
            if (!Seoul.supports(pair)) throw PulseServiceError("请在连接设置中测试绑定状态")
            val base=route(id)
            val path="/processes/"+id
            val start=android.os.SystemClock.elapsedRealtime()
            do {
                currentCoroutineContext().ensureActive()
                if (!active() || route(id)!=base) throw CancellationException()
                val data=http.newCall(PhoneIdentity.request(base,path)).execute().use { r ->
                    if (r.code!=200) throw PulseServiceError(when(r.code) {
                        401,403 -> "手机签名未通过，请检查设备时间与连接"
                        404 -> "服务器尚未支持进程摘要，请更新服务"
                        409 -> "此主机未授权进程摘要。启动主机采集器时加上 --processes，再手动查看"
                        503 -> "主机暂时没有响应，请检查上次采样时间"
                        else -> "暂时无法取得进程摘要"
                    })
                    val bytes = r.peekBody(16385).bytes()
                    require(bytes.size in 1..16384)
                    JSONObject(bytes.decodeToString())
                }
                if (!data.optBoolean("waiting")) return@withContext HostCosts.parse(data)
                delay(2200)
            } while (android.os.SystemClock.elapsedRealtime()-start < 25000)
            throw PulseServiceError("这次没有收到主机回复，稍后可重新查看")
        }
}
