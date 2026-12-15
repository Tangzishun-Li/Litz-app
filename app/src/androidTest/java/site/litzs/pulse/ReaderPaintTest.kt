package site.litzs.pulse

import android.net.Uri
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.NativePaper

// Measure real Android frames. No test clock and no concurrent layout pass driven by a Compose rule.
class ReaderPaintTest {
    private val driver=InstrumentationRegistry.getInstrumentation()
    private val ctx=driver.targetContext
    @Before fun hosted() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1" &&
            Build.HARDWARE in listOf("goldfish","ranchu"))
    }

    @Test fun longChaptersRemainInSequence() {
        val path=File(ctx.cacheDir,"长章节分页计量.txt")
        path.writeText((1..21).joinToString("\n"){i->"第"+i+"章 海风\n"+
            List(if(i==1)500 else 84){j->"小巷第"+j+"段，远方的天空染上浅蓝。"+"潮水与盐粒穿过每个清晨。".repeat(4)}.joinToString("\n")})
        val work=runBlocking {
            ReaderStore.importBook(ctx,Uri.fromFile(path))
            ReaderStore.books(ctx).first {it.title=="长章节分页计量"}.copy(page=0,location="",offset=0)
        }
        assertEquals(21,work.pages.size)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var window:android.view.Window
            lateinit var session:ReadingSession
            data class Draw(val chapter:Int,val page:Int,val at:Long,val pointer:Pointer,val active:Boolean)
            val rendered=LinkedBlockingQueue<Draw>()
            val paint=mutableListOf<Long>()
            scenario.onActivity { host ->
                window=host.window
                host.setContent {
                    val scope=rememberCoroutineScope()
                    val r=remember { ReadingSession(ctx,work,scope).also {
                        it.isolate(true)
                        it.set(ReadingStyle(animate=false,size=32))
                        session=it
                    } }
                    val previous=remember { intArrayOf(-1,-1) }
                    key(r.version){ NativePaper(r){ch,p->
                        if(ch!=previous[0] || p!=previous[1]){
                            previous[0]=ch
                            previous[1]=p
                            rendered.offer(Draw(ch,p,SystemClock.elapsedRealtimeNanos(),r.position,r.native && !r.busy))
                        }
                    } }
                }
            }
            fun drawn(section:Int,page:Int):Draw {
                val draw=checkNotNull(rendered.poll(if(section==0 && page==0)25L else 12L,TimeUnit.SECONDS)){
                    "No native drawing for chapter $section page $page"
                }
                assertEquals(section,draw.chapter)
                assertEquals(page,draw.page)
                assertTrue(draw.active)
                assertEquals(section,draw.pointer.section)
                assertEquals(page+1,draw.pointer.counter.substringBefore(" /").toInt())
                assertEquals(work.pages[section].title,draw.pointer.title)
                return draw
            }
            var last=drawn(0,0)
            fun move(section:Int,page:Int,samples:MutableList<Long>?=null) {
                val tick=SystemClock.elapsedRealtimeNanos()
                driver.runOnMainSync {
                    if(page==0)session.jump(Pointer(section)) else session.turn(true)
                }
                val dispatched=SystemClock.elapsedRealtimeNanos()
                val next=drawn(section,page)
                if(page>0)assertNotEquals(last.pointer.cfi,next.pointer.cfi)
                if(samples!=null) {
                    samples.add((dispatched-tick+999_999L)/1_000_000L)
                    paint.add((next.at-tick+999_999L)/1_000_000L)
                }
                last=next
            }
            move(0,1)
            move(1,0)
            move(0,0)
            repeat(5){trial->
                paint.clear()
                observe("pages round="+(trial+1),window,paint){times->
                    repeat(100){page->move(0,page+1,times)}
                    assertEquals(0,last.chapter)
                }
                paint.clear()
                observe("chapters round="+(trial+1),window,paint){times->
                    for(i in 1..20)move(i,0,times)
                    assertEquals(20,last.chapter)
                }
                move(0,0)
            }
        }
    }
}
