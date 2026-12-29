package site.litzs.pulse.data

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.*
import java.security.KeyStore
import java.util.UUID
import java.util.zip.*
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import org.json.*
import site.litzs.pulse.BuildConfig
import site.litzs.pulse.reader.*
import site.litzs.pulse.reader.BookFiles.readLimited
import site.litzs.pulse.ui.ModuleLayout
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.Priority
import site.litzs.pulse.widget.Schedule
import site.litzs.pulse.widget.SourceSchedule

/** A closed set of editable data. No credentials, pairing, server addresses or installation IDs. */
internal object LibrarySettings {
    private val allowed=setOf("appearance","sections_v3","library_edition","reader_settings","refresh")
    suspend fun snapshot(c:Context,local:Boolean=false):JSONObject {
        val obj=JSONObject().put("records",SettingsRepository(c).portable())
        for(name in allowed){
            val data=JSONObject()
            // Persist effective defaults too. A snapshot taken before the first edit must undo it.
            when(name) {
                "appearance" -> data.put("wenkai",true)
                "sections_v3" -> {
                    data.put("dock", ModuleLayout.saved(c).joinToString(","){it.name})
                    Part.entries.filterNot { it == Part.BEECOUNT }.forEach { data.put(it.name,it.enabled(c)) }
                }
                "library_edition" -> data.put("rows",false).put("order",0)
                "reader_settings" -> {
                    data.put("font",21).put("spacing",180).put("paper",0)
                        .put("scroll",false).put("reverse",false)
                    listOf("main","pdf","comic").forEach {
                        data.put("edition-$it",ReadingStyle.load(c,it).json().toString())
                    }
                }
                "refresh" -> {
                    RefreshPlan.globalMinutes(c)?.let { data.put("global-minutes", it) }
                    if (local) data.put("global-background", RefreshPlan.globalBackground(c))
                    RefreshPlan.entries.forEach {
                        data.put("own-" + it.name, it.independent(c))
                        data.put(it.name,it.minutes(c))
                        val clock = it.clock(c)
                        // Carry wall time and frequency. A file from another phone never turns on
                        // high-frequency polls, background service access, or remote mutations.
                        val copy = if (!local && clock.live) clock.copy(priority = Priority.NORMAL) else clock
                        data.put("clock-" + it.name, copy.encode())
                        if (local) data.put("background-" + it.name, it.detached(c))
                    }
                    data.put("alert_time", TrafficAlerts.minute(c))
                    // A portable restore must not authorize writing to a different RSS server.
                    if (local) synchronized(RssRequests) {
                        data.put("rss_background", RefreshPlan.RSS.rssOption(c, "background"))
                        val scope = SourceSchedule.backupScope(c)
                        val grab = scope != null && RefreshPlan.RSS.rssOption(c, "grab")
                        data.put("rss_grab", grab)
                        if (grab) data.put("rss_grab_scope", scope)
                    }
                }
            }
            for((k,v) in c.getSharedPreferences(name,0).all) {
                val supported=when(name){
                    "appearance"->k=="wenkai"
                    "sections_v3"->k=="dock" || k==ModuleLayout.RING || Part.entries.any{it != Part.BEECOUNT && it.name == k}
                    "library_edition"->k=="rows"||k=="order"
                    "reader_settings"->k in setOf("font","spacing","paper","scroll","reverse") ||
                        k.matches(Regex("edition-(main|pdf|comic|[a-f0-9]{32})"))
                    "refresh"->RefreshPlan.entries.any{it.name==k}
                    else->false
                }
                if(supported && (v is String||v is Int||v is Boolean))data.put(k,v)
            }
            obj.put(name,data)
        }
        return obj
    }

    suspend fun apply(c:Context,obj:JSONObject,local:Boolean=false) {
        val settings=obj.getJSONObject("records")
        val parts=obj.getJSONObject("sections_v3")
        val reader=obj.getJSONObject("reader_settings")
        val edition=obj.getJSONObject("library_edition")
        val plan=obj.getJSONObject("refresh")
        val styleKeys=reader.keys().asSequence().filter{
            it.matches(Regex("edition-(main|pdf|comic|[a-f0-9]{32})"))
        }.map{it.removePrefix("edition-") to JSONObject(reader.getString(it))}.toList()
        val prefs=SettingsRepository(c)
        prefs.restorePortable(settings,local)
        val look=obj.optJSONObject("appearance")
        if(look?.has("wenkai")==true)c.getSharedPreferences("appearance",0).edit().putBoolean("wenkai",look.getBoolean("wenkai")).apply()
        val options=c.getSharedPreferences("library_edition",0).edit()
        if(edition.has("rows"))options.putBoolean("rows",edition.getBoolean("rows"))
        if(edition.has("order"))options.putInt("order",edition.getInt("order").coerceIn(0,5))
        options.apply()
        val style=c.getSharedPreferences("reader_settings",0).edit()
        for(k in listOf("scroll","reverse"))if(reader.has(k))style.putBoolean(k,reader.getBoolean(k))
        for(k in listOf("font","spacing","paper"))if(reader.has(k))style.putInt(k,reader.getInt(k))
        style.apply()
        styleKeys.forEach{(key,value)->ReadingStyle.load(c,key,value).save(c,key)}
        if(parts.has("dock"))ModuleLayout.restore(c,parts.getString("dock"),parts.optString(ModuleLayout.RING))
        // An older archive has a single RSS switch. Never infer a new opt-in from it.
        if (!parts.has(Part.READ_YOU.name) && !parts.optBoolean(Part.RSS.name, true) && Part.READ_YOU.enabled(c))
            Part.READ_YOU.change(c, false)
        for(part in Part.entries)if(part != Part.BEECOUNT && parts.has(part.name)){
            val flag=parts.getBoolean(part.name)
            if (!local && part == Part.READ_YOU && flag && !part.enabled(c)) continue
            if(flag!=part.enabled(c))part.change(c,flag)
        }
        // Restore the defaults as metadata. Importing a file must never reschedule a
        // different RSS reader account or grant background access on a new phone.
        val global = plan.optInt("global-minutes", -1).takeIf { it == 0 || it in 15..10080 }
        val defaults = c.getSharedPreferences("refresh", 0).edit()
        if (global == null) defaults.remove("global-minutes") else defaults.putInt("global-minutes", global)
        defaults.putBoolean("global-background", local && global != null && global > 0 &&
            plan.optBoolean("global-background", false)).apply()
        for(p in RefreshPlan.entries){
            val n=plan.optInt(p.name,-1)
            if (n != 0 && n !in 15..10080) continue
            val saved = Schedule.parse(plan.optString("clock-" + p.name))?.takeIf { it.minutes == n } ?: Schedule(n)
            val rule = if (saved.live && (!local || p !in listOf(RefreshPlan.DEVICES, RefreshPlan.RSS)))
                saved.copy(priority = Priority.NORMAL) else saved
            val bg = if (local) plan.optBoolean("background-" + p.name,
                p == RefreshPlan.RSS && plan.optBoolean("rss_background")) else p.detached(c)
            val own = plan.optBoolean("own-" + p.name, true) ||
                global != null && rule != Schedule(global) || !local && bg
            if (p == RefreshPlan.RSS) synchronized(RssRequests) {
                val grab = if (local) plan.optBoolean("rss_grab") &&
                    SourceSchedule.backupScope(c)?.let { it == plan.optString("rss_grab_scope") } == true
                else p.rssOption(c, "grab") && p.clock(c) == rule
                p.save(c, rule, bg, grab, own || grab)
            } else p.save(c, rule, bg, own = own)
        }
        if (plan.has("alert_time")) TrafficAlerts.setMinute(c, plan.optInt("alert_time", -1).coerceIn(-1,1439))
        Part.revision.update{it+1}
    }
}

/** Automatic installation-local recovery points, encrypted using a non-exportable Android key. */
internal object UpdatePoints {
    private const val ALIAS="litz.local.versions.v1"
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private fun directory(c:Context)=File(c.noBackupFilesDir,"litz-versions").apply{mkdirs()}
    private val pattern=Regex("v[0-9]{1,5}-[0-9]{13}[.]bin")
    fun available(c:Context)=directory(c).listFiles().orEmpty().filter{it.name.matches(pattern)}.sortedByDescending{it.lastModified()}
    private fun deviceKey(create:Boolean):SecretKey{
        val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        (ks.getKey(ALIAS,null) as? SecretKey)?.let{return it}
        check(create)
        return KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private val lock=kotlinx.coroutines.sync.Mutex()
    suspend fun save(c:Context):File=withContext(Dispatchers.IO){
        lock.lock()
        try{
            val file=File(directory(c),"v"+BuildConfig.VERSION_CODE+"-"+System.currentTimeMillis()+".bin")
            val data=JSONObject().put("version",BuildConfig.VERSION_NAME).put("settings",LibrarySettings.snapshot(c,true))
            val raw=data.toString().toByteArray()
            val a=Cipher.getInstance("AES/GCM/NoPadding")
            a.init(Cipher.ENCRYPT_MODE,deviceKey(true))
            a.updateAAD(file.name.toByteArray())
            check(a.iv.size==12)
            BookFiles.atomic(file,a.iv+a.doFinal(raw))
            available(c).drop(4).forEach{it.delete()}
            file
        }finally{lock.unlock()}
    }
    suspend fun recover(c:Context,file:File)=withContext(Dispatchers.IO){
        check(file in available(c))
        val data=AtomicFile(file).readFully()
        val a=Cipher.getInstance("AES/GCM/NoPadding")
        a.init(Cipher.DECRYPT_MODE,deviceKey(false),GCMParameterSpec(128,data,0,12))
        a.updateAAD(file.name.toByteArray())
        val obj=JSONObject(a.doFinal(data,12,data.size-12).decodeToString())
        save(c)
        LibrarySettings.apply(c,obj.getJSONObject("settings"),true)
    }
    fun afterUpgrade(c:Context){
        val prefs=c.getSharedPreferences("litz_updates",0)
        val old=prefs.getInt("schema",0)
        if(old>=BuildConfig.VERSION_CODE)return
        scope.launch{
            runCatching {
                if(old>0 || ServiceProfile.migrated || SettingsRepository(c).hasBinding())save(c)
                prefs.edit().putInt("schema",BuildConfig.VERSION_CODE).apply()
            }
        }
    }
}

internal data class ArchiveOptions(val books:Boolean=true,val links:Boolean=false,val totals:Boolean=false,val hours:Boolean=false)
internal class OpenArchive(val file:File,val index:JSONObject):Closeable {
    override fun close(){file.delete()}
    val books get()=index.optInt("books")
    val drafts get()=index.getJSONArray("drafts").length()
    val accounts get()=index.optJSONArray("traffic")?.length()?:0
    val rules get()=index.optJSONObject("readingRules")?.let { rule ->
        listOf("subscriptions","replace","rss").sumOf { rule.optJSONArray(it)?.length() ?: 0 }
    } ?: 0
    val sources get()=index.optJSONArray("sites")?.length()?:0
}
internal object LocalArchive {
    private const val LIMIT=32 shl 20
    private const val INFO="workspace.json"
    private const val BOOKS="library.zip"
    private const val FONT="reader.ttf"
    private val lock=kotlinx.coroutines.sync.Mutex()
    suspend fun write(c:Context,out:OutputStream,password:CharArray,opt:ArchiveOptions):String=withContext(Dispatchers.IO){
        lock.lock()
        try{
            val inventory=if(opt.books)ReaderStore.books(c).filterNot{it.online} else emptyList()
            val drafts=Drafts.list(c)
            val manifest=JSONObject().put("schema",1).put("release",BuildConfig.VERSION_NAME)
                .put("at",System.currentTimeMillis()).put("settings",LibrarySettings.snapshot(c))
                .put("books",inventory.size).put("drafts",JSONArray(drafts.map{it.packet()}))
            if (opt.totals) synchronized(ActivityTime) {
                manifest.put("timeTotals", ActivityTime.export(c))
                if (opt.hours) manifest.put("timeHours", ActivityTime.hours(c))
            }
            if(opt.links){
                manifest.put("traffic",TrafficStore.backup(c))
                manifest.put("sites",JSONArray(Sources.list(c).map{it.raw}))
                manifest.put("readingRules",RuleStore(c).transfer())
            }
            val font=File(c.filesDir,"reader-font")
            val data=manifest.toString().toByteArray()
            require(data.size<=LIMIT)
            ArchiveCipher.seal(out,password){zip->
                zip.putNextEntry(ZipEntry(INFO))
                zip.write(data)
                zip.closeEntry()
                if(opt.books && font.isFile && font.length()<=64L shl 20){
                    zip.putNextEntry(ZipEntry(FONT))
                    font.inputStream().buffered().use{it.copyTo(zip)}
                    zip.closeEntry()
                }
                if(inventory.isNotEmpty()){
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    zip.putNextEntry(ZipEntry(BOOKS))
                    BookTransfer.packInto(c,inventory,zip)
                    zip.closeEntry()
                }
            }
            "加密备份完成 · ${inventory.size} 本书，${drafts.size} 份草稿"
        } finally {lock.unlock()}
    }
    suspend fun inspect(c:Context,input:InputStream,password:CharArray):OpenArchive=withContext(Dispatchers.IO){
        val target=File.createTempFile("litz-inspect-", ".tmp",c.cacheDir)
        try{
            ArchiveCipher.open(input,target,password)
            ZipFile(target).use { zip->
                val names=zip.entries().asSequence().map{it.name}.toList()
                require(names.size in 1..3 && names.size==names.distinct().size && names.all{it in setOf(INFO,BOOKS,FONT)})
                val info=zip.getEntry(INFO)
                require(info!=null && info.size in 1..LIMIT.toLong())
                val obj=JSONObject(zip.getInputStream(info).use{it.readLimited(LIMIT)}.decodeToString())
                require(obj.getInt("schema")==1 && obj.getInt("books")>=0 && (obj.getInt("books")>0)==(BOOKS in names))
                if(FONT in names)require(zip.getEntry(FONT).size in 1..(64L shl 20))
                if(BOOKS in names)require(zip.getEntry(BOOKS).size in 1..(16L shl 30))
                val prefs=obj.getJSONObject("settings")
                for(k in listOf("records","sections_v3","reader_settings","library_edition","refresh"))prefs.getJSONObject(k)
                obj.getJSONArray("drafts").objects().forEach{Article.parse(it,it.optString("site"),it.getString("local"))}
                obj.optJSONArray("traffic")?.objects()?.forEach{TrafficStore.validateTransfer(it)}
                obj.optJSONObject("readingRules")?.let { RuleStore.validateTransfer(it) }
                obj.optJSONObject("timeTotals")?.let { ActivityTime.validate(it) }
                if (obj.has("timeHours")) ActivityTime.validateHours(obj.getJSONObject("timeHours"), obj.getJSONObject("timeTotals"))
                if((obj.optJSONArray("sites")?.length()?:0)>0)Sources.fromText(obj.getJSONArray("sites").toString())
                OpenArchive(target,obj)
            }
        }catch(t:Throwable){target.delete();throw t}
    }
    suspend fun apply(c:Context,archive:OpenArchive,opt:ArchiveOptions):String=withContext(Dispatchers.IO){
        lock.lock()
        try{
            require(archive.file.canonicalFile.parentFile==c.cacheDir.canonicalFile)
            val obj=archive.index
            val accounts=if(opt.links)obj.optJSONArray("traffic")?.objects()?.map{TrafficStore.validateTransfer(it)}.orEmpty() else emptyList()
            val sites=if(opt.links && archive.sources>0)Sources.fromText(obj.getJSONArray("sites").toString()) else emptyList()
            val drafts=obj.getJSONArray("drafts").objects().map{Article.parse(it,it.optString("site"),it.getString("local"))}
            val existing=Drafts.list(c).associateBy{it.local}
            var report="已合并设置与草稿"
            UpdatePoints.save(c)
            if(opt.books)ZipFile(archive.file).use{zip->
                zip.getEntry(FONT)?.let{entry->
                    val font=File(c.filesDir,"reader-font")
                    if(!font.exists())BookFiles.atomic(font,zip.getInputStream(entry).use{it.readLimited(64 shl 20)})
                }
                zip.getEntry(BOOKS)?.let{entry->
                    val library=File.createTempFile("litz-library-",".zip",c.cacheDir)
                    try{
                        zip.getInputStream(entry).use{src->library.outputStream().buffered().use{dst->src.copyTo(dst)}}
                        report+=" · "+BookTransfer.restore(c,Uri.fromFile(library))
                    }finally{library.delete()}
                }
            }
            drafts.forEach{d->
                val old=existing[d.local]
                if(old==null)Drafts.save(c,d)
                else if(old.copy(stamp=d.stamp)!=d)Drafts.save(c,d.copy(local=UUID.randomUUID().toString()))
            }
            if (opt.totals) obj.optJSONObject("timeTotals")?.let { totals ->
                ActivityTime.merge(c, totals)
                if (opt.hours) obj.optJSONObject("timeHours")?.let { ActivityTime.mergeHours(c, it, totals) }
            }
            if(opt.links && archive.rules>0)obj.optJSONObject("readingRules")?.let { RuleStore(c).restore(it) }
            if(sites.isNotEmpty()){
                val known=Sources.list(c).map{it.id}.toSet()
                Sources.change(c,sites.filterNot{it.id in known})
            }
            // An archive can originate on a different device. Never restore local-only
            // permissions or replace this installation's per-host preferences from it.
            LibrarySettings.apply(c,obj.getJSONObject("settings"),local=false)
            TrafficStore.restoreTransferred(c,accounts)
            report
        }finally{lock.unlock()}
    }

    fun reap(c:Context){
        DesktopBookFiles.reap(c.cacheDir)
        val before=System.currentTimeMillis()-24*3600_000L
        c.cacheDir.listFiles()?.filter{it.isFile && it.lastModified()<before &&
            it.name.matches(Regex("litz-(inspect|library|upload)-[0-9-]+[.](tmp|zip)"))}?.forEach{it.delete()}
    }
}
