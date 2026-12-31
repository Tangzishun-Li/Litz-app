package site.litzs.pulse.rss

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.Part
import site.litzs.pulse.interests.BriefDigest
import site.litzs.pulse.interests.BriefItemKind
import site.litzs.pulse.interests.BriefParser

internal const val BRIEF_FEED_TITLE = "GitHub 仓库发现"
private const val LEGACY_BRIEF_FEED_TITLE = "GitHub 项目雷达"

// Display aliases only. Editing, exporting and routing still use the original source and IDs.
internal val Feed.readerTitle get() = BriefSource.displayTitle(title)
internal fun Feed.matchesReaderTitle(term: String) = BriefSource.matchesSource(title, term)
internal val Story.sourceLabel get() = BriefSource.displayTitle(source)
internal val Story.articleLabel get() = BriefSource.articleLabel(source, entry.title)

internal data class BriefDocument(
    val account: String,
    val feedId: Long,
    val feedTitle: String,
    val entryId: String,
    val title: String,
    val day: LocalDate?,
    val digest: BriefDigest,
) {
    override fun toString() = "BriefDocument(private)"
}

/**
 * Read-only local cache and display-preference lookup for GitHub's daily illustrated briefing.
 * It only accepts the current or legacy feed title, a cached article body for the current account
 * and a body that parses as a repository briefing; it never fetches a URL or stores the raw email.
 */
internal object BriefSource {
    private val accountPattern = Regex("[0-9a-f]{64}")
    private val maxHtml = 2 * 1024 * 1024

    fun isBriefFeed(title: String): Boolean = when (title.trim()) {
        BRIEF_FEED_TITLE, LEGACY_BRIEF_FEED_TITLE -> true
        else -> false
    }

    fun displayTitle(title: String): String = if (isBriefFeed(title)) BRIEF_FEED_TITLE else title

    fun matchesSource(title: String, term: String): Boolean =
        title.contains(term, true) || (isBriefFeed(title) &&
            (BRIEF_FEED_TITLE.contains(term, true) || LEGACY_BRIEF_FEED_TITLE.contains(term, true)))

    fun articleLabel(source: String, title: String) = if (isBriefFeed(source)) displayIssueTitle(title) else title

    /** Only for a known briefing feed. Keep the publisher's edition and all other titles intact. */
    fun displayIssueTitle(title: String): String {
        if (!title.startsWith(LEGACY_BRIEF_FEED_TITLE)) return title
        val suffix = title.removePrefix(LEGACY_BRIEF_FEED_TITLE)
        return if (suffix.isEmpty() || suffix.first().isWhitespace() || suffix.first() in "·｜|:：-—（(")
            BRIEF_FEED_TITLE + suffix else title
    }

    fun isCurrentAccount(c: Context, account: String): Boolean =
        accountPattern.matches(account) && ReaderSchedule.owner(c.applicationContext) == account

    fun isGatewayAccount(c: Context, account: String): Boolean {
        val route = site.litzs.pulse.widget.SourceSchedule.scope()
        val owner = site.litzs.pulse.widget.SourceSchedule.account(c.applicationContext)
        return route.isNotEmpty() && owner != null && account == readerScope("gateway", route, owner)
    }

    /** Reading preferences for the brief rendering settings; never creates or migrates a database. */
    fun loadStyle(c: Context, account: String): ReadingStyle {
        if (!accountPattern.matches(account)) return ReadingStyle()
        val file = readerDatabase(c.applicationContext, account)
        if (!file.exists()) return ReadingStyle()
        return runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val value = db.rawQuery("SELECT value FROM meta WHERE key='style'", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
                savedStyle(value)
            }
        }.getOrDefault(ReadingStyle())
    }

    fun loadCached(c: Context, account: String, entryId: String? = null, feedId: Long? = null): BriefDocument? {
        if (!accountPattern.matches(account)) return null
        if (entryId != null && !entryId.validId()) return null
        if (feedId != null && feedId <= 0L) return null
        val app = c.applicationContext
        val file = readerDatabase(app, account)
        if (!file.exists()) return null
        val db = runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        }.getOrNull() ?: return null
        return try {
            val where = StringBuilder("s.subscribed=1 AND trim(s.name) IN (?,?) AND a.html IS NOT NULL AND length(trim(a.html))>0")
            val args = mutableListOf(BRIEF_FEED_TITLE, LEGACY_BRIEF_FEED_TITLE)
            if (entryId != null) {
                where.append(" AND a.id=?")
                args.add(entryId)
            }
            if (feedId != null) {
                where.append(" AND a.source=?")
                args.add(feedId.toString())
            }
            db.rawQuery(
                """SELECT a.id,a.source,a.title,a.published,a.html,s.name
                    FROM articles a JOIN sources s ON a.source=s.feed
                    WHERE $where ORDER BY a.published DESC,a.rowid DESC LIMIT ${if (entryId == null) 8 else 1}""",
                args.toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val feed = cursor.getLong(1)
                    val title = cursor.getString(2).orEmpty().take(300)
                    val published = cursor.getLong(3)
                    val html = cursor.getString(4).orEmpty()
                    if (html.length > maxHtml) continue
                    val feedTitle = cursor.getString(5).orEmpty().trim()
                    if (!isBriefFeed(feedTitle) || (entryId != null && id != entryId) ||
                        (feedId != null && feed != feedId)) continue
                    val day = if (published > 0L) runCatching {
                        Instant.ofEpochSecond(published).atZone(ZoneId.systemDefault()).toLocalDate()
                    }.getOrNull() else null
                    val digest = runCatching {
                        BriefParser.parse(html, day, "rss:$feed:$id")
                    }.getOrNull() ?: continue
                    if (digest.items.none { it.kind == BriefItemKind.REPOSITORY }) continue
                    return@use BriefDocument(account, feed, feedTitle, id, title, day, digest)
                }
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { db.close() }
        }
    }

    /** Latest cached daily briefing for the current RSS account, never opening a network path. */
    fun latestForCurrent(c: Context): BriefDocument? {
        if (!Part.READ_YOU.enabled(c) || !Part.INTERESTS.enabled(c)) return null
        val account = ReaderSchedule.owner(c.applicationContext) ?: return null
        return loadCached(c.applicationContext, account)
    }
}

/**
 * One-time opaque notification claim. The Intent/PendingIntent carries only a random hex token;
 * the account, feed, article id and expiry stay in app-private storage and are re-validated
 * against the currently selected RSS account and its cached article when opened.
 */
internal object BriefNotices {
    const val ACTION = "site.litzs.pulse.OPEN_BRIEF"
    const val TOKEN_EXTRA = "site.litzs.pulse.brief_token"
    private const val PREFS = "rss-brief-notice"
    private const val KEY_TOKEN = "token"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_FEED = "feed"
    private const val KEY_ENTRY = "entry"
    private const val KEY_EXPIRES = "expires"
    private const val TTL = 7L * 24 * 60 * 60 * 1000
    private val tokenPattern = Regex("[0-9a-f]{32}")
    private val accountPattern = Regex("[0-9a-f]{64}")
    private fun prefs(c: Context, priority: ReaderPriority) = c.applicationContext.getSharedPreferences(
        if (priority == ReaderPriority.Urgent) PREFS else PREFS + "-" + priority.code, 0)

    fun isNotice(intent: Intent?): Boolean = intent?.action == ACTION

    fun tokenFrom(intent: Intent?): String? {
        if (!isNotice(intent)) return null
        return intent?.getStringExtra(TOKEN_EXTRA)?.takeIf { tokenPattern.matches(it) }
    }

    fun noticeIntent(c: Context, token: String): Intent =
        Intent(c, MainActivity::class.java).setAction(ACTION).putExtra(TOKEN_EXTRA, token)

    @Synchronized
    internal fun issue(c: Context, account: String, feedId: Long, entryId: String,
                       now: Long = System.currentTimeMillis(), priority: ReaderPriority = ReaderPriority.Urgent): String? {
        if (!Part.READ_YOU.enabled(c) || !Part.INTERESTS.enabled(c)) return null
        if (!accountPattern.matches(account) || feedId <= 0L || !entryId.validId()) return null
        if (ReaderSchedule.owner(c.applicationContext) != account) return null
        if (BriefSource.loadCached(c.applicationContext, account, entryId, feedId) == null) return null
        val token = UUID.randomUUID().toString().replace("-", "")
        val expires = if (now > Long.MAX_VALUE - TTL) Long.MAX_VALUE else now + TTL
        prefs(c, priority).edit().putString(KEY_TOKEN, token).putString(KEY_ACCOUNT, account)
            .putLong(KEY_FEED, feedId).putString(KEY_ENTRY, entryId).putLong(KEY_EXPIRES, expires).apply()
        return token
    }

    fun directIntent(c: Context, account: String, feedId: Long, entryId: String,
                     now: Long = System.currentTimeMillis(), priority: ReaderPriority = ReaderPriority.Urgent): android.app.PendingIntent? =
        issue(c, account, feedId, entryId, now, priority)?.let { ReaderCards.briefOpen(c, it, priority) }

    @Synchronized
    fun claim(c: Context, token: String?, now: Long = System.currentTimeMillis()): BriefDocument? {
        if (token == null || !tokenPattern.matches(token)) return null
        val p = ReaderPriority.entries.firstNotNullOfOrNull { priority ->
            val store = prefs(c, priority)
            val saved = store.getString(KEY_TOKEN, null)
            store.takeIf { saved != null && saved.length == token.length &&
                MessageDigest.isEqual(saved.toByteArray(), token.toByteArray()) }
        } ?: return null
        val account = p.getString(KEY_ACCOUNT, null).orEmpty()
        val feed = p.getLong(KEY_FEED, 0L)
        val entry = p.getString(KEY_ENTRY, null).orEmpty()
        val expires = p.getLong(KEY_EXPIRES, 0L)
        val enabled = Part.READ_YOU.enabled(c) && Part.INTERESTS.enabled(c)
        val doc = if (enabled && now >= 0L && now <= expires && accountPattern.matches(account) &&
            feed > 0L && entry.validId() && ReaderSchedule.owner(c.applicationContext) == account)
            BriefSource.loadCached(c.applicationContext, account, entry, feed) else null
        // A matching claim is one-shot even when the account, cache, module or content check fails.
        p.edit().clear().apply()
        return doc
    }

    @Synchronized
    fun clear(c: Context, priority: ReaderPriority? = null) {
        for (level in ReaderPriority.entries) {
            if (priority == null || priority == level) prefs(c, level).edit().clear().apply()
        }
    }
}
