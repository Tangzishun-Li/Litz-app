package site.litzs.pulse.data

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Playback is measured from advancing media time, capped by elapsed time, never by the seek offset. */
internal class ListeningMeter(private val record: (Long) -> Unit) {
    private var lastClock = -1L
    private var lastPosition = 0
    private var pending = 0L

    fun tick(clock: Long, position: Int, audible: Boolean) {
        val elapsed = clock - lastClock
        val moved = position.toLong() - lastPosition
        if (audible && lastClock >= 0 && elapsed in 1..5_000 && moved in 1..(elapsed + 350)) {
            pending += minOf(elapsed, moved)
        }
        lastClock = if (audible) clock else -1L
        lastPosition = position
        if (pending >= 15_000 || !audible) flush()
    }

    fun stop() {
        lastClock = -1L
        flush()
    }
    private fun flush() {
        if (pending > 0) record(pending)
        pending=0
    }
}

internal object ActivityTime {
    fun music(c:Context) = c.getSharedPreferences("litz_listening",Context.MODE_PRIVATE)
    private const val HOURS = "activity-hour-"
    private fun unpack(value: String?): List<Long> {
        if (value == null || value.length > 256) return emptyList()
        val row = value.split(',')
        if (row.size != 24) return emptyList()
        return row.map { it.toLongOrNull()?.takeIf { n -> n in 0..7_200_000L } ?: return emptyList() }
    }

    fun heard(c: Context, millis: Long, end: Long = System.currentTimeMillis()) {
        if (millis !in 1..30_000) return
        record(music(c), millis, end, null, 0)
    }
    fun read(c: Context, id: String, page: Int, seconds: Long, end: Long = System.currentTimeMillis()) {
        if (seconds !in 1..300 || !Part.READER.enabled(c) || ReaderStore.prefs(c).getBoolean(id+"noRecord",false) ||
            site.litzs.pulse.reader.ShelfFolders.isPrivate(c,id)) return
        record(ReaderStore.prefs(c), seconds * 1000, end / 1000 * 1000, id, page)
    }

    @Synchronized private fun record(p: SharedPreferences, elapsed: Long, end: Long, id: String?, section: Int) {
        val e = p.edit()
        fun increment(key: String, units: Long) {
            e.putLong(key, p.getLong(key, 0L) + units)
        }
        val parts = timeSlices(end, elapsed, ZoneId.systemDefault())
        if (id != null) {
            increment(id + "seconds", elapsed / 1000)
            increment(id + "chapter-" + section.coerceAtLeast(0), elapsed / 1000)
            e.putLong(id + "opened", end / 1000)
        }
        for ((day, spans) in parts.groupBy { it.day }) {
            val total = spans.sumOf { it.millis }
            if (id == null) increment("ms-" + day, total)
            else {
                increment("day-" + day, total / 1000)
                increment(id + "day-" + day, total / 1000)
            }
            val key = HOURS + day
            val row = unpack(p.getString(key, null)).ifEmpty { List(24) { 0L } }.toMutableList()
            for (span in spans) row[span.hour] = (row[span.hour] + span.millis).coerceAtMost(7_200_000L)
            e.putString(key, row.joinToString(","))
        }
        e.apply()
    }

    suspend fun report(c: Context, range: DateWindow, parts: Set<Part>) = withContext(Dispatchers.IO) {
        val reading = if (Part.READER in parts) ReaderStore.prefs(c) else null
        val listening = if (Part.MUSIC in parts) music(c) else null
        TimeReport.build(range, { day ->
            TimePair((reading?.getLong("day-" + day, 0L) ?: 0L).coerceIn(0,90_000) * 1000,
                (listening?.getLong("ms-" + day, 0L) ?: 0L).coerceIn(0,90_000_000))
        }, { day ->
            val r = unpack(reading?.getString(HOURS + day, null))
            val l = unpack(listening?.getString(HOURS + day, null))
            if (r.isEmpty() && l.isEmpty()) emptyList()
            else List(24) { TimePair(r.getOrNull(it) ?: 0L, l.getOrNull(it) ?: 0L) }
        })
    }

    // Daily totals and the more sensitive hourly breakdown have separate consent switches.
    private fun date(raw: String) = raw.length == 10 && runCatching { LocalDate.parse(raw) }.isSuccess
    private fun channels(c:Context) = listOf(
        Triple("reading",ReaderStore.prefs(c),"day-"),
        Triple("listening",music(c),"ms-")
    )
    fun export(c:Context) = JSONObject().apply {
        for ((kind,prefs,prefix) in channels(c)) {
            val totals=JSONObject()
            for ((k,v) in prefs.all) {
                if (!k.startsWith(prefix) || v !is Long || v<=0) continue
                val day=k.removePrefix(prefix)
                if (date(day)) totals.put(day,v.coerceAtMost(if (kind=="reading") 90_000L else 90_000_000L))
            }
            if (totals.length()>0) put(kind,totals)
        }
    }

    fun validate(data:JSONObject) {
        for (kind in listOf("reading","listening")) {
            if (!data.has(kind)) continue
            val days=data.getJSONObject(kind)
            require(days.length()<=36_600)
            for (key in days.keys()) {
                require(date(key))
                require(days.getLong(key) in 0..(if(kind=="reading") 90_000L else 90_000_000L))
            }
        }
    }

    @Synchronized fun merge(c:Context,data:JSONObject) {
        validate(data)
        for ((kind,prefs,prefix) in channels(c)) {
            val days=data.optJSONObject(kind) ?: continue
            val edit=prefs.edit()
            for (day in days.keys()) {
                val key=prefix+day
                val value=days.getLong(day)
                // BookTransfer has already restored the reading time for newly added books.
                if (value>prefs.getLong(key,0L)) edit.putLong(key,value)
            }
            edit.apply()
        }
    }

    @Synchronized fun hours(c: Context) = JSONObject().apply {
        for ((kind, p, prefix) in channels(c)) {
            val days = JSONObject()
            for ((k,v) in p.all) {
                if (!k.startsWith(HOURS) || v !is String) continue
                val calendarDate = k.removePrefix(HOURS)
                val row = unpack(v)
                if (!date(calendarDate) || row.size != 24) continue
                val units = if (kind == "reading") 1000L else 1L
                if (row.sum() in 1..minOf(p.getLong(prefix + calendarDate, 0L).coerceAtMost(90_000_000L) * units, 90_000_000L))
                    days.put(calendarDate, v)
            }
            if (days.length() > 0) put(kind, days)
        }
    }

    fun validateHours(data: JSONObject, totals: JSONObject) {
        for (kind in data.keys()) {
            require(kind == "reading" || kind == "listening")
            val days = data.getJSONObject(kind)
            val available = totals.getJSONObject(kind)
            require(days.length() <= 36_600)
            for (day in days.keys()) {
                val row = unpack(days.getString(day))
                require(date(day) && row.size == 24)
                val limit = available.getLong(day) * if (kind == "reading") 1000L else 1L
                require(row.sum() <= limit)
            }
        }
    }

    @Synchronized fun mergeHours(c: Context, data: JSONObject, totals: JSONObject) {
        validateHours(data, totals)
        for ((kind, p, _) in channels(c)) {
            val days = data.optJSONObject(kind) ?: continue
            val edit = p.edit()
            for (day in days.keys()) {
                val key = HOURS + day
                val row = days.getString(day)
                // Never add records twice or mix two alternative histories of the same day.
                if (unpack(row).sum() > unpack(p.getString(key, null)).sum()) edit.putString(key, row)
            }
            edit.apply()
        }
    }

    fun seven(c:Context,part:Part,today:LocalDate=LocalDate.now()):List<Long> {
        if (!part.enabled(c)) return List(7){0L}
        require(part==Part.READER || part==Part.MUSIC)
        val p=if (part==Part.READER) ReaderStore.prefs(c) else music(c)
        return List(7) { i ->
            val day=today.minusDays(6L-i)
            if (part==Part.READER) p.getLong("day-"+day,0L).coerceAtLeast(0L)
            else p.getLong("ms-"+day,0L).coerceAtLeast(0L)/1000
        }
    }
}
