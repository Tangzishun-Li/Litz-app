package site.litzs.pulse.reader

/** One monotonic clock per open reader. Time spent paused, on a panel or locked
 * is never inferred from the next resume. Keep subsecond reading across page turns. */
internal class ReadingClock(private val credit:(chapter:Int,seconds:Long)->Unit) {
    private var chapter:Int?=null
    private var previous:Long?=null
    private var remainder=0L

    fun sample(now:Long,next:Int?) {
        val before=previous
        previous=now
        val was=chapter
        chapter=next
        if(was==null || before==null || now<=before)return
        // A delayed tick after a deep sleep cannot be trusted as foreground time.
        if(now-before>30_000L)return
        val active=(now-before)+remainder
        remainder=active%1000
        val seconds=active/1000
        if(seconds>0)credit(was,seconds)
    }
}
