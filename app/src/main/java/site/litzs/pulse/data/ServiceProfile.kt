package site.litzs.pulse.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import site.litzs.pulse.BuildConfig

internal data class ServiceRoutes(val hub: String, val edge: String) {
    val ready get() = hub.isNotBlank() && edge.isNotBlank()

    companion object {
        fun endpoint(raw: String): String {
            val text = raw.trim()
            require(text.length in 9..1024 && text.none { it.isWhitespace() || it == '\\' }) { "请检查服务器地址" }
            val url = text.toHttpUrlOrNull()
            require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.fragment == null && url.query == null && "@" !in text.substringAfter("://").substringBefore("/")) {
                "请填写 HTTPS 地址，不包含账号、密码和查询参数"
            }
            return url.toString().trimEnd('/')
        }
        fun from(base: String, edge: String = ""): ServiceRoutes {
            val address = endpoint(base)
            val hub = if (edge.isBlank()) address.removeSuffix("/pulse") + "/pulse" else address
            val service = if (edge.isBlank()) hub.removeSuffix("/pulse") + "/pulse-edge" else endpoint(edge)
            require(hub != service) { "监控与服务路径不能相同" }
            return ServiceRoutes(hub, service)
        }
    }
}

/** Installation-local state. The distribution never needs the owner's endpoints. */
internal object ServiceProfile {
    val revision = MutableStateFlow(0L)
    // Labels refresh UI without changing the lifetime of a signed operation.
    private val binding = MutableStateFlow(0L)
    val bindingRevision = binding.asStateFlow()
    @Synchronized fun bindingChanged() { binding.value++ }
    val labels get() = listOf("pc","linux","windows","seoul").mapNotNull { id ->
        previous("label_" + id).ifBlank {
            if (id in listOf("linux","windows")) previous(id) else ""
        }.takeIf { it.isNotBlank() }?.let { id to it }
    }.toMap()
    private const val NAME = "litz_local_routes_v1"
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile var routes = ServiceRoutes("", "")
        private set
    fun previous(key: String) = prefs?.getString(key, "")?.orEmpty().orEmpty()
    val migrated get() = prefs?.getBoolean("seeded", false) == true

    @Synchronized fun initialize(ctx: Context) {
        val local = ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        prefs = local
        if (BuildConfig.PREVIOUS_HUB.isNotBlank() && !local.contains("hub") && !local.contains("seeded")) {
            val initial = runCatching { ServiceRoutes.from(BuildConfig.PREVIOUS_HUB, BuildConfig.PREVIOUS_EDGE) }.getOrNull()
            if (initial != null) {
                // Persist before offering the successor package, even if first launched by a widget.
                local.edit()
                    .putString("hub", initial.hub).putString("edge", initial.edge)
                    .putString("relay", BuildConfig.PREVIOUS_RELAY).putString("pc", BuildConfig.PREVIOUS_PC_NAME)
                    .putString("linux", BuildConfig.PREVIOUS_LINUX).putString("windows", BuildConfig.PREVIOUS_WINDOWS)
                    .putString("blog", BuildConfig.PREVIOUS_BLOG).putBoolean("seeded", true).commit()
            }
        }
        // Both routes are written atomically on enrollment. A partial saved pair
        // must be recovered from the registered monitor, not guessed from its path.
        val restored = runCatching {
            ServiceRoutes.from(previous("hub"), previous("edge").also { require(it.isNotBlank()) })
        }.getOrElse { ServiceRoutes("", "") }
        if (routes != restored) {
            routes = restored
            bindingChanged()
        }
    }

    @Synchronized fun recover(profile: RecoveredProfile) {
        val service = profile.routes
        require(service == ServiceRoutes.from(service.hub, service.edge))
        if (routes.ready) {
            check(routes == service)
            return
        }
        val local = checkNotNull(prefs)
        check(previous("hub").let { it.isBlank() || it == service.hub })
        val editor = local.edit().putString("hub", service.hub).putString("edge", service.edge)
            .putBoolean("seeded", true)
        profile.defaults.forEach { (key, value) -> if (!local.contains(key)) editor.putString(key, value) }
        profile.labels.forEach { (key, value) -> editor.putString("label_" + key, value) }
        check(editor.commit())
        routes = service
        bindingChanged()
        revision.value++
    }

    @Synchronized fun updateLabels(labels: Map<String,String>) {
        val changes = labels.filter { (k,v) -> v != previous("label_" + k) }
        if (changes.isEmpty()) return
        val editor = checkNotNull(prefs).edit()
        changes.forEach { (k,v) -> editor.putString("label_" + k, v) }
        editor.apply()
        revision.value++
    }

    @Synchronized fun install(value: ServiceRoutes) {
        require(value == ServiceRoutes.from(value.hub, value.edge))
        val local = checkNotNull(prefs)
        check(local.edit().putString("hub", value.hub).putString("edge", value.edge).commit())
        routes = value
        bindingChanged()
        CloudAudioRoute.forget()
        revision.value++
    }
}
