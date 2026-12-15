package site.litzs.pulse

import android.net.Uri
import android.os.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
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

class ReadingPerformanceTest {
    @get:Rule val ui=createComposeRule()
    private val ctx=InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun hosted() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1" &&
            Build.HARDWARE in listOf("goldfish","ranchu"))
    }
    private val volume=Volume(digest("bench-book"),"山野札记","星河","TXT",1L,
        List(3){ Leaf("章节 "+it,"part-"+it) })

    private fun fixtureWindow(ctx:android.content.Context):android.view.Window {
        var c=ctx
        while(c is android.content.ContextWrapper) {
            if(c is android.app.Activity)return c.window
            c=c.baseContext
        }
        error("Compose host has no window")
    }

    private fun observe(label:String,window:android.view.Window,draws:MutableList<Long>?=null,work:(MutableList<Long>)->Unit) {
        val thread=HandlerThread("fixture-frames").apply{start()}
        val handler=Handler(thread.looper)
        val frames=java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val samples=mutableListOf<Long>()
        val lost=java.util.concurrent.atomic.AtomicInteger()
        val listener=android.view.Window.OnFrameMetricsAvailableListener { _,frame,drops->
            val ns=frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if(ns>0)frames.add(ns/1000000)
            lost.addAndGet(drops)
        }
        val runtime=Runtime.getRuntime()
        fun heapMiB()=(runtime.totalMemory()-runtime.freeMemory())/1048576L
        val first=heapMiB()
        val start=Debug.getPss()
        val high=java.util.concurrent.atomic.AtomicLong(start)
        val monitor=object:Runnable {
            override fun run(){
                high.set(maxOf(high.get(),Debug.getPss()))
                handler.postDelayed(this,200L)
            }
        }
        handler.post(monitor)
        ui.runOnUiThread {window.addOnFrameMetricsAvailableListener(listener,handler)}
        try {
            work(samples)
            ui.waitForIdle()
        }finally {
            ui.runOnUiThread {window.removeOnFrameMetricsAvailableListener(listener)}
            handler.removeCallbacks(monitor)
            thread.quitSafely()
            thread.join(3000)
        }
        val end=Debug.getPss()
        fun p95(series:Collection<Long>)=if(series.isEmpty())-1L else series.sorted()[(series.size*19-1)/20]
        val stats=Bundle()
        val p50=samples.sorted()[(samples.size-1)/2]
        val paint=if(draws==null)"" else {
            assertEquals("Every requested page must be drawn",samples.size,draws.size)
            " paintEvents="+draws.size+" paintMedianMs="+draws.sorted()[(draws.size-1)/2]+" paintP95Ms="+p95(draws)
        }
        stats.putString("stream","reader52="+label+" events="+samples.size+
            " interactionP95Ms="+p95(samples)+" frameP95Ms="+p95(frames)+
            " frames="+frames.size+" droppedReports="+lost.get()+" heapMiB="+first+"->"+heapMiB()+
            " pssMiB="+(start/1024)+"->"+(end/1024)+" peakMiB="+(maxOf(end,high.get())/1024)+" interactionMedianMs="+p50+paint)
        InstrumentationRegistry.getInstrumentation().sendStatus(2,stats)
        assertTrue(samples.size>=8)
    }

    @Test fun accessSourceAndCatalogJournalWithoutLoadingAnotherChapter() {
        val original=Sources.list(ctx)
        ShelfFixture().use {fixture->
            val source=ReadingSource(fixtureBook(fixture.origin+"/","本地书站"))
            Sources.change(ctx,listOf(source))
            var opened:Volume?=null
            try {
                val v=runBlocking {
                    val hit=Catalog.find(ctx,source,"远山").items.single()
                    Serials.add(ctx,source,hit,WebRules.chapters(ctx,source,hit.url),0)
                }
                opened=v
                val count=fixture.requests.size
                ui.setContent {
                    val scope=rememberCoroutineScope()
                    val session=remember {ReadingSession(ctx,v,scope)}
                    SerialTools(session,true)
                }
                fun visible(text:String) {
                    ui.waitUntil(12000){ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()}
                    ui.waitForIdle()
                }
                ui.onNodeWithText("当前书源").performClick()
                visible("本地书站")
                ui.onNodeWithText("站点登录").assertExists()
                ui.onNodeWithText("原站阅读与购买").assertDoesNotExist()
                ui.onNodeWithContentDescription("关闭面板").performClick()
                ui.waitUntil(6000){ui.onAllNodesWithText("本地书站").fetchSemanticsNodes().isEmpty()}
                assertEquals(count,fixture.requests.size)
                fixture.extraChapter=true
                ui.onNodeWithText("更新目录").performClick()
                visible("新增 1 章")
                assertEquals(3,ReaderStore.load(ctx,v.id).pages.size)
                val after=fixture.requests.size
                ui.onNodeWithText("目录日志").performClick()
                visible("导出当前")
                ui.onNodeWithText("导出当前").assertIsEnabled()
                assertEquals(after,fixture.requests.size)
            } finally {
                opened?.let {runBlocking {ReaderStore.remove(ctx,it)}}
                Sources.change(ctx,original,setOf(source.id))
            }
        }
    }

    @Test fun largeTypeWhileSwitchingTwoDeepGroupsAndFilteringDoesNotLoseTheFirstRow(){
        val rows=List(720){i->volume.copy(id=digest("group-book-"+i),
            title="山林间的月光与海岸的札记 "+(i+1),author="甲乙丙丁",percent=10)}
        val spring=FOLDER+"春日手抄"
        val autumn=FOLDER+"秋夜"
        var group by mutableStateOf(spring)
        var loading by mutableStateOf(false)
        var searching by mutableStateOf(false)
        var width by mutableIntStateOf(320)
        var height by mutableIntStateOf(688)
        var font by mutableFloatStateOf(1.45f)
        var mode by mutableStateOf(ShelfOptions(layout=1))
        ui.setContent {
            val metrics=LocalDensity.current
            val configuration=Configuration(LocalConfiguration.current).apply {
                fontScale=font
                screenHeightDp=height
                screenWidthDp=width
                orientation=if(width>height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            }
            val px=metrics.density*minOf(1f,390f/width)
            CompositionLocalProvider(LocalConfiguration provides configuration,LocalDensity provides Density(px,font)) {
                Column(Modifier.size(width.dp,height.dp)){
                    val results=when {loading->emptyList();searching->rows.take(3);else->rows}
                    ShelfHeader(rows,results,group,listOf("全部",spring,autumn),mode,FolderStyle(),
                        false,false,emptyList(),false,"",false,
                        select={},manage={},sortMode={},categoryChange={group=it},show={},keyword={},search={},
                        update={mode=it},unlock={},recent=null,read={})
                    ShelfGrid(results,rows,listOf("春日手抄","秋夜"),group,mode,false,false,false,false,emptyList(),
                        false,{},{},{},{},{},{},{},preparing=loading,searching=searching)
                }
            }
        }
        fun see(i:Int) {
            val tag="shelf-volume-"+rows[i].id
            ui.waitUntil(8000){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag(tag).assertIsDisplayed()
        }
        fun scroll(i:Int) {
            ui.onNodeWithTag("shelf-catalog").performScrollToIndex(i)
            see(i)
        }
        fun enter(category:String) {
            ui.runOnIdle {loading=true;group=category}
            ui.onNodeWithTag("shelf-catalog").assertDoesNotExist()
            ui.runOnIdle {loading=false}
        }
        ui.onNodeWithContentDescription("管理书架").assertIsDisplayed()
        ui.onNodeWithText("找书").assertIsDisplayed()
        scroll(599)
        enter(autumn)
        scroll(90)
        enter(spring)
        see(599)
        ui.runOnIdle {searching=true}
        see(0)
        ui.runOnIdle {searching=false}
        see(599)
        ui.runOnIdle {width=720;height=340;font=1.25f}
        see(599)
        ui.onNodeWithContentDescription("切换封面墙").performClick()
        see(599)
        ui.runOnIdle {width=760;height=960;font=1.10f}
        see(599)
        ui.onNodeWithContentDescription("切换列表").performClick()
        enter(autumn)
        see(90)
    }

    @Test fun shelfThousandThroughTheActualGrid(){
        lateinit var window:android.view.Window
        val rows=List(1000){i->volume.copy(id=digest("shelf-bench-"+i),title="山野札记 "+(i+1),
            author="虚构作者 "+(i%30),page=i%3,percent=i%100)}
        ui.setContent {
            window=fixtureWindow(androidx.compose.ui.platform.LocalView.current.context)
            Column(Modifier.fillMaxSize()){
                ShelfGrid(rows,rows,emptyList(),"全部",ShelfOptions(portrait=3,landscape=5),
                    false,false,false,false,emptyList(),false,{},{},{},{},{},{},{})
            }
        }
        ui.waitForIdle()
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(55)
        ui.waitForIdle()
        repeat(5){trial->observe("shelf1000 round="+(trial+1),window){times->
            val grid=ui.onAllNodes(hasScrollToIndexAction()).onFirst()
            grid.performTouchInput {swipeUp(durationMillis=240)}
            ui.waitForIdle()
            repeat(2){
                for (i in listOf(211,532,932,999,16,0)) {
                    val t=SystemClock.elapsedRealtime()
                    grid.performScrollToIndex(i)
                    ui.waitUntil(8000){ui.onAllNodesWithTag("shelf-volume-"+rows[i].id).fetchSemanticsNodes().isNotEmpty()}
                    times.add(SystemClock.elapsedRealtime()-t)
                }
            }
            ui.onNodeWithTag("shelf-volume-"+rows[0].id).assertIsDisplayed()
        }}
    }

    @Test fun longChaptersRemainInSequence(){
        lateinit var window:android.view.Window
        lateinit var r:ReadingSession
        data class Draw(val chapter:Int,val page:Int,val at:Long)
        val drawn=java.util.concurrent.atomic.AtomicReference(Draw(-1,-1,-1))
        val paint=mutableListOf<Long>()
        fun painted(section:Int,page:Int,start:Long?=null){
            ui.waitUntil(12000) {drawn.get().let {it.chapter==section && it.page==page && (start==null || it.at>=start)}}
            if(start!=null)paint.add((drawn.get().at-start+999_999L)/1_000_000L)
        }
        val path=File(ctx.cacheDir,"长章节分页计量.txt")
        path.writeText((1..21).joinToString("\n"){i->"第"+i+"章 海风\n"+
            List(if(i==1)500 else 84){j->"小巷第"+j+"段，远方的天空染上浅蓝。"+"潮水与盐粒穿过每个清晨。".repeat(4)}.joinToString("\n")})
        val work=runBlocking {
            ReaderStore.importBook(ctx,Uri.fromFile(path))
            ReaderStore.books(ctx).first {it.title=="长章节分页计量"}.copy(page=0,location="",offset=0)
        }
        assertEquals(21,work.pages.size)
        ui.setContent {
            window=fixtureWindow(androidx.compose.ui.platform.LocalView.current.context)
            val scope=rememberCoroutineScope()
            r=remember {ReadingSession(ctx,work,scope).also {it.isolate(true);it.set(ReadingStyle(animate=false,size=32))}}
            key(r.version){ NativePaper(r){ch,p->
                val last=drawn.get()
                if(ch!=last.chapter || last.page!=p)drawn.set(Draw(ch,p,SystemClock.elapsedRealtimeNanos()))
            } }
        }
        ui.waitUntil(25000){!r.busy && r.position.counter.isNotEmpty()}
        assertTrue(r.native)
        painted(0,0)
        fun visit(ch:Int) {
            ui.runOnUiThread {r.jump(Pointer(ch))}
            ui.waitUntil(12000){r.position.section==ch && r.position.counter.startsWith("1 / ")}
            assertEquals(work.pages[ch].title,r.position.title)
        }
        // Warm the renderer, text pipeline and both kinds of navigation before recording.
        ui.runOnUiThread {r.turn(true)}
        ui.waitUntil(8000){r.position.counter.startsWith("2 / ")}
        painted(0,1)
        visit(1);painted(1,0)
        visit(0);painted(0,0)
        repeat(5){trial->
            paint.clear()
            observe("pages round="+(trial+1),window,paint){times->
                repeat(100){page->
                    val before=r.position.cfi
                    val start=SystemClock.elapsedRealtime()
                    val tick=SystemClock.elapsedRealtimeNanos()
                    ui.runOnUiThread{r.turn(true)}
                    ui.waitUntil(8000){r.position.cfi!=before}
                    assertEquals(page+2,r.position.counter.substringBefore(" /").toInt())
                    times.add(SystemClock.elapsedRealtime()-start)
                    painted(0,page+1,tick)
                }
                assertEquals(0,r.position.section)
            }
            paint.clear()
            observe("chapters round="+(trial+1),window,paint){times->
                for(i in 1..20){
                    val start=SystemClock.elapsedRealtime()
                    val tick=SystemClock.elapsedRealtimeNanos()
                    visit(i)
                    times.add(SystemClock.elapsedRealtime()-start)
                    painted(i,0,tick)
                }
                assertTrue(r.native)
                assertEquals(20,r.position.section)
            }
            visit(0);painted(0,0)
        }
    }

}
