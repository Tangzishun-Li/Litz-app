package site.litzs.pulse

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.time.LocalDate
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.interests.BriefDesk
import site.litzs.pulse.interests.BriefParser
import site.litzs.pulse.rss.BRIEF_FEED_TITLE
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.ReadingStyle

// Synthetic issue only. No account binding, image loads or feedback requests.
@Composable
internal fun DiscoveryPreview542(feedback: Boolean) {
    val host = LocalContext.current
    val isolated = remember(host) {
        object : ContextWrapper(host) {
            private val sandbox = File(host.cacheDir, "preview-discovery-542")
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = sandbox
            override fun getCacheDir(): File = sandbox
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                host.getSharedPreferences("preview-discovery-542-" + name, Context.MODE_PRIVATE)
        }
    }
    val issue = remember { discoveryIssue542() }
    CompositionLocalProvider(
        LocalContext provides isolated,
        LocalParts provides setOf(Part.INTERESTS, Part.READ_YOU, Part.BLOG),
    ) {
        BriefDesk(
            document = issue,
            close = {},
            style = ReadingStyle(showImage = false, autoImages = false),
            initialItem = if (feedback) 0 else null,
        )
    }
}

private fun discoveryIssue542(): BriefDocument {
    val day = LocalDate.of(2026, 12, 29)
    val entry = "preview-discovery-542"
    val rows = listOf(
        Triple("paperkite/LeafPress", "把一周的收藏排成一本离线杂志", "选几篇长文，按主题分好章节，导出带目录的电子书。通勤路上即使没有信号，也能从上次读到的地方继续。"),
        Triple("northpath/TrailSketch", "一张能装进口袋的徒步地图", "在地图上画出路线，沿途的水源、营地和海拔变化会排在同一条时间线上。"),
        Triple("soundfield/AlbumShelf", "给本地唱片库补齐封面", "按专辑聚合同一首歌的不同版本，先看对比，再选择要保留的封面。"),
        Triple("inkharbor/QuietNotes", "把批注带回原文", "双向链接可以从读书笔记直接回到对应章节。"),
        Triple("tinygrain/ColorDock", "从照片中提取一套配色", "预览浅色与深色背景下的文字对比。"),
        Triple("sproutlab/StoryMap", "为长篇小说绘制人物关系", "按章节查看人物首次登场的位置。"),
        Triple("meadowkit/FieldTape", "野外录音的声音日记", "按地点整理录音，给鸟鸣和风声添加标记。"),
        Triple("lofttools/TableLens", "在终端查看宽表格", "固定表头，快速筛选指定列。"),
        Triple("coastline/LocalAtlas", "在局域网里分享相册", "照片按年份收纳，支持查找重复画面。"),
        Triple("cloudloom/TaskGlass", "对照两次构建的耗时", "按阶段展示时间变化，定位变慢的步骤。"),
        Triple("softlight/SlideRail", "把手绘草稿整理成演示文稿", "从一组图片提取页面顺序并校正角度。"),
        Triple("plainriver/AudioMarks", "给播客留下时间书签", "保存片段的位置和当时写下的想法。"),
        Triple("bambooink/RubyText", "为中文文章标注多音字", "根据上下文给出候选读音，允许逐字修订。"),
        Triple("mistport/Lantern", "个人书架的全文检索", "同时查找书名、作者和正文中的片段。"),
        Triple("fieldwork/ReceiptPad", "整理出差票据", "从多张图片提取日期与金额，按行程归档。"),
        Triple("greenroom/PlantClock", "记录窗台植物的四季变化", "把定期拍下的照片按时间拼成生长日历。"),
        Triple("nightjar/StarFold", "生成当晚的观星折页", "按方位列出日落之后容易找到的星座。"),
    )
    val html = buildString {
        rows.forEachIndexed { index, (repo, title, summary) ->
            when (index) {
                0 -> append("<h2>仓库正在升温</h2>")
                5 -> append("<h2>值得早发现</h2>")
                12 -> append("<h2>中文实用项目</h2>")
                15 -> append("<h2>探索</h2>")
            }
            val number = (index + 1).toString().padStart(2, '0')
            append("<p><strong>$number $repo · $title</strong><br>$summary</p>")
        }
    }
    return BriefDocument("a".repeat(64), 91L, BRIEF_FEED_TITLE, entry, "午间版", day,
        BriefParser.parse(html, day, entry))
}
