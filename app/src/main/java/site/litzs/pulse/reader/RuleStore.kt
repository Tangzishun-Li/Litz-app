package site.litzs.pulse.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.legado.app.data.dao.RuleSubDao
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.RuleSubType
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/** Same DAO contract as Legado. Only an explicit encrypted export includes private URLs. */
internal class RuleStore(context: Context) : RuleSubDao {
    private val c = context.applicationContext
    private val file = File(c.noBackupFilesDir, "reading-rules-v1.bin")

    companion object {
        private const val ALIAS = "site.litzs.pulse.rules.v1"
        private const val MAX = 12 shl 20
        val revision = MutableStateFlow(0L)
        private val monitor = Any()
        private fun key(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            check(create)
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
                generateKey()
            }
        }

        private fun row(s: RuleSub) = JSONObject()
            .put("id",s.id).put("name",s.name).put("url",s.url).put("type",s.type)
            .put("customOrder",s.customOrder).put("autoUpdate",s.autoUpdate).put("update",s.update)

        fun decode(obj: JSONObject): RuleSub {
            val type = obj.optInt("type",RuleSubType.BOOK_SOURCE)
            require(type in 0..3)
            val normalized = RuleLinks.parse(obj.getString("url"))
            return RuleSub(obj.optLong("id",System.currentTimeMillis()),obj.field("name").take(96)
                .ifBlank { normalized.host }, normalized.url, type, obj.optInt("customOrder"),
                obj.optBoolean("autoUpdate",false) && type==RuleSubType.BOOK_SOURCE &&
                    normalized.url.startsWith("https://"), obj.optLong("update",0))
        }

        private fun rules(root: JSONObject) = root.optJSONArray("subscriptions")?.objects().orEmpty()
            .map(::decode).sortedBy { it.customOrder }

        fun validateTransfer(root: JSONObject) {
            require(root.toString().toByteArray().size<=MAX)
            require(rules(root).size <= 500)
            for (kind in listOf("rss","replace")) {
                root.optJSONArray(kind)?.objects()?.forEach { RuleItem.from(it,kind) }
            }
        }
    }

    private fun read(): JSONObject {
        if (!file.exists() && !File(file.path + ".bak").exists()) return JSONObject()
        val raw = AtomicFile(file).readFully()
        require(raw.size in 29..(MAX+28))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,raw,0,12))
        cipher.updateAAD(ALIAS.toByteArray())
        val plain = cipher.doFinal(raw,12,raw.size-12)
        return try { JSONObject(plain.decodeToString()) } finally { plain.fill(0) }
    }

    private fun write(root: JSONObject) {
        val bytes = root.toString().toByteArray()
        try {
            require(bytes.size <= MAX)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key(true))
            cipher.updateAAD(ALIAS.toByteArray())
            BookFiles.atomic(file,cipher.iv + cipher.doFinal(bytes))
        } finally { bytes.fill(0) }
        revision.value++
    }

    // Only the last committed change per subscription is undoable. It stays on this device.
    private fun undoFile(id: Long) = File(c.noBackupFilesDir,"reading-before-"+id+".bin")
    fun checkpoint(sub: RuleSub, data: JSONObject): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key(true))
        val token = java.util.UUID.randomUUID().toString()
        cipher.updateAAD((sub.id.toString()+":"+token).toByteArray())
        val out=java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).bufferedWriter().use { it.write(data.toString()) }
        BookFiles.atomic(undoFile(sub.id),cipher.iv+cipher.doFinal(out.toByteArray()))
        return token
    }
    fun previous(sub: RuleSub, token:String): JSONObject {
        check(token.isNotBlank()) { "没有可撤销的批次" }
        val bytes=AtomicFile(undoFile(sub.id)).readFully()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,bytes,0,12))
        cipher.updateAAD((sub.id.toString()+":"+token).toByteArray())
        val plain=cipher.doFinal(bytes,12,bytes.size-12)
        return java.util.zip.GZIPInputStream(plain.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
    }
    fun discard(id: Long) { AtomicFile(undoFile(id)).delete() }

    fun snapshot(): JSONObject = synchronized(monitor) { read() }

    fun edit(change: (JSONObject) -> Unit) = synchronized(monitor) {
        val root = read()
        change(root)
        if (rules(root).size > 500) error("订阅数量超过上限")
        write(root)
    }

    override val all: List<RuleSub> get() = rules(snapshot())
    override val maxOrder get() = all.maxOfOrNull { it.customOrder } ?: 0
    override fun flowAll(): Flow<List<RuleSub>> = revision.map { all }
    override fun findByUrl(url: String) = all.firstOrNull { it.url == url }
    override fun update(vararg ruleSub: RuleSub) = change(ruleSub.toList(),false)
    override fun insert(vararg ruleSub: RuleSub) = change(ruleSub.toList(),true)

    private fun change(items: List<RuleSub>, insert: Boolean) {
        edit { root ->
            val current = rules(root).associateBy { it.id }.toMutableMap()
            var order = current.values.maxOfOrNull { it.customOrder } ?: 0
            items.forEach { rule ->
                val old = current[rule.id]
                if (!insert && old == null) return@forEach
                val value = decode(row(rule))
                if (old != null && (old.url != value.url || old.type != value.type)) {
                    root.remove("sync-" + rule.id)
                    discard(rule.id)
                    value.update = 0L
                }
                if (value.customOrder !in 1..500) value.customOrder = ++order
                current[rule.id] = value
            }
            require(current.values.distinctBy { it.url }.size == current.size)
            root.put("subscriptions",JSONArray(current.values.map(::row)))
        }
        schedule()
    }

    override fun delete(vararg ruleSub: RuleSub) {
        edit { root ->
            val ids = ruleSub.map { it.id }.toSet()
            ids.forEach { root.remove("sync-" + it); discard(it) }
            root.put("subscriptions", JSONArray(rules(root).filter { it.id !in ids }.map(::row)))
        }
        schedule()
    }

    private fun schedule() {
        RuleScheduler.schedule(c,all.any { it.autoUpdate })
    }

    /** The caller already holds a password-protected archive. Do not export local sync ownership. */
    fun transfer(): JSONObject {
        val root = snapshot()
        return JSONObject().apply {
            val membership=JSONObject()
            rules(root).forEach { sub ->
                val ids=root.obj("sync-"+sub.id).memberIds()
                if(ids.isNotEmpty()) membership.put(sub.id.toString(),JSONArray(ids.toList()))
            }
            if(membership.length()>0) put("membership",membership)
            listOf("subscriptions","rss","replace").forEach { key ->
                root.optJSONArray(key)?.takeIf { it.length() > 0 }?.let { put(key,it) }
            }
        }
    }

    fun restore(root: JSONObject) {
        validateTransfer(root)
        edit { data ->
            val targets = rules(data).toMutableList()
            val known = targets.map { it.url }.toMutableSet()
            val ids = targets.map { it.id }.toMutableSet()
            rules(root).forEach { item ->
                if (known.add(item.url)) {
                    var id = item.id
                    while (!ids.add(id)) id++
                    targets += item.copy(id=id,autoUpdate=false,customOrder=targets.size+1)
                }
            }
            val byUrl=targets.associateBy { it.url }
            val membership=root.obj("membership")
            rules(root).forEach { old ->
                val key="sync-"+byUrl.getValue(old.url).id
                val add=membership.optJSONArray(old.id.toString()) ?: return@forEach
                val row=data.obj(key)
                val linked=row.memberIds().toMutableSet()
                require(add.length()<=32000)
                repeat(add.length()) { i ->
                    add.optString(i).takeIf { it.matches(Regex("[0-9a-f]{32}")) }?.let { linked.add(it) }
                }
                data.put(key,row.put("members",JSONArray(linked.toList())))
            }
            data.put("subscriptions",JSONArray(targets.map(::row)))
            for (kind in listOf("rss","replace")) {
                val old = data.optJSONArray(kind)?.objects().orEmpty()
                val add = root.optJSONArray(kind)?.objects().orEmpty()
                data.put(kind,JSONArray((old+add).distinctBy { RuleItem.from(it,kind).id }))
            }
        }
    }
}
