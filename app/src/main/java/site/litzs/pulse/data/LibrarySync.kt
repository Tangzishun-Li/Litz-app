package site.litzs.pulse.data

import android.content.Context
import android.util.Base64
import androidx.work.*
import java.io.*
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.reader.*

internal data class LibraryOptions(val all: Boolean = false, val rules: Boolean = true)
internal data class LibraryReport(val state: LibraryState, val message: String, val count: Int = 0)

internal fun libraryError(e: Throwable) = when (e) {
    is LibraryIssue -> e.detail
    is LibraryHttp -> when (e.status) {
        401,403 -> "服务器没有接受签名，请在连接设置里测试手机绑定"
        404 -> "此服务器尚未提供书库，或该版本已被轮换"
        409 -> "云端已更新，请先合并最新版本。本机资料未被覆盖"
        507,413 -> "书库空间不足或文件过大，试试只同步收藏"
        else -> "书库暂不可用，请稍后重试"
    }
    is java.security.GeneralSecurityException -> "口令不正确或加密资料已损坏"
    is IOException -> "网络或存储暂不可用，请检查连接和剩余空间后重试"
    else -> "未能完成，已保留本机资料。请核对口令和书库版本"
}

/** Refreshes are read-only until the owner chooses upload or a specific revision to merge. */
internal class LibrarySync(
    context: Context,
    private val net: LibraryNet = LibraryNet(),
    private val notice: (String) -> Unit = {},
) {
    private val c = context.applicationContext
    private val scope = digest(net.server)
    private val prefs = c.getSharedPreferences("library-sync-"+scope,0)
    private val pending = File(c.cacheDir,"library-"+scope)
    private val secret = LocalSecret(c,"sync-"+scope)
    val automatic get() = prefs.getBoolean("auto",false) && secret.exists()
    val options get() = LibraryOptions(prefs.getBoolean("all",false),prefs.getBoolean("rules",true))
    val lastNotice get() = prefs.getString("outcome","").orEmpty()
    val lastHead get() = prefs.getString("head","").orEmpty()
    val pendingReview get() = prefs.getStringSet("chapterReview",emptySet()).orEmpty().toSet()

    private fun checkReader() {
        net.checkBinding()
        if (!Part.READER.enabled(c) || PhoneIdentity.EDGE != net.server || net.server.isBlank())
            throw LibraryIssue("请启用阅读并在连接设置里连接服务器")
        check(pending.mkdirs() || pending.isDirectory)
    }
    private fun checkMusic() {
        net.checkBinding()
        if (!Part.MUSIC.enabled(c) || PhoneIdentity.EDGE != net.server || net.server.isBlank())
            throw LibraryIssue("请启用音乐并连接已绑定的服务器")
        check(pending.mkdirs() || pending.isDirectory)
    }

    suspend fun musicStatus() = withContext(Dispatchers.IO) {
        checkMusic()
        net.status()
    }

    suspend fun readQueue(password: String, which: Edition): JSONObject =
        withContext(Dispatchers.IO) {
            guard.withLock {
                checkMusic()
                require(password.length in 10..256)
                val edition = net.status().editions.firstOrNull { it.head == which.head } ?: throw LibraryHttp(404)
                val pass = password.toCharArray()
                try {
                    index(edition,pass, ::checkMusic).optJSONObject("nowPlaying")
                        ?: throw LibraryIssue("这份存档没有播放队列，可选择其他时间")
                } finally { pass.fill('\u0000') }
            }
        }

    // Update only the opt-in queue field. A stale phone must not acknowledge
    // unseen book changes. A library merge never changes playback implicitly.
    suspend fun publishQueue(password: String, deck: Deck?, expectedHead: String): LibraryState =
        withContext(Dispatchers.IO) {
            guard.withLock {
                checkMusic()
                require(password.length in 10..256)
                val state = net.status()
                if (state.head != expectedHead) throw LibraryHttp(409)
                val pass = password.toCharArray()
                try {
                    val root = state.editions.firstOrNull()?.let { index(it,pass, ::checkMusic) } ?: run {
                        if (deck == null) throw LibraryIssue("服务器上还没有存档")
                        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
                        try {
                            JSONObject().put("version",LibraryBooks.VERSION).put("key",Base64.encodeToString(key, Base64.NO_WRAP))
                                .put("books",JSONArray())
                        } finally { key.fill(0) }
                    }
                    if (deck == null) {
                        if (root.remove("nowPlaying") == null) throw LibraryIssue("最新存档没有播放队列")
                    } else {
                        val entry = MusicHandoff.encode(deck)
                        if (entry.toString() == root.optJSONObject("nowPlaying")?.toString()) return@withLock state
                        root.put("nowPlaying",entry)
                    }
                    val files = LibraryBooks.validate(root).mapNotNull { it.optJSONObject("file")?.let { f -> BlobId.read(f) } }
                    val tmp = File.createTempFile("listening-",".part",pending)
                    val ref = try {
                        LibraryBooks.saveIndex(tmp,root,pass)
                        net.upload(tmp,"上传加密目录")
                    } finally { tmp.delete() }
                    checkMusic()
                    val next = net.publish(ref,state.head,files)
                    check(next.head == ref.id)
                    if (lastHead == state.head) prefs.edit().putString("head",next.head).apply()
                    next
                } finally { pass.fill('\u0000') }
            }
        }


    private suspend fun bookProgress(password:String,id:String,expected:String,
        apply:suspend (LibraryState,CharArray,Volume,JSONObject,JSONObject?,ProgressReview)->LibraryReport):LibraryReport =
        withContext(Dispatchers.IO) {
            guard.withLock {
                require(id.matches(Regex("[a-f0-9]{32}")) && password.length in 10..256)
                checkReader()
                if(!ProgressReview.enabled(ReaderStore.load(c,id)))throw LibraryIssue("这本书不参与同步")
                val state=net.status()
                if(state.head!=expected)throw LibraryHttp(409)
                val pass=password.toCharArray()
                try {
                    val root=state.editions.firstOrNull()?.let { index(it,pass) }?:run {
                        val key=ByteArray(32).also {SecureRandom().nextBytes(it)}
                        try {
                            JSONObject().put("version",LibraryBooks.VERSION).put("books",JSONArray())
                                .put("key",Base64.encodeToString(key,Base64.NO_WRAP))
                        } finally {key.fill(0)}
                    }
                    val row=root.getJSONArray("books").objects().firstOrNull {it.getString("id")==id}
                    val v=ReaderStore.load(c,id)
                    val review=ProgressReview.inspect(c,v,state.head,row)
                    checkReader()
                    apply(state,pass,v,root,row,review)
                } finally {pass.fill('\u0000')}
            }
        }

    suspend fun compareBook(password:String,id:String,expected:String):ProgressReview {
        var diff:ProgressReview?=null
        bookProgress(password,id,expected) {state,_,_,_,_,review->
            diff=review
            LibraryReport(state,"")
        }
        return checkNotNull(diff)
    }
    suspend fun choosePosition(password:String,preview:ProgressReview,usePhone:Boolean):LibraryReport =
        bookProgress(password,preview.id,preview.head) {state,pass,book,root,row,current->
            if(preview!=current)throw LibraryIssue("阅读位置已变化，请重新比较")
            if(!current.compatible)throw LibraryIssue("两端分章或版本不同，请核对书籍后重试")
            val now=System.currentTimeMillis()/1000
            if(!usePhone) {
                val other=checkNotNull(current.remote)
                // Reconfirm the server version and local snapshot just before changing the phone.
                if(net.status().head!=state.head)throw LibraryHttp(409)
                checkReader()
                if(ProgressReview.inspect(c,ReaderStore.load(c,book.id),state.head,row)!=current)
                    throw LibraryIssue("阅读位置已变化，请重新比较")
                other.restore(c,book.id,now)
                ReaderStore.updated(c)
                return@bookProgress LibraryReport(state,"已使用服务器进度，其他资料未改动")
            }
            val added=row==null
            if(added) {
                val entry=LibraryBooks.record(c,book)
                if(!book.online) {
                    val key=master(root)
                    try { entry.put("file",uploadFile(book,key,"上传本书原件").json()) }
                    finally { key.fill(0) }
                }
                root.getJSONArray("books").put(entry)
            } else current.local.write(checkNotNull(row),now)
            val files=LibraryBooks.validate(root).mapNotNull {it.optJSONObject("file")?.let { f->BlobId.read(f) }}
            val tmp=File.createTempFile("one-book-",".part",pending)
            val ref=try {
                LibraryBooks.saveIndex(tmp,root,pass)
                net.upload(tmp,"上传加密目录")
            } finally {tmp.delete()}
            checkReader()
            val latest=ReaderStore.load(c,book.id)
            if(!ProgressReview.enabled(latest) || ReadingLocation.of(latest)!=current.local)
                throw LibraryIssue("本机阅读资料已变化，请重新比较")
            val next=net.publish(ref,state.head,files)
            check(next.head==ref.id)
            if(lastHead==state.head)prefs.edit().putString("head",next.head).apply()
            LibraryReport(next,if(added)"已添加到云端书库" else "已用手机进度更新这本书，其他资料未改动",if(added)1 else 0)
        }

    fun outcome(msg: String) {
        prefs.edit().putString("outcome",msg).apply()
    }
    suspend fun poll() = withContext(Dispatchers.IO) {
        checkReader()
        net.status()
    }
    suspend fun auto(value: Boolean, password: String = "", opt: LibraryOptions = options) =
        withContext(Dispatchers.IO) {
            if (value) {
                require(password.length in 10..256 && lastHead.isNotEmpty())
                secret.save(password)
            } else secret.save(null)
            prefs.edit().putBoolean("auto",value).putBoolean("all",opt.all)
                .putBoolean("rules",opt.rules).apply()
            schedule(c)
        }

    suspend fun savedPassword() = withContext(Dispatchers.IO) {
        secret.load() ?: throw LibraryIssue("请重新输入书库口令")
    }

    suspend fun automaticUpload() {
        if (!automatic) return
        val pass = secret.load() ?: return
        upload(pass,options,true)
    }

    private suspend fun <T> unpack(ref: BlobId, password: CharArray, master: ByteArray?,
                                label: String, allowed: () -> Unit = ::checkReader,
                                observe: Boolean = false, read: suspend (File) -> T): T {
        val file = File(pending,ref.id+".blob")
        val plain = File.createTempFile("library-",".clear",c.cacheDir)
        try {
            net.download(ref,file,label, observe && Part.DEVICES.enabled(c), allowed)
            file.inputStream().use { ArchiveCipher.open(it,plain,password,master) }
            currentCoroutineContext().ensureActive()
            allowed()
            return read(plain)
        } finally {
            plain.delete()
            if (file.length() >= ref.size) file.delete()
        }
    }

    // Queue previews, progress comparisons and upload planning also need the index.
    // Only an explicit book merge may publish a download receipt.
    private suspend fun index(edition: Edition, password: CharArray, allowed: () -> Unit = ::checkReader,
                              observe: Boolean = false) =
        unpack(BlobId(edition.head,edition.size),password,null,"读取目录",allowed,observe) { LibraryBooks.readIndex(it) }

    private fun master(root: JSONObject) =
        Base64.decode(root.getString("key"),Base64.NO_WRAP).also { require(it.size == 32) }

    private suspend fun uploadFile(v: Volume, key: ByteArray, label: String): BlobId {
        // Keep unfinished ciphertext for a retry. The cache is scoped to both the vault and book.
        val keyId = digest(Base64.encodeToString(key,Base64.NO_WRAP))
        val file = File(pending,v.id+"-"+keyId+".upload")
        if (!file.isFile) {
            val temp = File.createTempFile("sending-",".part",pending)
            try {
                LibraryBooks.saveOriginal(c,v,temp,key)
                check(temp.renameTo(file))
            } finally { temp.delete() }
        }
        val result = net.upload(file,label)
        file.delete()
        return result
    }

    private fun record(state: LibraryState, opt: LibraryOptions?, msg: String, count: Int,review:Set<String> = emptySet()): LibraryReport {
        val edit = prefs.edit().putString("head",state.head).putString("outcome",msg)
            .putStringSet("chapterReview",review.toSet())
        if (opt != null) edit.putBoolean("all",opt.all).putBoolean("rules",opt.rules)
        edit.apply()
        return LibraryReport(state,msg,count)
    }

    private fun reap() {
        val oldest = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
        pending.listFiles().orEmpty().filter { it.isFile && it.lastModified()<oldest }.forEach { it.delete() }
    }

    suspend fun upload(password: String, opt: LibraryOptions, background: Boolean = false,
        confirmed:Set<String> = emptySet(),expected:String?=null): LibraryReport =
        withContext(Dispatchers.IO) {
            guard.withLock {
                require(password.length in 10..256)
                checkReader()
                reap()
                if (background && !automatic) throw CancellationException()
                val blocked=pendingReview
                if(blocked.isNotEmpty() && (background || confirmed!=blocked || expected!=lastHead))
                    throw LibraryIssue("有 "+blocked.size+" 本书目录或分章不同，请先在云端书库核对")
                val state = net.status()
                if(expected!=null && expected!=state.head)throw LibraryHttp(409)
                if (state.head != lastHead && (state.head.isNotBlank() || lastHead.isNotBlank()))
                    throw LibraryHttp(409)
                val pass = password.toCharArray()
                var key = ByteArray(0)
                try {
                    notice("检查加密目录")
                    val previous = state.editions.firstOrNull()?.let { index(it,pass) }
                    val seed = File(pending,"initial.enc")
                    val previousBooks = previous?.getJSONArray("books")?.objects().orEmpty()
                        .associateBy { it.getString("id") }
                    key = when {
                        previous != null -> master(previous)
                        seed.isFile -> {
                            val plain = File.createTempFile("library-",".clear",c.cacheDir)
                            try {
                                seed.inputStream().use { ArchiveCipher.open(it,plain,pass) }
                                master(LibraryBooks.readIndex(plain))
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                seed.delete()
                                throw LibraryIssue("已清理未完成的首次同步，请用当前口令重试")
                            } finally { plain.delete() }
                        }
                        else -> ByteArray(32).also { SecureRandom().nextBytes(it) }
                    }
                    val root = JSONObject().put("version",LibraryBooks.VERSION).put("key",Base64.encodeToString(key,Base64.NO_WRAP))
                        .put("books",JSONArray())
                    val books = ReaderStore.books(c).filter { it.syncBook && (it.favorite || opt.all) }.sortedBy { it.id }
                    if (books.size > 4096) throw LibraryIssue("超过 4096 本，请缩小同步范围")
                    root.put("folders",JSONArray(ShelfFolders.list(c,books)))
                root.put("groupLayout",ShelfFolders.transfer(c))
                    val rows = root.getJSONArray("books")
                    if (opt.rules) {
                        root.put("rules",RuleStore(c).transfer())
                        root.put("typography",TypePresets.archive(c))
                        root.put("txtRules",TxtRules.archive(c))
                        root.put("sources",JSONArray(Sources.list(c).map { it.raw }))
                    }
                    if (books.isEmpty() && (root.optJSONObject("rules")?.length() ?: 0)==0 &&
                        (root.optJSONArray("sources")?.length() ?: 0)==0)
                        throw LibraryIssue("当前范围里没有书或订阅，请先收藏，或改选全部藏书")
                    if (previous == null && !seed.exists()) {
                        try { LibraryBooks.saveIndex(seed,root,pass) }
                        catch (e: Exception) { seed.delete(); throw e }
                    }
                    val files = mutableListOf<BlobId>()
                    var added = 0
                    for ((i,v) in books.withIndex()) {
                        ensureActive()
                        checkReader()
                        val label = "整理藏书  "+(i+1)+" / "+books.size
                        notice(label)
                        val row = LibraryBooks.record(c,v)
                    if(opt.rules && v.kind in listOf("TXT","连载"))FilterPlan.load(c,v.id).takeUnless {it==FilterPlan()}?.let {row.put("filters",it.json())}
                        if (!v.online) {
                            val existing = previousBooks[v.id]?.optJSONObject("file")
                            val ref = if (existing != null) BlobId.read(existing)
                            else uploadFile(v,key,label).also { added++ }
                            files += ref
                            row.put("file",ref.json())
                        }
                        rows.put(row)
                    }
                    previous?.optJSONObject("nowPlaying")?.let { root.put("nowPlaying",it) }
                    LibraryBooks.validate(root)
                    if (previous != null && root.toString() == previous.toString())
                        return@withLock record(state,opt,"已是最新  ·  "+books.size+" 本",0)
                    notice("加密阅读进度与订阅")
                    val temp = File.createTempFile("snapshot-",".part",pending)
                    val ref = try {
                        LibraryBooks.saveIndex(temp,root,pass)
                        net.upload(temp,"上传目录")
                    } finally { temp.delete() }
                    checkReader()
                    if (background && !automatic) throw CancellationException()
                    val next = net.publish(ref,state.head,files)
                    check(next.head == ref.id)
                    seed.delete()
                    record(next,opt,"已同步 "+books.size+" 本  ·  新传 "+added+" 份原件",added)
                } finally { key.fill(0); pass.fill('\u0000') }
            }
        }

    suspend fun merge(password: String, which: Edition): LibraryReport = withContext(Dispatchers.IO) {
        guard.withLock {
            require(password.length in 10..256)
            checkReader()
            val state = net.status()
            val edition = state.editions.firstOrNull { it.head == which.head } ?: throw LibraryHttp(404)
            val pass = password.toCharArray()
            var key = ByteArray(0)
            val current = ReaderStore.last(c)
            try {
                notice("核对口令与目录")
                val root = index(edition,pass,observe = true)
                key = master(root)
                val rows = root.getJSONArray("books").objects()
                LibraryBooks.mergeRules(c,root)
                var added = 0
                val conflicts=linkedSetOf<String>()
                for ((i,row) in rows.withIndex()) {
                    ensureActive()
                    checkReader()
                    val label = "合并藏书  "+(i+1)+" / "+rows.size
                    notice(label)
                    val id = row.getString("id")
                    val fresh = !ReaderStore.meta(c,id).isFile
                    if (!fresh && (ShelfFolders.isPrivate(c,id) || ReaderStore.prefs(c).getBoolean(id+"noSync",false) ||
                            ReaderStore.prefs(c).getBoolean(id+"archived",false))) continue
                    if (fresh) {
                        val ref = row.optJSONObject("file")
                        if (ref != null) {
                            unpack(BlobId.read(ref),pass,key,label,observe = true) { LibraryBooks.importOriginal(c,row,it) }
                        } else Serials.restoreIndex(c,row)
                        added++
                    }
                    if(!LibraryBooks.merge(c,row,fresh))conflicts+=id
                    else if(fresh && row.optInt("plate",-1) in 0..24) {
                        File(ReaderStore.folder(c,id),"widget-cover").delete()
                        BookFiles.thumbnail(c,ReaderStore.load(c,id))
                    }
                }
                val msg = "已处理 "+rows.size+" 本  ·  新增 "+added+" 本"+
                    if(conflicts.isEmpty())"" else "  ·  "+conflicts.size+" 本目录或分章不同，已保留手机位置与笔记"
                val head = edition.head == state.head
                if (head) record(state,null,msg,added,conflicts)
                else LibraryReport(state,msg+"，未改写云端最新版",added)
            } finally {
                key.fill(0)
                pass.fill('\u0000')
                ReaderStore.prefs(c).edit().putString("current",current).apply()
                ReaderStore.updated(c)
            }
        }
    }

    companion object {
        private val guard = Mutex()
        private const val JOB = "library-encrypted-sync"
        fun schedule(c: Context) {
            val wm = WorkManager.getInstance(c)
            if (!Part.READER.enabled(c) || !ServiceProfile.routes.ready || !LibrarySync(c).automatic) {
                wm.cancelUniqueWork(JOB)
                return
            }
            val work = PeriodicWorkRequestBuilder<LibrarySyncWorker>(1,TimeUnit.HOURS)
                .setInitialDelay(1,TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true).build()).addTag("part-READER").build()
            wm.enqueueUniquePeriodicWork(JOB, ExistingPeriodicWorkPolicy.KEEP, work)
        }
    }
}

class LibrarySyncWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (!Part.READER.enabled(c) || !SettingsRepository(c).current().servicesReady) return Result.success()
        val job = LibrarySync(c)
        return try {
            job.automaticUpload()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            job.outcome(libraryError(e))
            if (e is IOException && e !is LibraryIssue && e !is LibraryHttp && runAttemptCount < 2)
                Result.retry() else Result.success()
        }
    }
}
