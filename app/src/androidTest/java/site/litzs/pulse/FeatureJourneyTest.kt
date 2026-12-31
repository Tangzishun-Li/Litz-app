package site.litzs.pulse

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.RuleSub
import java.io.File
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

class FeatureJourneyTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    private val driver=InstrumentationRegistry.getInstrumentation()
    private val c get() = driver.targetContext

    @Before fun isolate() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        check(Build.HARDWARE in setOf("goldfish","ranchu"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
        waitVisible("home-date")
    }
    private fun waitVisible(tag:String) {
        ui.waitUntil(15_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.onNodeWithTag(tag).assertIsDisplayed()
    }
    private fun openShelf() {
        ui.onNodeWithTag("dock-BOOKS").assertTextContains("阅读").performClick()
        waitVisible("shelf-header")
        ui.onNodeWithTag("dock-BOOKS").assertIsSelected()
    }
    private fun revealActivity() {
        ui.onNodeWithTag("home-list").performScrollToNode(hasTestTag("home-activity"))
        ui.onNodeWithTag("home-activity").performScrollTo().assertIsDisplayed()
    }
    private fun waitText(text:String,part:Boolean=false) {
        try {
            ui.waitUntil(15000) { ui.onAllNodesWithText(text,substring=part).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        } catch(e:Throwable) { throw AssertionError("Missing "+text,e) }
    }
    private fun tap(text:String) {
        waitText(text)
        ui.onAllNodesWithText(text).onFirst().performClick()
        ui.waitForIdle()
    }
    private fun leave() {
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }
    private fun shot(name:String){
        if(InstrumentationRegistry.getArguments().getString("gallery")!="1")return
        ui.waitForIdle()
        android.os.SystemClock.sleep(450)
        val bitmap=checkNotNull(driver.uiAutomation.takeScreenshot())
        val directory=File(c.getExternalFilesDir(null),"gallery").apply{mkdirs()}
        try { File(directory,name+".png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) } }
        finally { bitmap.recycle() }
    }
    @Test fun settingsAndDiagnosticsAreReachable(){
        ui.onNodeWithTag("dock-SETTINGS").performClick()
        waitText("账号设置")
        ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText("当前版本  " + BuildConfig.VERSION_NAME))
        ui.onNodeWithText("当前版本  " + BuildConfig.VERSION_NAME).assertIsDisplayed()
        var origin = ""
        fun enter(label:String,result:String,part:Boolean=false) {
            origin = label
            ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText(label))
            tap(label)
            waitText(result,part)
        }
        fun up() {
            leave()
            ui.waitUntil(8_000) {
                ui.onAllNodesWithTag("litz-settings-list").fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodesWithTag("litz-return-destination").fetchSemanticsNodes().isEmpty()
            }
            // The list restores its position. Its heading may not even be composed
            // when we return from destinations near the bottom, such as Updates.
            ui.onNodeWithTag("litz-settings-list").assertIsDisplayed()
            ui.onNode(hasText(origin) and hasAnyAncestor(hasTestTag("litz-settings-list"))).assertIsDisplayed()
        }
        enter("账号设置","已绑定这台手机")
        ui.onNodeWithText("跨设备同步").assertHasClickAction()
        ui.onNodeWithText("一次性令牌").assertDoesNotExist()
        ui.onNodeWithText("RustDesk ID").assertDoesNotExist()
        ui.onNodeWithText("Token").assertDoesNotExist()
        tap("服务地址与绑定")
        waitText("查看服务地址")
        ui.onNodeWithText("隐藏地址").assertDoesNotExist()
        ui.onNodeWithText("一次性令牌").assertDoesNotExist()
        tap("使用新令牌重新绑定")
        waitText("一次性令牌")
        ui.onNodeWithContentDescription("返回账号设置").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("一次性令牌").assertDoesNotExist()
        tap("测试连接")
        waitText("用量与内容  ",true)
        waitText("设备监控  ",true)
        up()
        val devicePlan = "查看时每 10 秒"
        val currentPage = hasAnyAncestor(hasTestTag("litz-current-page"))
        fun nasEntry(): SemanticsNodeInteraction {
            ui.onNode(currentPage and hasText("设备总览")).assertIsDisplayed()
            ui.onNode(currentPage and hasText(devicePlan, substring = true)).assertIsDisplayed()
            return ui.onNode(currentPage and hasAnyAncestor(hasTestTag("nas-device-row")) and hasText("飞牛 NAS"))
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
        fun gatewayEntry(): SemanticsNodeInteraction {
            // The overview row also contains "线路与容器". Wait for the NAS detail page.
            waitText("设备与巡检  ·  只读")
            return ui.onNode(currentPage and hasText("线路与容器"))
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
        enter("设备总览", devicePlan, true)
        nasEntry().performClick()
        gatewayEntry().performClick()
        waitText("暂时连不上网关")
        ui.onNodeWithContentDescription("刷新网关状态").assertIsDisplayed()
        leave()
        gatewayEntry()
        leave()
        waitText(devicePlan, true)
        ui.waitUntil(8_000) {
            ui.onAllNodesWithTag("litz-return-destination").fetchSemanticsNodes().isEmpty()
        }
        nasEntry()
        up()
        enter("桌面小组件","款样式",true)
        up()
        ui.onNodeWithTag("litz-settings-list").performScrollToNode(hasText("设备与巡检"))
        ui.onNodeWithText("设备与巡检").assertIsDisplayed()
        enter("设备管理","台已登记",true)
        up()
        enter("模块与底部导航","底部导航")
        up()
        enter("刷新与提醒","全局计划")
        up()
        enter("云端书库","与已绑定的服务器同步")
        ui.onNodeWithContentDescription("检查书库状态").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        val connectivity=checkNotNull(c.getSystemService(android.net.ConnectivityManager::class.java))
        try {ui.waitUntil(8_000) {connectivity.activeNetwork==null}}
        catch(e:Throwable){throw AssertionError("离线测试网络仍连接，不能用在线结果验证断网重试",e)}
        enter("应用更新","检查更新")
        tap("检查更新")
        waitText("暂时无法获取",true)
        Assert.assertFalse(AppUpdate.state.value.checking)
        Assert.assertFalse(AppUpdate.state.value.fetching)
        tap("检查更新")
        waitText("暂时无法获取",true)
        ui.onNodeWithTag("litz-updates").performScrollToNode(hasText("查看预览版"))
        tap("查看预览版")
        waitText("暂时无法获取预览版",true)
        Assert.assertTrue(AppUpdate.previews.value.unavailable)
        Assert.assertFalse(AppUpdate.previews.value.loading)
        Assert.assertFalse(AppUpdate.state.value.fetching)
        up()
        enter("关于 Litz","开发者　",true)
    }
    @Test fun activityCardAndCollection() {
        revealActivity()
        ui.onNodeWithText("查看统计").assertIsDisplayed()
        ui.onNode(hasText("近七天") and hasAnyAncestor(hasTestTag("home-activity"))).assertDoesNotExist()
        ui.onNodeWithTag("activity-period").assertTextContains("今日时光").performClick()
        ui.onNodeWithTag("activity-week").assertIsDisplayed().performClick()
        ui.onNodeWithTag("activity-period").assertTextContains("近七天").performClick()
        ui.onNodeWithTag("activity-today").assertIsDisplayed().performClick()
        ui.onNodeWithTag("activity-period").assertTextContains("今日时光")
        ui.onNode(hasContentDescription("阅读近七天",substring=true)).performClick()
        waitVisible("shelf-header")
        leave()
        waitVisible("home-list")
        revealActivity()
        ui.onNode(hasText("听歌") and hasAnyAncestor(hasTestTag("home-activity"))).assertIsDisplayed().performClick()
        waitText("在线听")
        ui.onNodeWithTag("music-tab-0").assertIsSelected()
        ui.onNodeWithTag("music-tab-2").assertTextContains("在线听").assertIsDisplayed().performClick()
        // The paired fixture starts on All. Keep this journey on the phone across the source sheet.
        waitText("一次查看多个版本")
        ui.onNodeWithTag("music-tab-2").assertIsSelected()
        ui.onNodeWithText("手机").assertIsDisplayed().performClick()
        waitText("从手机开始")
        ui.onNodeWithTag("music-finder-query").assertIsDisplayed()
        tap("分源搜索")
        waitText("搜索音乐")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithText("搜索音乐").fetchSemanticsNodes().isEmpty() }
        waitText("从手机开始")
        ui.onNodeWithContentDescription("在手机搜索").assertIsDisplayed().assertIsEnabled()
        leave()
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("music-home").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("music-tab-0").assertIsSelected()
        ui.onNodeWithContentDescription("搜索音乐").assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithTag("dock-LIBRARY").assertTextContains("工具组").performClick()
        waitVisible("library-list")
        ui.onNodeWithTag("library-list").performScrollToNode(hasText("博客工作室"))
        tap("博客工作室")
        waitText("博客",true)
    }
    @Test fun timeDetailsCanMoveAcrossPeriodsAndScrubWithoutChangingTheTab() {
        revealActivity()
        tap("查看统计")
        waitText("每小时")
        tap("全屏")
        ui.onNodeWithContentDescription("时长分布图，左右划动选择时段").performTouchInput { swipeLeft() }
        tap("周")
        tap("星期分布")
        ui.onNodeWithContentDescription("上一周期").performClick()
        waitText("星期分布")
        tap("月")
        tap("按小时")
        tap("年")
        tap("自定")
        waitText("起始日期")
        waitText("结束日期")
        tap("展开时段明细")
        waitText("收起明细")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        waitVisible("home-activity")
        ui.onNodeWithTag("activity-period").assertTextContains("今日时光")
    }

    @Test fun addDeskSeparatesBookListsFromDetailsAndNeverDialsWhileReviewing() {
        openShelf()
        ui.onNodeWithContentDescription("添加书籍").performClick()
        waitText("整理与备份")
        ui.onNodeWithText("详情地址加书").performScrollTo().performClick()
        waitText("从详情地址添加")
        ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("https://books.example/a\nhttps://books.example/a")
        tap("匹配书源")
        waitText("重复地址")
        shot("address-review")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        waitText("匹配书源")
        repeat(2) {
            tap("匹配书源")
            waitText("重复地址")
            tap("修改地址")
            waitText("匹配书源")
        }
        tap("全屏")
        tap("匹配书源")
        waitText("重复地址")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        waitText("匹配书源")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        waitVisible("shelf-header")
        ui.onNodeWithContentDescription("添加书籍").performClick()
        waitText("书单互通")
        ui.onNodeWithText("书单互通").performScrollTo().performClick()
        waitText("预览书单")
        ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("""[{"name":"远山","author":"夏岚"},{"name":"溪流"}]""")
        tap("预览书单")
        waitText("无作者",true)
        waitText("远山")
        shot("book-list")
    }

    @Test fun drawerExpandsThenIgnoresDownwardSwipes() {
        openShelf()
        ui.onNodeWithContentDescription("云端书库").performClick()
        waitText("与已绑定的服务器同步")
        tap("全屏")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        waitVisible("shelf-header")
        ui.onNodeWithContentDescription("添加书籍").performClick()
        waitText("添加书源")
        waitText("添加订阅")
        waitText("新建文件夹")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        tap("书源")
        waitText("书源管理")
        ui.onNodeWithText("书源管理").performTouchInput {
            swipe(center,center.copy(y=center.y-180f),350)
        }
        ui.waitUntil(4000) { ui.onAllNodesWithContentDescription("返回上一级").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("书源管理").performTouchInput {
            swipe(center,center.copy(y=center.y+500f),350)
        }
        ui.onNodeWithText("书源管理").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上一级").performClick()
        tap("找书")
        tap("全屏")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        tap("订阅")
        tap("全屏")
        ui.onNodeWithContentDescription("返回上一级").performClick()
        waitVisible("shelf-header")
    }

    @Test fun shelfDetailsManagementAndSectionSelection() {
        val sample=kotlinx.coroutines.runBlocking {site.litzs.pulse.ui.sample(c)}
        val groups=ShelfFolders.names(c)
        val p=ReaderStore.prefs(c)
        val edition=c.getSharedPreferences("library_edition",0)
        try {
            openShelf()
            val tag="shelf-volume-"+sample.id
            ui.waitUntil(10000){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag(tag).performTouchInput { longClick() }
            waitText("书籍详情")
            tap("换封面")
            waitText("设计书封")
            tap("夜车")
            tap("陶红")
            waitText("夜车 · 陶红")
            Assert.assertEquals(-1,ReaderStore.progress(c,sample).plate)
            shot("jacket")
            tap("应用书封")
            ui.waitUntil(10000) {ui.onAllNodesWithText("设计书封").fetchSemanticsNodes().isEmpty()}
            Assert.assertEquals(12,ReaderStore.progress(c,sample).plate)
            ui.onNodeWithContentDescription("关闭面板").performClick()
            ui.onNodeWithContentDescription("管理书架").performClick()
            ui.onNodeWithTag(tag).performClick()
            waitText("已选 1")
            ui.onNodeWithTag("shelf-details-"+sample.id).performClick()
            waitText("书籍详情")
            ui.onNodeWithContentDescription("关闭面板").performClick()
            waitText("已选 1")
            tap("分组")
            waitText("确定加入")
            ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("春季")
            tap("确定加入")
            waitText("已整理 1 本书")
            ui.waitUntil(10000){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}
            Assert.assertTrue("春季" in ReaderStore.progress(c,sample).groups)
            ui.onNodeWithContentDescription("切换列表").performClick()
            ui.onNodeWithTag(tag).performTouchInput {longClick()}
            waitText("书籍详情")
            ui.onNodeWithContentDescription("关闭面板").performClick()
            ui.onNodeWithContentDescription("返回书架首页").performClick()
            waitVisible("shelf-header")
            ui.onNodeWithContentDescription("切换封面墙").performClick()
            shot("shelf-group")
            ui.onNodeWithContentDescription("切换书组").performClick()
            waitText("各组独立保留浏览位置")
            ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("春")
            ui.onNode(hasText("春季") and hasAnyAncestor(isDialog())).performClick()
            ui.waitUntil(8000) {ui.onAllNodesWithText("各组独立保留浏览位置").fetchSemanticsNodes().isEmpty()}
            ui.onNodeWithContentDescription("返回书架首页").assertIsDisplayed()
            ui.waitUntil(8000){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag(tag).assertIsDisplayed()
        } finally {
            ShelfFolders.save(c,groups)
            edition.edit().remove("rows").remove("shelf_display_v2").apply()
            p.edit().remove(sample.id+"shelf").remove(sample.id+"groups").apply()
            kotlinx.coroutines.runBlocking {ReaderStore.remove(c,sample)}
        }
    }

    @Test fun selectAcrossShelfFiltersReviewAndAssignTwoGroups() {
        val names=ShelfFolders.names(c)
        val titles=listOf("山径拾遗","山径归途","椰林踏浪")
        val books=titles.map { title ->
            Volume(digest("shelf-selection-"+title),title,"海岛笔记","TXT",1L,listOf(Leaf("小序","one")))
        }
        val prefs=ReaderStore.prefs(c)
        try {
            books.forEach { v->
                ReaderStore.folder(c,v.id).mkdirs()
                ReaderStore.write(c,v)
                prefs.edit().putString(v.id+"shelf","原书架").putInt(v.id+"percent",43).apply()
            }
            ShelfFolders.save(c,names+listOf("原书架","假日","散文"))
            openShelf()
            ui.onNodeWithContentDescription("管理书架").performClick()
            ui.onNodeWithContentDescription("筛选选书").performClick()
            ui.onNodeWithTag("shelf-query").performTextReplacement("山径")
            waitText("当前 2 本")
            tap("全选")
            waitText("已选 2")
            ui.onNodeWithTag("shelf-query").performTextReplacement("椰林")
            waitText("当前 1 本")
            waitText("含筛选外 2 本")
            tap("反选")
            waitText("已选 3")
            tap("查看已选")
            ui.onNodeWithTag("shelf-volume-"+books.last().id).performClick()
            waitText("已选 2")
            tap("分组")
            waitText("确定加入")
            for(name in listOf("散文","假日"))ui.onNode(hasText(name) and hasAnyAncestor(isDialog())).performClick()
            waitText("已勾选 2 组")
            tap("确定加入")
            waitText("已整理 2 本书")
            for(v in books.take(2)) {
                Assert.assertEquals(listOf("原书架","散文","假日"),ShelfFolders.groups(prefs,v.id))
                Assert.assertEquals(43,ReaderStore.progress(c,v).progress)
            }
            Assert.assertEquals(listOf("原书架"),ShelfFolders.groups(prefs,books.last().id))
        } finally {
            kotlinx.coroutines.runBlocking {books.forEach {if(ReaderStore.meta(c,it.id).isFile)ReaderStore.remove(c,it)}}
            ShelfFolders.save(c,names)
        }
    }

    @Test fun sourceManagerRestoresFilterAndRowSixHundredWhenReturningFromEditor() {
        val original=Sources.list(c)
        val batch=(1..1000).map {n-> ReadingSource(fixtureBook("https://shelfn$n.invalid/","松间 "+n)
            .put("bookSourceGroup",if(n<=900)"旅行笔记" else "自然"))}
        try {
            Sources.change(c,batch)
            openShelf()
            tap("书源")
            waitText("全部分组")
            ui.onNodeWithText("名称、域名或分组").assertDoesNotExist()
            tap("全部分组")
            tap("旅行笔记")
            tap("确定分组")
            waitText("当前 900 ",true)
            ui.onNodeWithTag("litz-source-list").performScrollToIndex(600)
            waitText("松间 600")
            tap("松间 600")
            waitText("编辑书源")
            ui.onNodeWithContentDescription("关闭面板").performClick()
            waitText("松间 600")
            ui.onNodeWithText("松间 600").assertIsDisplayed()
            ui.onNodeWithText("旅行笔记").assertIsSelected()
            tap("批量")
            ui.onNodeWithText("选择区间").performScrollTo().performClick()
            waitText("加入选择")
            ui.onNodeWithTag("source-range-a").performTextReplacement("600")
            ui.onNodeWithTag("source-range-b").performTextReplacement("608")
            tap("加入选择")
            waitText("已选 9")
            ui.onNodeWithText("停用").performScrollTo().performClick()
            waitText("已更新 9 个书源")
            Assert.assertEquals((600..608).map {"松间 "+it}, Sources.list(c).filter {it.name.startsWith("松间 ") && !it.enabled}.map{it.name})
        } finally {
            Sources.change(c,original,batch.mapTo(hashSetOf()){it.id})
        }
    }

    @Test fun combineSubscriptionsAndCheckAnotherEditionWithoutMovingProgress() {
        val store=RuleStore(c)
        val before=Sources.list(c)
        val memory=SearchMemory(c)
        val pin=memory.pinned
        val recent=memory.recent
        ShelfFixture().use { local->
            val a=RuleSub(51321L,"晨读",local.origin+"/morning")
            val b=RuleSub(51322L,"夜读",local.origin+"/evening")
            val rows=(1..3).map {n->fixtureBook(local.origin+"/s"+n+"/","山间书屋 "+n).put("enabled",n!=3)}
            val sites=rows.map {ReadingSource(it)}
            val hit=ShelfHit("远山来信","阿青",local.origin+"/title")
            val directory=listOf(WebChapter("第一章 初夏",local.origin+"/one"),WebChapter("第二章 山风",local.origin+"/two"))
            val id=Serials.id(sites[0],hit)
            try {
                store.insert(a,b)
                kotlinx.coroutines.runBlocking {
                    for((sub,items) in listOf(a to rows.take(2),b to rows.drop(1))) {
                        val doc=RuleLinks.read(c,org.json.JSONArray(items).toString())
                        val plan=RuleImport.preview(c,sub,doc)
                        RuleImport.apply(c,plan,plan.visible.ids,KeepOptions())
                    }
                    Serials.add(c,sites[0],hit,directory,1,startReading=false)
                    ReaderStore.prefs(c).edit().putInt(id+"page",1).putInt(id+"offset",3).putInt(id+"percent",71).apply()
                }
                memory.pinned=SearchScope.single(sites[2])
                openShelf()
                tap("订阅")
                ui.waitUntil(10000){ui.onAllNodesWithContentDescription("搜索订阅 晨读").fetchSemanticsNodes().isNotEmpty()}
                ui.onNodeWithTag("rule-sub-"+a.id).performTouchInput {longClick()}
                waitText("已选 1 项")
                ui.onNodeWithTag("rule-sub-"+b.id).performClick()
                waitText("已选 2 项")
                tap("合并搜书")
                waitText("2 / 3 可搜",true)
                waitText("合并 2 份订阅  ·  已去重 1 条关联")
                tap("明细")
                waitText("订阅 · ",true)
                waitText("已停用  ·  ",true)
                tap("返回")
                Assert.assertTrue(local.requests.isEmpty())
                ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("远山")
                tap("搜索")
                waitText("2 个版本",true)
                waitText("书源 2 / 2  ·  1 本")
                ui.onNode(hasAnyAncestor(isDialog()) and hasSetTextAction()).assertDoesNotExist()
                Assert.assertEquals(2,local.requests.count {it=="/find"})
                // The title is also on the resume card and cover behind the search sheet.
                val result=hasAnyAncestor(hasTestTag("search-results"))
                val work=result and hasTestTag("result-work") and hasText(hit.title) and hasText("2 个版本",substring=true)
                val resume=result and hasTestTag("result-on-shelf") and hasText("在架")
                ui.onNode(resume).assertIsDisplayed().assertHasClickAction()
                ui.onNode(work).assertIsDisplayed().performTouchInput {click(center)}
                val edition=result and hasTestTag("result-edition-"+sites[1].id)
                ui.waitUntil(8000) {ui.onAllNodes(edition).fetchSemanticsNodes().size==1}
                // The dialog can still be resizing after the search field loses focus.
                // Wait for the actual source row to settle, then send one physical tap.
                val target=ui.onNode(edition).assertHasClickAction().performScrollTo()
                var bounds=target.fetchSemanticsNode().boundsInRoot
                var settledAt=SystemClock.elapsedRealtime()
                ui.waitUntil(6000) {
                    val now=target.fetchSemanticsNode().boundsInRoot
                    if(now!=bounds) {
                        bounds=now
                        settledAt=SystemClock.elapsedRealtime()
                    }
                    bounds.width>0 && bounds.height>0 && SystemClock.elapsedRealtime()-settledAt>=350
                }
                Assert.assertFalse(local.requests.contains("/title"))
                Assert.assertEquals(71,ReaderStore.load(c,id).percent)
                target.assertIsDisplayed().performTouchInput {click(center)}
                waitText("书籍与章节")
                waitText("目录 · 2 章")
                tap("核对换源")
                waitText("核对新目录")
                waitText("将从「第二章 山风」继续")
                tap("整本换源")
                tap("取消")
                Assert.assertEquals(1,local.requests.count {it=="/title"})
                Assert.assertFalse(local.requests.contains("/two"))
                Assert.assertEquals(SearchScope.single(sites[2]),memory.pinned)
                val saved=ReaderStore.load(c,id)
                Assert.assertEquals(3,saved.offset)
                Assert.assertEquals(71,saved.percent)
                Assert.assertEquals(sites[0].name,saved.sourceName)
            } finally {
                if(ReaderStore.meta(c,id).exists())kotlinx.coroutines.runBlocking {ReaderStore.remove(c,ReaderStore.load(c,id))}
                store.delete(a,b)
                Sources.change(c,before,sites.mapTo(hashSetOf()){it.id})
                memory.pinned=pin
                memory.recent=recent
            }
        }
    }

    @Test fun addPreviewSearchAndBatchEdit(){
        val store=RuleStore(c)
        val before=Sources.list(c)
        val groups=ShelfFolders.names(c)
        ShelfFixture().use { local ->
            val source=ReadingSource(fixtureBook(local.origin+"/second/","云上书房"))
            val id=Serials.id(source,ShelfHit("远山来信","阿青",local.origin+"/title"))
            try {
                openShelf()
                tap("订阅")
                tap("添加订阅")
                waitText("保存并预览")
                val fields=ui.onAllNodes(hasSetTextAction())
                fields[0].performTextReplacement("林间书单")
                fields[1].performTextReplacement(local.subscription)
                tap("保存并预览")
                waitText("林间书屋")
                waitText("待适配的书源")
                tap("仅兼容项")
                waitText("导入所选  2")
                waitText("已选 2 / 3  ·  66.7%")
                waitText("原始 4  ·  重复 1",true)
                shot("rule-preview")
                tap("旅行 3")
                tap("只看已选")
                waitText("当前显示 2")
                ui.onNodeWithTag("rule-preview-filter").performTextReplacement("云上")
                waitText("云上书房")
                ui.waitUntil(4000) { ui.onAllNodesWithText("林间书屋").fetchSemanticsNodes().isEmpty() }
                waitText("筛选外 1",true)
                tap("清空")
                waitText("当前显示 1")
                tap("全选")
                tap("导入选项")
                waitText("保留原分组")
                ui.onNodeWithTag("source-group-input").performTextReplacement("随身，随身")
                tap("确定")
                waitText("追加 随身，随身")
                tap("导入所选  1")
                waitText("已导入 1 条书源",true)
                Assert.assertTrue(Sources.list(c).any { it.name=="云上书房" })
                Assert.assertEquals("小说,旅行,随身",Sources.list(c).single { it.id==source.id }.group)
                Assert.assertFalse(Sources.list(c).any { it.name=="林间书屋" })
        tap("搜这批书源")
        waitText("林间书单  ·  1 / 1 可搜")
        ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("远山")
        tap("搜索")
        waitText("远山来信")
        shot("subscription-results")
        val searched=local.requests.count {it=="/find"}
        tap("只查书架")
        waitText("搜索书架")
        ui.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("只在本机查找的另一个词")
        waitText("书架中暂时没有匹配项")
        tap("已选书源")
        waitText("远山来信")
        Assert.assertEquals(searched,local.requests.count {it=="/find"})
        ui.onNode(hasTestTag("result-work") and hasText("远山来信") and
            hasAnyAncestor(hasTestTag("search-results"))).assertIsDisplayed().performClick()
        waitText("目录 · 2 章")
        val beforeTrial=kotlinx.coroutines.runBlocking { site.litzs.pulse.data.ReaderStore.books(c).map {it.id} }
        tap("试读")
        waitText("初夏的风",true)
        tap("下一章")
        waitText("树梢藏着",true)
        tap("返回目录")
        waitText("试读")
        Assert.assertEquals(beforeTrial,kotlinx.coroutines.runBlocking { site.litzs.pulse.data.ReaderStore.books(c).map {it.id} })
        tap("加入分组")
        waitText("选择或新建分组")
        for(group in listOf("沿途","来信")) {
            ui.onNodeWithTag("shelf-folder-name").performTextReplacement(group)
            tap("新建并勾选")
        }
        waitText("已勾选 2 组")
        tap("加入")
        waitText("已加入书架 · 沿途、来信")
        waitText("继续阅读")
        Assert.assertEquals(listOf("沿途","来信"),ReaderStore.load(c,id).groups)
        Assert.assertEquals(1,local.requests.count {it=="/one"})
        Assert.assertEquals(1,local.requests.count {it=="/two"})
        ui.onNodeWithContentDescription("关闭面板").performClick()
        waitText("远山来信")
        tap("修改搜索")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        waitText("林间书单")
        waitText("搜书")
        ui.onNodeWithContentDescription("搜索订阅 林间书单").performClick()
        waitText("林间书单  ·  1 / 1 可搜")
        Assert.assertEquals(searched,local.requests.count {it=="/find"})
        ui.onNodeWithContentDescription("关闭面板").performClick()
        waitText("林间书单")
                tap("添加订阅")
                waitText("仅保存")
                ui.onAllNodes(hasSetTextAction())[1].performTextReplacement(local.subscription)
                repeat(2) {
                    tap("仅保存")
                    waitText("订阅地址已存在",true)
                    ui.waitUntil(5000) {
                        ui.onAllNodes(hasText("仅保存") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                    }
                }
                tap("取消")
                waitText("林间书单")
                ui.onNodeWithContentDescription("搜索订阅").performClick()
                ui.waitUntil(5000) {
                    ui.onAllNodesWithTag("subscription-filter").fetchSemanticsNodes().size==1
                }
                ui.onNodeWithTag("subscription-filter").assertIsDisplayed().performTextReplacement("无结果")
                waitText("没有匹配的订阅")
                ui.onNodeWithContentDescription("清除搜索").performClick()
                ui.waitUntil(5000){ui.onAllNodesWithTag("subscription-filter").fetchSemanticsNodes().isEmpty()}
                waitText("林间书单")
                ui.onNodeWithContentDescription("关闭面板").performClick()
                tap("书源")
                waitText("书源管理")
                waitText("批量")
                ui.onNode(hasSetTextAction()).assertDoesNotExist()
                ui.onNodeWithContentDescription("搜索书源").assertIsDisplayed().performClick()
                ui.onNode(hasSetTextAction()).assertIsDisplayed().performTextReplacement("云上")
                waitText("当前 1 ",true)
                ui.onNodeWithText("云上书房").assertIsDisplayed()
                tap("批量")
                tap("全选当前")
                waitText("已选 1")
                ui.onNodeWithText("停用").performScrollTo().assertIsDisplayed().performClick()
                waitText("已更新 1 个书源")
                Assert.assertFalse(Sources.list(c).single { it.name=="云上书房" }.enabled)
                Assert.assertEquals("小说,旅行,随身",Sources.list(c).single { it.id==source.id }.group)
                Assert.assertEquals(listOf("沿途","来信"),ReaderStore.load(c,id).groups)
            } finally {
                if(ReaderStore.meta(c,id).exists())kotlinx.coroutines.runBlocking {ReaderStore.remove(c,ReaderStore.load(c,id))}
                ShelfFolders.save(c,groups)
                store.findByUrl(local.subscription)?.let { store.delete(it) }
                val added=Sources.list(c).filter { it.url.startsWith(local.origin+"/") }.map { it.id }.toSet()
                Sources.change(c,before,added)
            }
        }
    }
}
