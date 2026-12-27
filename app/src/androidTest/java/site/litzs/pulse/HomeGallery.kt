package site.litzs.pulse

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import java.io.File
import java.util.UUID
import site.litzs.pulse.data.Feed
import site.litzs.pulse.data.RssBatch
import site.litzs.pulse.data.RssEntry
import site.litzs.pulse.data.RssQuery
import site.litzs.pulse.data.RssSnapshot
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.ReaderStore
import site.litzs.pulse.rss.readerDatabase
import site.litzs.pulse.rss.readerScope

/** Synthetic subscriptions for the offline emulator only. Use the real store and media cache. */
internal class HomeGallery(private val c: Context) {
    private val account = readerScope("home-gallery", "synthetic", UUID.randomUUID().toString())
    private val previous = c.getSharedPreferences("rss-reader-clock", 0).getString("selected", null)
    private val media = File(c.cacheDir, "rss-media/$account")
    private val created = mutableListOf<File>()

    private fun artwork(index: Int, icon: Boolean = false): String {
        val url = "https://gallery.example.org/" + (if (icon) "author" else "poster") + "$index.png"
        val file = File(media, readerScope("image", account, url))
        created.add(file)
        media.mkdirs()
        val w = if (icon) 96 else 416
        val h = if (icon) 96 else 260
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val sky = listOf(0xff73b5c4, 0xff725f95, 0xffef9f67, 0xff75ae95)[index].toInt()
            val land = listOf(0xff13516a, 0xff352c5a, 0xff873b3b, 0xff115446)[index].toInt()
            if (icon) {
                canvas.drawColor(land)
                paint.color = sky
                canvas.drawCircle(48f, 52f, 36f, paint)
                paint.color = 0xffffedce.toInt()
                canvas.drawCircle(48f, 39f, 16f, paint)
                canvas.drawCircle(48f, 91f, 32f, paint)
            } else {
                paint.shader = LinearGradient(0f, 0f, 0f, 212f, sky, 0xffffdfa8.toInt(), Shader.TileMode.CLAMP)
                canvas.drawPaint(paint)
                paint.shader = null
                paint.color = 0xfffff0bd.toInt()
                canvas.drawCircle(310f - index * 63f, 78f + index * 8f, 39f, paint)
                for (layer in 0..2) {
                    val horizon = 119f + layer * 41
                    val hill = Path().apply {
                        moveTo(0f, 260f)
                        lineTo(0f, horizon + 5f)
                        for (k in 0..4) lineTo(k * 104f, horizon + ((index + k + layer) * 37 % 66) - 36f)
                        lineTo(416f, 260f)
                        close()
                    }
                    paint.color = land
                    paint.alpha = 110 + layer * 70
                    canvas.drawPath(hill, paint)
                }
            }
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        return url
    }

    fun show() {
        val now = System.currentTimeMillis() / 1000
        val feeds = listOf(
            Feed(1, "GitHub 项目雷达", "", 0, false),
            Feed(2, "每日邮件汇总", "", 0, false),
            Feed(3, "Releases from studio/paper", "", 0, false),
            Feed(4, "海边放映室", "", 0, false, kind = "bili"),
            Feed(5, "Quiet Trails", "", 0, false, kind = "youtube"),
            Feed(6, "林间来信", "", 0, false, kind = "bili"),
            Feed(7, "Slow Studio", "", 0, false, kind = "youtube"),
        )
        fun story(feed: Long, title: String, link: String, minutes: Int, poster: Int? = null) =
            RssEntry("sample-$minutes", feed, title, link, now - minutes * 60, "", minutes == 4 || minutes == 6 || feed > 2L && feed % 2L == 0L, false,
                thumbnail = poster?.let { artwork(it) }, sourceIcon = poster?.let { artwork(it, icon = true) })
        val today = java.time.LocalDate.now()
        val stories = listOf(
            story(1, "GitHub 项目雷达 · $today · 晚间版", "", 4),
            story(1, "GitHub 项目雷达 · $today · 午间版", "", 7),
            story(2, "每日邮件汇总 · $today · 从清晨到黄昏", "", 5),
            story(2, "每日邮件汇总 · ${today.minusDays(1)} · 旧期", "", 6),
            story(3, "v2.1 书签与批注同步", "https://github.com/studio/paper/releases/tag/v2.1", 16),
            story(4, "沿海公路的最后一班车", "https://www.bilibili.com/video/BV0000000001", 8, 0),
            story(5, "在山里等一场流星雨", "https://www.youtube.com/watch?v=abc123_XYz0", 12, 1),
            story(6, "黄昏的山谷里，藏着一间书店", "https://www.bilibili.com/video/BV0000000002", 28, 2),
            story(7, "给旧唱片做一个木架", "https://www.youtube.com/watch?v=abc123_XYz1", 44, 3),
            story(4, "雨后的港口", "https://www.bilibili.com/video/BV0000000003", 13),
        )
        SQLiteDatabase.openOrCreateDatabase(readerDatabase(c, account), null).use {
            val store = ReaderStore(it, account)
            store.saveSources(RssSnapshot(emptyList(), feeds, now))
            store.accept(RssQuery(), RssBatch(stories, null), System.currentTimeMillis())
        }
        ReaderSchedule.changed(c, account)
    }

    fun close() {
        ReaderSchedule.changed(c, previous)
        SQLiteDatabase.deleteDatabase(readerDatabase(c, account))
        created.forEach { it.delete() }
        media.delete()
    }
}
