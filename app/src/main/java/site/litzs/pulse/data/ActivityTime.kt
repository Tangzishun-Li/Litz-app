package site.litzs.pulse.data

import android.content.Context
import java.time.LocalDate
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
    @Synchronized fun heard(c:Context,millis:Long) {
        if (millis !in 1..30_000) return
        val key = "ms-"+LocalDate.now()
        val p = music(c)
        p.edit().putLong(key,p.getLong(key,0L)+millis).apply()
    }

    // Only aggregate day totals travel in this optional section of a protected archive.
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
                if (date(day)) totals.put(day,v.coerceAtMost(if (kind=="reading") 86_400L else 86_400_000L))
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
                require(days.getLong(key) in 0..(if(kind=="reading") 86_400L else 86_400_000L))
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
