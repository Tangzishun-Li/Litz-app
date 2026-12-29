package site.litzs.pulse.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal enum class AiProvider(
    val id: String,
    val title: String,
    val requiresKey: Boolean,
    val info: String,
) {
    CODEX("codex-local", "Codex", false, "服务器 · 官方客户端自动查询"),
    DEEPSEEK("deepseek", "DeepSeek", true, "API 账户余额"),
    GO("opencode-go", "OpenCode Go", true, "5 小时、每周和每月额度"),
    GLM("glm", "GLM", true, "智谱国内个人 Coding Plan"),
    MINIMAX("minimax", "MiniMax", true, "国内 Token Plan · 剩余额度"),
    QWEN("qwen", "Qwen", false, "百炼个人套餐 · 官方控制台查看"),
    MIMO("mimo", "MiMo Token Plan", true, "小米国内个人 Token Plan 积分"),
}

internal val SettingsState.visibleSubscriptions
    get() = subscriptions.filterNot { it.id in hiddenSubscriptions }

internal fun providerReading(provider: AiProvider, body: JSONObject, at: Long): Subscription {
    val record = Subscription(provider.id, provider.title, "", measuredAt = at, source = "官方用量")
    fun remaining(used: Double): Double {
        require(used.isFinite() && used in 0.0..100.0) { "服务返回了无效的额度" }
        return 100 - used
    }
    fun instant(raw: String?) =
        raw?.takeIf { it.isNotBlank() && it != "null" }?.let { Instant.parse(it).epochSecond }
    return when (provider) {
        AiProvider.CODEX -> {
            val source = JSONObject(body.toString())
            if (!source.has("measuredAt") && source.has("measured_at")) {
                source.opt("measured_at")?.let { source.put("measuredAt", it) }
            }
            val missingTime = !source.has("measuredAt") || source.isNull("measuredAt")
            val candidate = JSONObject(source.toString())
            if (missingTime) candidate.put("measuredAt", 1L)
            val snapshot =
                JSONObject().put("version", 1).put("subscriptions", org.json.JSONArray().put(candidate))
            val parsed =
                importQuotaSnapshot(snapshot.toString())
                    .single()
                    .also { require(it.id == provider.id && it.windows.isNotEmpty()) }
            parsed
                .copy(
                    measuredAt = if (missingTime) null else parsed.measuredAt,
                    source = "官方用量 · 服务器",
                    name = provider.title,
                )
        }
        AiProvider.QWEN -> error("请在百炼个人控制台查看")
        AiProvider.MINIMAX -> {
            val rows =
                body.optJSONArray("model_remains") ?: error("未返回 MiniMax 套餐，请核对 Token Plan 密钥")
            val windows =
                buildList {
                        for (i in 0 until rows.length()) {
                            val item = rows.getJSONObject(i)
                            val name = item.optString("model_name").take(17)
                            for ((key, end, label) in
                                listOf(
                                    Triple("current_interval_remaining_percent", "end_time", "本期"),
                                    Triple(
                                        "current_weekly_remaining_percent",
                                        "weekly_end_time",
                                        "本周",
                                    ),
                                )) {
                                if (item.isNull(key)) continue
                                val pct = item.getDouble(key)
                                require(pct in 0.0..100.0)
                                val ts =
                                    item
                                        .optLong(end)
                                        .takeIf { it > 0 }
                                        ?.let { if (it > 100000000000L) it / 1000 else it }
                                add(
                                    QuotaWindow(
                                        if (rows.length() > 1) "$name $label" else label,
                                        pct,
                                        ts,
                                    )
                                )
                            }
                        }
                    }
                    .distinct()
                    .sortedBy { it.remaining }
                    .take(12)
            require(windows.isNotEmpty()) { "MiniMax 未返回明确的剩余百分比" }
            record.copy(windows = windows)
        }
        AiProvider.DEEPSEEK -> {
            val array = body.getJSONArray("balance_infos")
            val amounts =
                (0 until array.length())
                    .map { i ->
                        val b = array.getJSONObject(i)
                        val value = b.getString("total_balance")
                        val currency = b.getString("currency")
                        require(
                            value.toBigDecimalOrNull() != null &&
                                currency.matches(Regex("[A-Z]{3}"))
                        ) {
                            "服务返回了无效的余额"
                        }
                        value to currency
                    }
                    .sortedBy { it.second != "CNY" }
            val (amount, unit) = amounts.firstOrNull() ?: error("账户未返回余额")
            record.copy(
                balance = amount,
                currency = unit,
                providerDetail = amounts.drop(1).joinToString(" · ") { it.first + " " + it.second },
            )
        }
        AiProvider.GO -> {
            val usage = body.getJSONObject("usage")
            val windows =
                listOf("rolling" to "5h", "weekly" to "7d", "monthly" to "月度").mapNotNull {
                    (key, label) ->
                    usage.optJSONObject(key)?.let {
                        QuotaWindow(
                            label,
                            remaining(it.getDouble("percent")),
                            instant(it.optString("resetsAt")),
                        )
                    }
                }
            require(windows.isNotEmpty()) { "未返回 Go 额度" }
            record.copy(windows = windows)
        }
        AiProvider.MIMO -> {
            val quota = body.getJSONObject("quota")
            val total = quota.getLong("total_credits")
            val left = quota.getLong("remaining_credits")
            require(total > 0 && left in 0..total) { "套餐没有可用的积分周期" }
            val end = body.optJSONObject("period")?.optString("end_at").orEmpty()
            val reset =
                end.takeIf { it.isNotBlank() }
                    ?.let {
                        LocalDateTime.parse(it.replace(' ', 'T')).toEpochSecond(ZoneOffset.UTC)
                    }
            record.copy(
                windows = listOf(QuotaWindow("周期", 100.0 * left / total, reset)),
                providerDetail = "剩余 $left / $total 积分",
            )
        }
        AiProvider.GLM -> {
            val limits =
                body.optJSONObject("data")?.optJSONArray("limits") ?: error("未返回智谱个人套餐额度，请确认密钥所属平台")
            val windows =
                (0 until limits.length()).mapNotNull { i ->
                    val limit = limits.getJSONObject(i)
                    val label =
                        when (limit.optString("type")) {
                            "TOKENS_LIMIT" ->
                                if (
                                    (0 until limits.length()).count {
                                        limits.getJSONObject(it).optString("type") == "TOKENS_LIMIT"
                                    } == 1
                                )
                                    "5h"
                                else "Token 周期 ${i+1}"
                            "TIME_LIMIT" -> "MCP 月度"
                            else -> return@mapNotNull null
                        }
                    val raw = limit.optLong("nextResetTime").takeIf { it > 0 }
                    QuotaWindow(
                        label,
                        remaining(limit.getDouble("percentage")),
                        raw?.let { if (it > 100000000000L) it / 1000 else it },
                    )
                }
            require(windows.isNotEmpty()) { "未返回可识别的智谱额度周期" }
            record.copy(windows = windows)
        }
    }
}

private class QuotaKeys(ctx: Context) {
    private val dir = ctx.noBackupFilesDir

    private fun file(p: AiProvider) = AtomicFile(File(dir, "quota-" + p.id + ".bin"))

    fun configured(p: AiProvider) = file(p).baseFile.exists()

    private fun key(): SecretKey {
        val alias = "pulse.quota.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun read(p: AiProvider): String {
        val bytes = file(p).readFully()
        val ivLen = bytes.first().toInt()
        require(ivLen == 12 && bytes.size > ivLen + 1)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(1, 1 + ivLen)),
        )
        cipher.updateAAD(p.id.toByteArray())
        return cipher.doFinal(bytes, ivLen + 1, bytes.size - ivLen - 1).decodeToString()
    }

    fun write(p: AiProvider, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(p.id.toByteArray())
        val encrypted = cipher.doFinal(value.toByteArray())
        val f = file(p)
        val out = f.startWrite()
        try {
            out.write(cipher.iv.size)
            out.write(cipher.iv)
            out.write(encrypted)
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    fun remove(p: AiProvider) = file(p).delete()
}

internal class QuotaService(
    private val ctx: Context,
    private val readQuota: (Pairing?, String, String?) -> String = Seoul::read,
) {
    private val keys = QuotaKeys(ctx)
    private val repo = SettingsRepository(ctx)

    suspend fun codex() =
        withContext(Dispatchers.IO) {
            val scope = repo.quotaScope()
            val replace = repo.quotaFileEpochForReplacement(AiProvider.CODEX.id)
            codexLock.withLock {
                checkRefreshScope(scope)
                refreshReading(AiProvider.CODEX, scope, replaceFileEpoch = replace)
                Unit
            }
        }

    fun configured() = AiProvider.entries.filter { it.requiresKey && keys.configured(it) }.toSet()

    suspend fun connect(p: AiProvider, raw: String) =
        withContext(Dispatchers.IO) {
            require(p.requiresKey)
            val key = raw.trim()
            require(key.length in 1..4096 && key.all { it.code in 33..126 }) { "请输入有效的 API Key" }
            val scope = repo.quotaScope()
            val replace = repo.quotaFileEpochForReplacement(p.id)
            lock.withLock {
                checkRefreshScope(scope)
                val record = fetch(p, scope, key)
                checkRefreshScope(scope)
                val hadKey = keys.configured(p)
                val previousKey = if (hadKey) runCatching { keys.read(p) }.getOrNull() else null
                keys.write(p, key)
                val saved = repo.saveProviderReading(
                    record, scope, newCredential = previousKey != key, replaceFileEpoch = replace,
                )
                if (!saved) {
                    if (previousKey != null) runCatching { keys.write(p, previousKey) }
                    else runCatching { keys.remove(p) }
                    throw IllegalStateException("配对或授权已更改，请重新验证")
                }
            }
        }

    suspend fun disconnect(p: AiProvider) =
        withContext(Dispatchers.IO) { lock.withLock { keys.remove(p) } }

    suspend fun refresh(p: AiProvider) {
        if (p.requiresKey) refreshVisibleProvider(p)
    }

    suspend fun refreshVisibleCodex(): Boolean = refreshVisibleProvider(AiProvider.CODEX)

    private suspend fun refreshVisibleProvider(provider: AiProvider): Boolean = withContext(Dispatchers.IO) {
        val scope = repo.quotaScope()
        val generation = repo.visibleQuotaProviders(scope)[provider.id] ?: return@withContext false
        refreshSelected(provider) { repo.visibleQuotaProviders(scope)[provider.id] == generation }
    }

    suspend fun refreshVisible(): List<String> = withContext(Dispatchers.IO) {
        if (!Part.AI.enabled(ctx)) return@withContext emptyList()
        val scope = repo.quotaScope()
        val targets = repo.visibleQuotaProviders(scope)
        val errors = mutableListOf<String>()
        for (p in listOf(AiProvider.CODEX) + configured()) {
            val generation = targets[p.id] ?: continue
            if (!Part.AI.enabled(ctx)) break
            try {
                // A document can take this provider's ID while we wait for the provider lock.
                refreshSelected(p) { repo.visibleQuotaProviders(scope)[p.id] == generation }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += p.title
            }
        }
        errors
    }

    internal suspend fun refreshSelected(p: AiProvider, needed: suspend () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val mutex = if (p == AiProvider.CODEX) codexLock else lock
            mutex.withLock {
                val scope = repo.quotaScope()
                if (!Part.AI.enabled(ctx) || (p.requiresKey && !keys.configured(p)) || !needed()) {
                    return@withLock false
                }
                refreshReading(p, scope, needed)
            }
        }

    private suspend fun refreshReading(
        p: AiProvider, scope: QuotaScope, needed: (suspend () -> Boolean)? = null,
        replaceFileEpoch: Long? = null,
    ): Boolean {
        val record = try {
            fetch(p, scope, if (p.requiresKey) keys.read(p) else null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (needed?.invoke() != false) {
                repo.markQuotaProviderFailed(p.id, scope, connectionMessage(e), requireVisible = needed != null)
            }
            throw e
        }
        checkRefreshScope(scope)
        if (needed?.invoke() == false) return false
        val saved = repo.saveProviderReading(
            record, scope, requireVisible = needed != null, replaceFileEpoch = replaceFileEpoch,
        )
        if (!saved) {
            if (needed?.invoke() == false) return false
            throw IllegalStateException("配对或授权已更改，请重新查询")
        }
        return true
    }

    private suspend fun checkRefreshScope(scope: QuotaScope) {
        currentCoroutineContext().ensureActive()
        check(Part.AI.enabled(ctx)) { "AI 订阅已关闭" }
        val current = repo.quotaScope()
        check(scope.moduleRevision == current.moduleRevision &&
            scope.sameAccount(current.pairing, current.binding, current.authEpoch)) {
            "配对或授权已更改，请重新查询"
        }
    }

    private suspend fun fetch(p: AiProvider, scope: QuotaScope, key: String?): Subscription {
        val before = repo.quotaScope()
        check(scope.sameAccount(before.pairing, before.binding, before.authEpoch)) {
            "配对或授权已更改，请重新查询"
        }
        val profile = repo.networkPairing()
        check(profile.quotaAccount() == scope.pairing.quotaAccount()) {
            "配对已更改，请重新查询"
        }
        val body = readQuota(profile, if (p == AiProvider.CODEX) "/codex" else "/quota/" + p.id, key)
        return providerReading(p, JSONObject(body), System.currentTimeMillis() / 1000)
            .copy(source = "官方用量 · 服务器")
    }

    companion object {
        private val codexLock = Mutex()
        private val lock = Mutex()
    }
}
