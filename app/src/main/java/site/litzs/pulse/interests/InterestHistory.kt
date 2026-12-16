package site.litzs.pulse.interests

import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** Offline, deterministic topics. Unknown items remain searchable without forcing a label. */
internal object Themes {
    private val lexicon = linkedMapOf(
        "钢琴" to "钢琴|键盘独奏|piano",
        "摄影" to "摄影|镜头|调色|相机|胶片|lightroom|photograph|camera",
        "手作" to "手工|手作|编织|针织|木工|折纸|手帐|模型制作|craft",
        "音乐" to "音乐|歌曲|乐队|乐器|翻唱|吉他|编曲|音频|演唱会|music|audio|guitar|lyrics",
        "阅读" to "小说|书单|读书|书籍|漫画|书架|阅读|电子书|epub|ebook|bookreader",
        "家庭影音" to "家庭影院|影音库|家庭影音|jellyfin|plex|emby|navidrome",
        "自托管" to "自托管|部署|容器|服务器|飞牛|docker|server|homelab|self-host|nas",
        "人工智能" to "人工智能|机器学习|深度学习|大模型|智能体|llm|chatgpt|gpt|transformer|machine-learning|diffusion",
        "设计" to "设计|排版|字体|动效|插画|建筑|配色|绘画|素描|figma|design|typography|illustration",
        "开发工具" to "编程|代码|开发|程序员|数据库|编辑器|terminal|android|kotlin|rust|python|developer|framework",
        "游戏" to "游戏|攻略|我的世界|原神|塞尔达|电竞|通关|steam|minecraft|gaming",
        "美食" to "美食|食谱|烘焙|厨房|菜谱|甜品|探店|咖啡|做饭|cooking|recipe",
        "旅行" to "旅行|旅游|游记|徒步|露营|景点|旅拍|travel|hiking",
        "运动" to "运动|健身|跑步|减脂|骑行|游泳|瑜伽|篮球|足球|羽毛球|fitness",
        "自然" to "动物|自然|园艺|宠物|猫咪|狗狗|花卉|植物|天文|nature",
        "科学" to "物理|数学|科学|化学|生物学|实验室|科普|science",
        "语言学习" to "英语|日语|韩语|法语|雅思|托福|单词|语法|english|ielts",
        "学习" to "课程|笔记|学习|复习|课堂|论文|公开课|考试|考研|research|study",
        "影视" to "电影|影视|剧集|电视剧|纪录片|动画|动漫|剪辑|番剧|video|cinema|anime",
        "数码" to "硬件|手机|笔记本电脑|装机|显卡|数码|测评|耳机|路由器",
        "生活" to "家居|生活|穿搭|装修|租房|收纳|护肤|家装|日常",
    ).mapValues { it.value.split('|') }

    private val singleWords = setOf("craft", "nas", "rust", "gpt", "plex", "steam", "llm")
    private val separator = Regex("[^a-z]+")
    private fun match(text: String): String? {
        if (text.isBlank()) return null
        val lowered = text.lowercase(Locale.ROOT)
        val words = separator.split(lowered).toSet()
        return lexicon.entries.firstOrNull { (_, values) ->
            values.any { if (it in singleWords) it in words else it in lowered }
        }?.key
    }

    fun classify(item: Keepsake): String {
        val heading = if (item.placeholder && item.localTitle.isBlank()) "" else item.displayTitle
        return match(heading + " " + item.words.joinToString(" "))
            ?: match(item.caption + " " + item.folders.joinToString(" "))
            ?: item.words.firstOrNull { it.isNotBlank() }?.take(36)
            ?: item.folders.firstOrNull { it.isNotBlank() && it !in listOf("默认收藏夹", "GitHub Stars") }?.take(36)
            ?: item.language.takeIf { it.isNotBlank() } ?: "待归类"
    }
}

internal data class Portrait(
    val topic: String,
    val label: String,
    val confidence: Int,
    val score: Double,
    val days: Int,
    val years: Int,
    val recent: Int,
    val quarter: Int,
    val lastYear: Int,
    val newest: LocalDate,
    val items: List<Keepsake>,
)

internal data class History(
    val dated: Int,
    val missing: Int,
    val portraits: List<Portrait>,
    val monthly: List<Int>,
    val years: Map<Int, List<Int>>,
    val memories: List<Keepsake>,
    val anniversary: Boolean,
)

/** One day of bulk saves is weaker evidence than revisiting a topic across several years. */
internal fun Cabinet.history(today: LocalDate): History {
    val visible = entries.filter { it.theme !in hidden }
    val dated = visible.filter { it.saved?.let { day -> day <= today } == true }
    val totals = dated.groupingBy { it.origin to YearMonth.from(it.saved) }.eachCount()
    val months = dated.groupingBy { YearMonth.from(it.saved) }.eachCount()
    val chart = (11L downTo 0L).map { months[YearMonth.from(today).minusMonths(it)] ?: 0 }
    val yearsByMonth = months.keys.map { it.year }.distinct().sortedDescending().associateWith { year ->
        (1..12).map { month -> months[YearMonth.of(year, month)] ?: 0 }
    }
    val prior = dated.filter { it.saved!!.year < today.year }
    val sameDay = prior.filter { it.saved!!.dayOfMonth == today.dayOfMonth && it.saved.month == today.month }
    val memories = sameDay.ifEmpty { prior }.sortedByDescending { it.saved }.distinctBy { it.theme to it.saved!!.year }
    val profiles = if (!analyze) emptyList() else dated.filter { it.theme != "待归类" }
        .groupBy { it.theme }.map { (theme, members) ->
            val bucket = members.groupingBy { it.saved!! }.eachCount().toSortedMap()
            val dates = bucket.keys
            val years = dates.distinctBy { it.year }.size
            val ages = dates.map { ChronoUnit.DAYS.between(it, today) }
            val recentDays = ages.count { it < 30 }
            val oldDays = ages.count { it in 30..89 }
            val last = dates.last()
            val weighted = bucket.entries.sumOf { (date, count) ->
                val age = ChronoUnit.DAYS.between(date, today)
                (1.0 + ln(count.coerceAtMost(4).toDouble()) * .25) * exp(-age / 120.0)
            }
            val shares = members.groupingBy { it.origin to YearMonth.from(it.saved) }.eachCount()
                .map { (group, n) -> n.toDouble() / totals.getValue(group) }
            val continuity = (years - 1).coerceAtMost(5) * .75 + ln(1.0 + shares.size) * .45
            // A strong historical pattern is still real, but its bonus is not perpetual.
            val sinceLast = ages.last()
            val freshness = exp(-sinceLast / 365.0)
            val strength = weighted + (continuity + shares.average() * .5) * freshness
            val coverage = dated.size.toDouble() / visible.size.coerceAtLeast(1)
            val evidence = .15 + .38 * (1 - exp(-dates.size / 5.0)) +
                .24 * (1 - exp(-shares.size / 3.0)) + .15 * coverage + .08 * (years - 1).coerceIn(0, 1)
            val confidence = (100 * evidence * if (limited) .65 else 1.0).roundToInt().coerceIn(1, 99)
            val label = when {
                !limited && recentDays >= 3 && ages.none { it in 30..179 } && ages.any { it >= 180 } -> "最近又在关注"
                !limited && recentDays >= 3 && recentDays * 2 > oldDays -> "近期升温"
                sinceLast >= 365 && years >= 2 && dates.size >= 3 -> "往年常收"
                sinceLast >= 365 -> "那年收藏"
                years >= 2 && dates.size >= 3 -> "持续多年"
                sinceLast >= 90 -> "往日关注"
                recentDays >= 2 -> "近期常收"
                else -> "初见"
            }
            fun countSince(days: Long) = bucket.filterKeys { it > today.minusDays(days) }.values.sum()
            Portrait(theme, label, confidence, strength, dates.size, years, countSince(30),
                countSince(90), countSince(365), last, members.sortedByDescending { it.saved })
        }.sortedWith(compareByDescending<Portrait> { it.lastYear > 0 }.thenByDescending { it.score })
    return History(dated.size, visible.size - dated.size, profiles, chart, yearsByMonth, memories.take(12), sameDay.isNotEmpty())
}
