// Adapted from Read You · Litz InterestEngine.kt by the Read You and Litz contributors.
// https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53
// GPL-3.0-only. Modified 2026-12-16 for Litz: rank local RssEntry rows in a single verified account.
package site.litzs.pulse.rss

import site.litzs.pulse.data.RssEntry

import java.text.Normalizer
import java.util.Locale
import kotlin.math.*

internal data class Related(val item: RssEntry, val score: Int, val reason: String = "", val explore: Boolean = false)

/**
 * On-device relevance for a small, recent library. A vote about a particular
 * passage uses that note only. A vote without a note represents the whole article.
 * No action is inferred from scrolling past an article or marking a feed as read.
 */
internal object InterestEngine {
    fun brief(account: String, rows: List<RssEntry>, votes: List<InterestEvent>, now: Long): List<Related> {
        if (votes.none { it.accountId == account && it.created <= now && now < it.expires }) return emptyList()
        val recent = rows.filter { it.published in (now / 1000 - 7 * 86400L)..(now / 1000) }.take(400)
        return picks(account, score(account, recent, votes, now), votes, now)
    }

    const val DAY = 86_400_000L
    val durations = listOf(1, 7, 14, 30, 90)
    private val token = Regex("""\p{IsHan}+|[a-z][a-z0-9.+#_-]{1,36}""")
    // 地 and 中 also occur in short topic names (湿地、地理、中医). Splitting on
    // them would discard both one-character halves before any scoring happens.
    private val filler = Regex("[的是了在与和对把就去我你他她它及或而吧啊呢吗也有这那着过到让给从要被于都为不还将并得很能做一]")
    private val ignored = setOf("the","and","for","from","with","this","these","about","into","how","read","http","https","www",
        "that","but","are","not","was","you","your","can","has","com","org","html","文章","阅读","今天","内容","喜欢",
        "更多","作者","全文","什么","一个","最近","可以","相关","方面","比较","部分","感兴趣","这里","原文","关注",
        "有些","慢慢","自己","周末","时间","一起","就是","东西","一下","大家","需要","觉得","时候")

    private fun features(title: String, rest: String = ""): Map<String, Int> {
        val weights = linkedMapOf<String, Int>()
        fun add(word: String, value: Int) {
            if (word.length < 2 || word in ignored) return
            weights[word] = ((weights[word] ?: 0) + value).coerceAtMost(18)
        }
        fun collect(text: String, factor: Int) {
            val s = Normalizer.normalize(text.take(3600), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            for (match in token.findAll(s)) {
                val word = match.value
                if (word[0] in 'a'..'z') {
                    add(word.trimEnd('.', '-', '_'), factor * 2)
                } else for (part in word.split(filler)) {
                    if (part.length < 2) continue
                    for (n in 2..minOf(4, part.length)) {
                        for (i in 0..part.length-n) add(part.substring(i, i+n), factor)
                    }
                }
            }
        }
        collect(title, 6)
        collect(rest, 1)
        return weights.entries.sortedByDescending { it.value }.take(90).associate { it.toPair() }
    }

    fun vote(account: String, item: RssEntry, body: String, note: String, positive: Boolean,
             days: Int, now: Long): InterestEvent {
        require(days in durations)
        val focus = note.trim().take(240)
        val terms = if (focus.isBlank()) features(item.title, item.summary + " " + body)
            else features(focus)
        val encoded = terms.entries.joinToString(" ") { it.key + ":" + it.value }
        return InterestEvent(account, item.id, item.title.take(160), focus, positive, encoded, now, now + days * DAY)
    }

    private fun decode(raw: String): Map<String, Int> = raw.split(" ").mapNotNull { pair ->
        pair.substringAfter(':', "").toIntOrNull()?.let { pair.substringBefore(':') to it }
    }.toMap()

    fun score(account: String, articles: List<RssEntry>, history: List<InterestEvent>, now: Long): List<Related> {
        val recent = history.filter { it.accountId == account && it.created <= now && now < it.expires }.take(150)
        if (recent.isEmpty() || articles.isEmpty()) return emptyList()
        // Suppress repeated author bios, newsletter footers and template text.
        // Keep title matches: a specialized feed will naturally repeat its main topic.
        val library = mutableMapOf<String, Map<String, Int>>()
        for (source in articles.groupBy { it.feed }.values) {
            val raw = source.associate { it.id to features(it.title, it.summary) }
            val frequent = if (source.size < 3) emptySet() else
                raw.values.flatMap { it.keys }.groupingBy { it }.eachCount()
                    .filterValues { it >= 3 && it * 3 >= source.size * 2 }.keys
            for (article in source) {
                val terms = raw.getValue(article.id)
                if (frequent.isEmpty()) library[article.id] = terms
                else {
                    val heading = features(article.title)
                    library[article.id] = terms.filterKeys { it !in frequent || it in heading }
                }
            }
        }
        val frequencies = library.values.flatMap { it.keys }.groupingBy { it }.eachCount()
        fun unit(terms: Map<String, Int>): Map<String, Double> {
            val vector = terms.mapValues { (key, count) ->
                sqrt(count.toDouble()) * (1.0 + ln((library.size + 1.0) / ((frequencies[key] ?: 0) + 1.0)))
            }
            val norm = sqrt(vector.values.sumOf { it * it }).coerceAtLeast(1.0)
            return vector.mapValues { it.value / norm }
        }
        val examples = recent.map { event ->
            val age = (now - event.created).toDouble() / (event.expires - event.created).coerceAtLeast(1)
            val weight = 0.5.pow(2 * age) * if (event.positive) 1.0 else -1.0
            Triple(event, unit(decode(event.features)), weight)
        }
        return articles.map { article ->
            val vec = unit(library.getValue(article.id))
            var total = 0.0
            var positive = 0.0
            var why = ""
            for ((event, terms, weight) in examples) {
                val similarity = if (event.articleId == article.id) 1.0
                    else terms.entries.sumOf { (k, v) -> (vec[k] ?: 0.0) * v }
                if (similarity < 0.022) continue
                val value = weight * similarity
                total += value
                if (value > positive) {
                    positive = value
                    why = event.focus.ifBlank { event.heading }
                }
            }
            Related(article, (100 * tanh(2.4 * total)).roundToInt(), why)
        }
    }

    fun picks(account: String, ranked: List<Related>, history: List<InterestEvent>, now: Long): List<Related> {
        val voted = history.filter { it.accountId == account && it.created <= now && it.expires > now }.mapTo(mutableSetOf()) { it.articleId }
        val pool = ranked.filter { it.item.id !in voted }
        val matches = pool.filter { it.score >= 5 }.sortedWith(
            compareByDescending<Related> { it.score }.thenByDescending { it.item.unread }
                .thenByDescending { it.item.published }
        )
        val selected = mutableListOf<Related>()
        for (row in matches) {
            if (selected.count { it.item.feed == row.item.feed } < 2) selected.add(row)
            if (selected.size == 4) break
        }
        val seenSources = selected.mapTo(mutableSetOf()) { it.item.feed }
        val outside = pool.firstOrNull { it.item.feed !in seenSources && it.score in 0..4 && it.item.unread }
        if (outside != null && selected.isNotEmpty()) selected += outside.copy(explore = true)
        return selected
    }
}
