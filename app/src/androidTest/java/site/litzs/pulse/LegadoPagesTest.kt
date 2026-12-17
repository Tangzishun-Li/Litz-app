package site.litzs.pulse

import android.net.Uri
import android.os.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.feature.reader.core.gesture.ReaderTapAction
import java.io.File
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.*

class LegadoPagesTest{
    @get:Rule val ui=createComposeRule()
    val ctx=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var volume:Volume
    @Before fun create(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && Build.HARDWARE in listOf("goldfish","ranchu"))
        val f=File(ctx.cacheDir,"原生分页回归.txt")
        f.writeText((1..3).joinToString("\n"){n->
            "第"+n+"章 远山\n"+(1..172).joinToString("\n") {
                "第"+it+"天的山间小路被雨水打湿，云朵在树影中慢慢上升。"+if(it==78) "蓝色的伞" else "天气晴好。"
            }
        })
        volume=runBlocking{
            ReaderStore.importBook(ctx,Uri.fromFile(f))
            ReaderStore.books(ctx).first{it.title=="原生分页回归"}.copy(page=0,location="",offset=0)
        }
    }
    @Test fun pageGeometry(){
        val time=SystemClock.elapsedRealtime()
        val layout=NativeLayout(ctx,volume,ReadingStyle(),1080,1800,2.5f)
        val p=runBlocking{layout.pages(0)}
        android.util.Log.i("LitzBench","native layout ms="+(SystemClock.elapsedRealtime()-time)+" pages="+p.size)
        assertTrue(p.size>6)
        val doc=p.first().text
        assertEquals(doc.body.replace("\n",""),p.joinToString(""){a->a.glyphs.joinToString(""){it.value}})
        for(a in p){
            assertTrue(a.glyphs.all {it.bounds.left>=0 && it.bounds.right<1082 && it.baselinePx<1801})
            assertEquals(a.first,doc.range(a.pointer(3).cfi)?.first)
        }
        assertEquals(45..79,doc.range(doc.cfi(45,80)))
        assertEquals(ReaderTapAction.ADD_BOOKMARK,actionGrid(DEFAULT_GRID).actionAt(.5f,.86f,1f,1f))
    }

    @Test fun asymmetricEdgesChangePaginationWithoutLosingTextOrAnchors() {
        val original=ReadingStyle.load(ctx,restored=JSONObject().put("side",14).put("margin",7).put("footer",false))
        assertEquals(14,original.rightInset)
        assertEquals(7,original.bottomInset)
        assertEquals(0,original.heading)
        assertFalse(original.showFooter)
        val style=original.copy(right=55,bottom=40,titleScale=148,titleGap=160,
            spacing=-1,heading=3,footer=true,showTime=false,folioSize=15,rules=true)
        assertEquals(style,ReadingStyle.load(ctx,restored=style.json()))
        assertEquals("山行 · 夜渡",style.headingText("山行","夜渡"))
        val reset=style.resetPage()
        assertEquals(style.titleScale,reset.titleScale)
        assertEquals(style.spacing,reset.spacing)
        assertEquals(ReadingStyle().rightInset,reset.rightInset)
        val layout=NativeLayout(ctx,volume,style,1080,1800,2.5f)
        val pages=runBlocking {layout.pages(0)}
        assertEquals(layout.paint.textSize*1.48f,layout.titlePaint.textSize,.01f)
        val doc=pages.first().text
        assertEquals(doc.body.replace("\n",""),pages.joinToString(""){p->p.glyphs.joinToString(""){it.value}})
        pages.forEach {p->
            assertTrue(p.glyphs.all {it.bounds.left>=34f && it.bounds.right<=948f && it.baselinePx<=1701f})
            assertEquals(p.first,doc.range(p.pointer(3).cfi)?.first)
        }
    }

    @Test fun navigateMarkAndSwitch(){
        lateinit var r:ReadingSession
        var heightFraction by mutableFloatStateOf(1f)
        ui.setContent {
            val scope=rememberCoroutineScope()
            r=remember{ReadingSession(ctx,volume,scope).also{
                it.set(ReadingStyle(tap=3,animate=false))
                it.save(emptyList())
            }}
            Box(Modifier.fillMaxWidth().fillMaxHeight(heightFraction)){
                BookmarkPull(r) {
                    if(r.native)NativePaper(r)
                    else key(r.version) {PaperView(r.book,r.config(),r.port,Modifier.fillMaxSize(),r::event)}
                }
            }
        }
        fun waitFor(f:()->Boolean)=ui.waitUntil(20000,f)
        waitFor{!r.busy}
        assertTrue(r.native)
        fun page()=r.position.counter.substringBefore(" /").toInt()
        val times=mutableListOf<Long>()
        repeat(9){
            val from=page()
            val t=SystemClock.elapsedRealtime()
            ui.runOnUiThread{r.tap(.91f,.57f)}
            waitFor{page()==from+1}
            times.add(SystemClock.elapsedRealtime()-t)
        }
        android.util.Log.i("LitzBench","native position medianMs="+times.sorted()[4]+" samples="+times)
        ui.runOnUiThread{repeat(4){r.turn(false)}}
        waitFor{page()==6}
        val point=r.position
        // Shrink and expand the actual canvas like the IME under an input sheet.
        ui.runOnUiThread {heightFraction=.61f}
        waitFor {r.position.counter!=point.counter}
        assertEquals(point.cfi,r.position.cfi)
        ui.runOnUiThread {heightFraction=1f}
        waitFor {r.position.counter==point.counter}
        assertEquals(point,r.position)
        ui.onRoot().performTouchInput {swipe(Offset(center.x,height*.25f),Offset(center.x,height*.65f),280)}
        waitFor{r.currentMark!=null}
        ui.runOnUiThread{r.tap(.5f,.9f)}
        waitFor{r.currentMark==null}
        ui.onRoot().performTouchInput { longClick(center) }
        waitFor{r.selection!=null}
        ui.runOnUiThread{
            r.endSelection()
            r.query="蓝色的伞"
            r.search()
        }
        waitFor{!r.matching}
        assertEquals(3,r.results.size)
        ui.runOnUiThread{r.jump(r.results.last().dest,hit=true)}
        waitFor{r.position.section==2}
        ui.runOnUiThread{r.previousLocation()}
        waitFor{r.position.section==0}
        assertEquals(point.cfi,r.position.cfi)
        ui.runOnUiThread {
            // An explicit result jump wins even if a long queue of taps is waiting.
            repeat(42){r.turn(true)}
            r.jump(Pointer(2))
            r.jump(Pointer(1))
            r.jump(point)
        }
        waitFor{r.position.cfi==point.cfi && r.position.section==0}
        ui.waitForIdle()
        assertEquals(point.cfi,r.position.cfi)
        ui.runOnUiThread{r.set(r.style.copy(nativePages=false))}
        waitFor{!r.busy}
        assertEquals(r.error,"",r.error)
        val text=ChapterText.read(ctx,volume,0)
        val web=r.position
        val nativeAt=text.range(point.cfi)!!.first
        val webAt=checkNotNull(text.range(web.cfi)){web.cfi}.first
        assertTrue("expected "+point.cfi+" got "+web.cfi,webAt in (nativeAt-600).coerceAtLeast(0)..nativeAt+26)
        ui.runOnUiThread{r.set(ReadingStyle())}
        waitFor{!r.busy}
        assertTrue(r.native)
        assertTrue(text.range(r.position.cfi)!!.first<=webAt)
    }
}
