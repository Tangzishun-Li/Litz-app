// SPDX-License-Identifier: GPL-3.0-only
// Litz adaptation (2026-12-15), HapeLee/legado-with-MD3 28b77d58c396a6c8fcb80184aef49211185dab04,
// help/book/BookExtensions.kt, Book.simulatedTotalChapterNum. Count complete calendar days
// even across months. The full index, downloaded files and previous position are never shortened.
package site.litzs.pulse.reader

import android.content.Context
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import org.json.JSONObject
import site.litzs.pulse.data.ReaderStore

internal data class ChapterPace(
    val starts:LocalDate?=null,val initial:Int=0,val daily:Int=1,val comments:Boolean=false
) {
    val active get()=starts!=null
    fun limit(total:Int,current:Int,date:LocalDate=LocalDate.now()):Int {
        val first=starts ?: return total
        if(total<=0)return 0
        val days=(ChronoUnit.DAYS.between(first,date)+1).coerceAtLeast(0)
        return (initial+days*daily).coerceIn(1L,total.toLong()).toInt()
            .coerceAtLeast(current.coerceIn(0,total-1)+1)
    }
    fun json()=JSONObject().put("date",starts?.toString()).put("initial",initial)
        .put("daily",daily).put("comments",comments)
    fun save(c:Context,id:String) {
        val e=ReaderStore.prefs(c).edit()
        if(this==ChapterPace())e.remove(id+"pace")
        else e.putString(id+"pace",json().toString())
        e.apply()
    }
    companion object {
        fun read(o:JSONObject)=ChapterPace(
            o.optString("date").takeIf {it.isNotBlank()}?.let { LocalDate.parse(it) },
            o.optInt("initial").coerceIn(0,1_000_000),o.optInt("daily",1).coerceIn(1,10_000),o.optBoolean("comments")
        )
        fun load(c:Context,id:String):ChapterPace=runCatching {
            ReaderStore.prefs(c).getString(id+"pace",null)?.let { read(JSONObject(it)) }
        }.getOrNull()?:ChapterPace()
    }
}
