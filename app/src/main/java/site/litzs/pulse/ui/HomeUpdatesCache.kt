package site.litzs.pulse.ui

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.PulseService
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.interests.InterestVault
import site.litzs.pulse.interests.Origin
import site.litzs.pulse.interests.ShareLinks
import site.litzs.pulse.interests.homeRepository
import site.litzs.pulse.rss.*
import site.litzs.pulse.widget.SourceSchedule

// Never publish results that crossed an account, space or module change, even on A -> B -> A.
private data class ReaderRevision(
    val modules: Int = Part.revision.value,
    val account: Long = ReaderSchedule.accountsChanged.value,
    val reader: Long = RssRequests.reading.generation.value,
    val gateway: Long = SourceSchedule.bindingRevision.value,
    val service: Long = ServiceProfile.revision.value,
)

private data class CabinetRevision(
    val modules: Int = Part.revision.value,
    val space: Long = InterestVault.spaceRevision.value,
    val incoming: Long = InterestVault.incomingRevision.value,
)

private inline fun <T> cachedOrNull(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

// Match the reader's effective read state, including an unsynced mark or undo. No body or feed URLs.
// Narrow the cursor before looking up media. The model still checks exact sources and event paths.
private const val STORIES = """SELECT a.id, a.source, a.title, a.published, a.link, s.name, s.kind,
    (SELECT value FROM meta WHERE key='byline.'||a.id),
    COALESCE(NULLIF(a.thumbnail,''), (SELECT value FROM meta WHERE key='cover.'||a.id)),
    (SELECT value FROM meta WHERE key='icon.'||a.source),
    COALESCE(a.want_read,a.seen)
    FROM articles a JOIN sources s ON a.source=s.feed
    WHERE s.subscribed=1 AND s.paused=0 AND s.feed>0
    AND (instr(s.name,'每日')>0 OR instr(s.name,'雷达')>0 OR instr(s.name,'$BRIEF_FEED_TITLE')>0
        OR lower(a.link) LIKE '%github%'
        OR lower(a.link) LIKE '%youtu%' OR lower(a.link) LIKE '%bilibili%')"""

private suspend fun cachedStories(
    c: Context, account: String, exact: HomeUpdateTarget.Article?,
): HomeUpdates = ReaderIntents.lock(account).withLock {
    val result = HomeUpdates()
    val file = readerDatabase(c, account)
    if (!file.isFile || !BriefSource.isCurrentAccount(c, account)) return@withLock result
    val gateway = BriefSource.isGatewayAccount(c, account)
    // Gateway feed numbers do not identify a direct FreshRSS or local subscription.
    val directory = if (gateway) PulseService.cachedFeeds(c)?.feeds?.associateBy { it.id } else null
    // Revalidate the same subscription's channel evidence before selecting the exact article.
    val args = exact?.let { arrayOf(it.feedId.toString()) }
    val where = if (exact != null) " AND a.source=?" else ""
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        if (db.version != 4) return@withLock result
        val style = db.rawQuery("SELECT value FROM meta WHERE key='style'", null).use {
            savedStyle(if (it.moveToFirst()) it.getString(0) else null)
        }
        val images = style.autoImages && style.showImage
        db.rawQuery(STORIES + where + " ORDER BY a.published DESC, a.rowid DESC", args).use { rows ->
            while (rows.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val id = rows.getString(0) ?: continue
                if (!id.validId()) continue
                val feed = rows.getLong(1)
                val source = rows.getString(5).orEmpty()
                val report = directory?.get(feed)
                if (report != null && (report.disabled || report.errors > 0)) continue
                val radar = BriefSource.isBriefFeed(source)
                val title = rows.getString(2).orEmpty()
                val kind = report?.kind?.takeIf { it == "youtube" || it == "bili" } ?: rows.getString(6).orEmpty()
                val cover = if (images) rows.getString(8) else null
                val icon = if (images && style.showIcon) rows.getString(9) else null
                result.article(
                    HomeUpdateTarget.Article(account, feed, id),
                    GatewayImages.visible(if (radar) BriefSource.displayIssueTitle(title) else title),
                    GatewayImages.visible(BriefSource.displayTitle(source)), rows.getLong(3).takeIf { it in 1..253402300799L } ?: 0L,
                    kind, rows.getString(4).orEmpty(), GatewayImages.visible(rows.getString(7).orEmpty()),
                    cover, icon, radar, unread = rows.getInt(10) == 0,
                )
            }
        }
    }
    result.snapshot(exact) { GatewayImages.image(it, gateway) }
}

private suspend fun readerUpdates(
    c: Context, exact: HomeUpdateTarget.Article? = null,
): HomeUpdates = withContext(Dispatchers.IO) {
    val revision = ReaderRevision()
    if (!Part.READ_YOU.enabled(c)) return@withContext HomeUpdates()
    val account = ReaderSchedule.owner(c) ?: return@withContext HomeUpdates()
    if (exact != null && exact.account != account) return@withContext HomeUpdates()
    if (exact == null) {
        // A quick Back can beat mark-on-open to the disk lock. Wait behind already queued local
        // actions without holding that lock or waiting for the server to acknowledge them.
        val saved = CompletableDeferred<Unit>()
        ReaderIntents.submit(account) { saved.complete(Unit) }
        saved.await()
        if (revision != ReaderRevision()) return@withContext HomeUpdates()
    }
    val stories = cachedOrNull { cachedStories(c, account, exact) } ?: return@withContext HomeUpdates()
    if (revision == ReaderRevision() && BriefSource.isCurrentAccount(c, account)) stories else HomeUpdates()
}

private suspend fun trackedUpdates(
    c: Context, exact: HomeUpdateTarget.Repository? = null,
): HomeUpdates = withContext(Dispatchers.IO) {
    val revision = CabinetRevision()
    if (!Part.INTERESTS.enabled(c)) return@withContext HomeUpdates()
    val cabinet = cachedOrNull { InterestVault(c).load().active } ?: return@withContext HomeUpdates()
    val entries = if (exact == null) cabinet.entries else listOfNotNull(cabinet.homeRepository(exact))
    val result = HomeUpdates()
    for (item in entries) {
        if (!item.tracking || item.unavailable || item.origin != Origin.GITHUB || !ShareLinks.repo(item.title)) continue
        val version = item.edition ?: continue
        val target = HomeUpdateTarget.Repository(cabinet.github, item.key, version.tag)
        val day = version.day?.atStartOfDay(ZoneId.systemDefault())?.toEpochSecond() ?: 0L
        result.tracked(target, item.title, version.label, day)
    }
    if (revision == CabinetRevision() && Part.INTERESTS.enabled(c)) result.snapshot() else HomeUpdates()
}

internal suspend fun loadHomeUpdates(context: Context): List<HomeUpdate> {
    val c = context.applicationContext
    val revision = ReaderRevision()
    val stories = readerUpdates(c)
    val projects = trackedUpdates(c)
    return if (revision == ReaderRevision()) stories.rows(projects) else projects.rows()
}

// Resolve the exact target afresh. A newer edition or a different account must not inherit the click.
internal suspend fun homeUpdateAvailable(context: Context, item: HomeUpdate): Boolean {
    val c = context.applicationContext
    val current = when (val target = item.target) {
        is HomeUpdateTarget.Article -> readerUpdates(c, target)
        is HomeUpdateTarget.Repository -> trackedUpdates(c, target)
    }
    return current.rows().any { it.target == item.target && it.kind == item.kind }
}

private val imageSlots = Semaphore(2)

internal suspend fun homeUpdateImage(
    context: Context, item: HomeUpdate, edge: Int, avatar: Boolean = false,
): Bitmap? = withContext(Dispatchers.IO) {
    val c = context.applicationContext
    val target = item.target as? HomeUpdateTarget.Article ?: return@withContext null
    val ref = (if (avatar) item.avatar else item.thumbnail) ?: return@withContext null
    val revision = ReaderRevision()
    fun current() = revision == ReaderRevision() && Part.READ_YOU.enabled(c) &&
        BriefSource.isCurrentAccount(c, target.account)
    imageSlots.withPermit {
        if (!current()) return@withPermit null
        cachedOrNull {
            val cache = ReaderImageCache(c.cacheDir, target.account)
            try {
                // Cache miss is terminal. Never call get(), even for a public URL.
                cache.peek(ref, edge.coerceIn(32, 1024))?.takeIf { current() }
            } finally {
                cache.close()
            }
        }
    }
}

@Composable
private fun rememberStories(c: Context, modules: Int): HomeUpdates {
    val owner = LocalLifecycleOwner.current
    val revision = ReaderRevision(
        modules, ReaderSchedule.accountsChanged.collectAsState().value,
        RssRequests.reading.generation.collectAsState().value,
        SourceSchedule.bindingRevision.collectAsState().value,
        ServiceProfile.revision.collectAsState().value,
    )
    var stories by remember(c, revision) { mutableStateOf(HomeUpdates()) }
    var refreshed by remember(c) { mutableIntStateOf(0) }
    // The clock reports completed periodic and manual syncs even without a pinned widget.
    DisposableEffect(c, revision) {
        val clock = c.getSharedPreferences("rss-reader-clock", 0)
        val highlights = c.getSharedPreferences("highlights", 0)
        val account = ReaderSchedule.owner(c)
        val gateway = account != null && BriefSource.isGatewayAccount(c, account)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
            if (key == null || gateway && key == "feed_state" || key == "report." + account ||
                key == "manualActive" && !store.getBoolean(key, false)) refreshed++
        }
        clock.registerOnSharedPreferenceChangeListener(listener)
        if (gateway) highlights.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            clock.unregisterOnSharedPreferenceChangeListener(listener)
            if (gateway) highlights.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    val today = rememberCurrentDay()
    LaunchedEffect(c, owner, revision, refreshed, today) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val fresh = readerUpdates(c)
            if (revision == ReaderRevision()) stories = fresh
        }
    }
    return if (revision == ReaderRevision()) stories else HomeUpdates()
}

@Composable
private fun rememberProjects(c: Context, modules: Int): HomeUpdates {
    val owner = LocalLifecycleOwner.current
    val revision = CabinetRevision(
        modules, InterestVault.spaceRevision.collectAsState().value, InterestVault.incomingRevision.collectAsState().value,
    )
    var projects by remember(c, revision) { mutableStateOf(HomeUpdates()) }
    LaunchedEffect(c, owner, revision) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val fresh = trackedUpdates(c)
            if (revision == CabinetRevision()) projects = fresh
        }
    }
    return if (revision == CabinetRevision()) projects else HomeUpdates()
}

@Composable
internal fun rememberHomeUpdates(active: Boolean): List<HomeUpdate> {
    if (!active) return emptyList()
    val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // Release media at ON_STOP. On return the current account's cache is probed again.
    if (!phase.isAtLeast(Lifecycle.State.STARTED)) return emptyList()
    val parts = LocalParts.current
    val c = LocalContext.current.applicationContext
    val modules by Part.revision.collectAsState()
    val stories = if (Part.READ_YOU in parts) rememberStories(c, modules) else null
    val projects = if (Part.INTERESTS in parts) rememberProjects(c, modules) else null
    return remember(stories, projects) { stories?.rows(projects) ?: projects?.rows().orEmpty() }
}
