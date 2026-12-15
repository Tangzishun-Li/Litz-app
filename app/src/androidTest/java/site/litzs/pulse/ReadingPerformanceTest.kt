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
        var query by mutableStateOf("札记")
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
                    val results=when {loading->emptyList();searching && query=="札记"->rows.take(3);else->rows}
                    ShelfHeader(rows,results,group,listOf("全部",spring,autumn),mode,FolderStyle(),
                        false,false,emptyList(),false,"",false,
                        select={},manage={},sortMode={},categoryChange={group=it},show={},keyword={},search={},
                        update={mode=it},unlock={},recent=null,read={})
                    ShelfGrid(results,rows,listOf("春日手抄","秋夜"),group,mode,false,false,false,false,emptyList(),
                        false,{},{},{},{},{},{},{},preparing=loading,searching=searching,query=query)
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
        ui.runOnIdle {query="山林"}
        scroll(530)
        ui.runOnIdle {loading=true;query="海岸"}
        ui.onNodeWithTag("shelf-catalog").assertDoesNotExist()
        ui.runOnIdle {loading=false}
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

    @Test fun workAndResumeHaveSeparateTouchTargetsOnANarrowScreen() {
        val sources=listOf("山间","海岸").mapIndexed {i,name->ReadingSource(fixtureBook("https://work$i.invalid/",name))}
        val hit=ShelfHit("远山来信","阿青","/title")
        val owned=volume.copy(id=Serials.id(sources.first(),hit),title=hit.title,author=hit.author,kind="连载",percent=71)
        val index=SourceIndex(sources)
        val shelf=ShelfWorkIndex(ctx,listOf(owned))
        val search=AcrossLibraries(SearchScope(all=true))
        search.sent="远山"
        search.total=sources.size
        for(site in sources) {
            search.pages[site.id]=SearchPage(site,Listing(listOf(hit)))
            search.works.add(site,listOf(hit))
        }
        val actions=mutableListOf<String>()
        ui.setContent {
            Column(Modifier.size(320.dp,640.dp)) {
                SearchLibraries(search,index,shelf,onList={fail("Unexpected catalog")},
                    onBook={page,_->actions.add(page.site.id)},onLocal={actions.add(it.id)},
                    onSources={},onRules={},onEdit={},onAccess={_,_->},onLogin={},discover={_,_->})
            }
        }
        ui.waitUntil(8000){ui.onAllNodesWithTag("result-work").fetchSemanticsNodes().size==1}
        val work=ui.onNodeWithTag("result-work")
        val resume=ui.onNodeWithTag("result-on-shelf")
        work.assertIsDisplayed().assertTextContains(hit.title).performTouchInput {click(center)}
        val alternate=ui.onNodeWithTag("result-edition-"+sources.last().id)
        alternate.assertIsDisplayed()
        ui.runOnIdle {assertTrue(actions.isEmpty())}
        work.performTouchInput {click(center)}
        alternate.assertDoesNotExist()
        ui.runOnIdle {assertTrue(actions.isEmpty())}
        resume.assertIsDisplayed().assertTextContains("在架").performTouchInput {click(center)}
        ui.runOnIdle {assertEquals(listOf(owned.id),actions)}
    }

    @Test fun shortPreviewCanReachTheLastSourceAndSubmitTheRemainingSelection() {
        val items=List(64){i->RuleItem.from(fixtureBook("https://s$i.invalid/","清单书源 "+(i+1)),"books")}
        val doc=RuleDocument(io.legado.app.data.entities.RuleSubType.BOOK_SOURCE,items)
        val plan=RulePlan(null,doc,items.map {RuleChoice(it,null,RuleStatus.NEW)},0)
        var submitted=emptySet<String>()
        ui.setContent {
            Column(Modifier.size(320.dp,265.dp)) {
                RulePreview(plan,true,{}) { ids,_->submitted=ids }
            }
        }
        ui.onNodeWithTag("rule-preview-rows").performScrollToIndex(items.size)
        ui.onNodeWithText("清单书源 64").assertIsDisplayed().performClick()
        ui.onNodeWithText("导入所选  63").assertIsDisplayed().performClick()
        ui.runOnIdle {assertEquals(plan.selected-items.last().id,submitted)}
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

}
