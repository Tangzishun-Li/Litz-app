package site.litzs.pulse.interests

import java.text.Normalizer
import java.util.Locale

internal enum class BriefBucket(val label: String) {
    FRESH("新发现"), PREFERENCE("常看主题"), HOT("热门")
}

internal enum class BriefDisposition { NONE, SAVED, IGNORED }

internal data class BriefFeedback(
    val key: String,
    val bucket: BriefBucket,
    val delta: Int,
    val at: Long,
    val seq: Long,
    val terms: List<String> = emptyList(),
)

/** A reversible local action: restoring it also restores the prior feedback event. */
internal data class BriefUndo(
    val key: String,
    val from: BriefDisposition,
    val to: BriefDisposition,
    val addedSeq: Long,
    val replaced: BriefFeedback? = null,
)

private const val MAX_BRIEF_FEEDBACK = 48
private const val MAX_BRIEF_UNDO = 20

/** Stored inside each encrypted cabinet space; it never changes the existing Keepsake collection. */
internal data class BriefState(
    val saved: Set<String> = emptySet(),
    val ignored: Set<String> = emptySet(),
    val feedback: List<BriefFeedback> = emptyList(),
    val history: List<BriefUndo> = emptyList(),
    val seq: Long = 0L,
    val scores: Map<String, Int> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = saved.isEmpty() && ignored.isEmpty() && feedback.isEmpty() && history.isEmpty() && seq == 0L && scores.isEmpty()

    // A project score is independent of save/ignore, undo, and remote topic preferences.
    fun rate(repo: String, score: Int?): BriefState {
        val key = repoBriefKey(requireNotNull(TopicSources.repo(repo)))
        if (score == null) return copy(scores = scores - key)
        require(score in 1..10 && (scores.size < 6000 || key in scores))
        return copy(scores = scores + (key to score))
    }

    fun disposition(key: String): BriefDisposition = when {
        key in saved -> BriefDisposition.SAVED
        key in ignored -> BriefDisposition.IGNORED
        else -> BriefDisposition.NONE
    }

    fun save(item: BriefItem, bucket: BriefBucket, at: Long): BriefState =
        record(item, bucket, BriefDisposition.SAVED, at)

    fun ignore(item: BriefItem, bucket: BriefBucket, at: Long): BriefState =
        record(item, bucket, BriefDisposition.IGNORED, at)

    private fun record(item: BriefItem, bucket: BriefBucket, to: BriefDisposition, at: Long): BriefState {
        val key = normalizeBriefKey(item.key)
        if (key.isEmpty()) return this
        val from = disposition(key)
        if (from == to) return this
        val replaced = feedback.firstOrNull { it.key == key }
        val nextSeq = seq + 1L
        val event = BriefFeedback(
            key, bucket, if (to == BriefDisposition.SAVED) 1 else -1, at, nextSeq,
            briefTerms(item).take(16),
        )
        val nextSaved = when (to) {
            BriefDisposition.SAVED -> saved + key
            BriefDisposition.IGNORED -> saved - key
            BriefDisposition.NONE -> saved
        }
        val nextIgnored = when (to) {
            BriefDisposition.IGNORED -> ignored + key
            BriefDisposition.SAVED -> ignored - key
            BriefDisposition.NONE -> ignored
        }
        return copy(
            saved = nextSaved,
            ignored = nextIgnored,
            feedback = (feedback.filterNot { it.key == key } + event).takeLast(MAX_BRIEF_FEEDBACK),
            history = (history + BriefUndo(key, from, to, nextSeq, replaced)).takeLast(MAX_BRIEF_UNDO),
            seq = nextSeq,
        )
    }

    fun undoLast(): BriefState {
        val undo = history.lastOrNull() ?: return this
        val nextSaved = when {
            undo.to == BriefDisposition.SAVED -> saved - undo.key
            undo.from == BriefDisposition.SAVED -> saved + undo.key
            else -> saved
        }
        val nextIgnored = when {
            undo.to == BriefDisposition.IGNORED -> ignored - undo.key
            undo.from == BriefDisposition.IGNORED -> ignored + undo.key
            else -> ignored
        }
        var events = feedback.filterNot { it.seq == undo.addedSeq }
        undo.replaced?.let { previous ->
            events = (events + previous).sortedBy { it.seq }
        }
        return copy(
            saved = nextSaved,
            ignored = nextIgnored,
            feedback = events.takeLast(MAX_BRIEF_FEEDBACK),
            history = history.dropLast(1),
        )
    }
}

private fun normalizeBriefKey(key: String): String = key.trim().lowercase(Locale.ROOT)

private val briefTermPattern = Regex("""[\p{IsHan}]+|[a-z0-9][a-z0-9.+#_-]{1,31}""")
private val briefTermSplit = Regex("""[._\-+#]+""")
private val briefStops = setOf(
    "the", "and", "for", "from", "with", "this", "that", "into", "about", "your", "http", "https",
    "www", "com", "org", "github", "repo", "repository", "project", "open", "source", "readme", "html",
    "in", "of", "to", "is", "on", "it", "as", "at", "by", "or", "an", "be", "we", "are", "not",
    "can", "has", "how", "why", "what", "when", "who", "you", "all", "any", "new", "use", "used",
    "using", "via", "per", "also", "more", "most", "less", "very", "will", "was", "were", "have",
    "had", "but", "our", "out", "off", "up", "down", "over", "under", "one", "two", "three",
    "项目", "开源", "工具", "使用", "一个", "可以", "支持", "这个", "我们", "本机", "简报", "每日",
    "推荐", "说明", "合成", "描述", "详细", "来自", "阅读", "应用", "平台", "软件", "系统", "文章",
    "自己", "没有", "以及", "通过", "内容", "功能", "进行", "实现", "提供",
)

/** Transparent local token extraction shared by preference seeds and explainable matches. */
internal fun briefTerms(text: String): List<String> {
    val normal = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    val weights = linkedMapOf<String, Int>()
    fun add(raw: String, value: Int = 1) {
        val term = raw.trim('.', '-', '_', '+', '#')
        if (term.length < 2 || term in briefStops) return
        weights[term] = (weights[term] ?: 0) + value
    }
    for (match in briefTermPattern.findAll(normal)) {
        val word = match.value
        if (word[0] in 'a'..'z' || word[0] in '0'..'9') {
            add(word)
            for (part in word.split(briefTermSplit)) add(part)
        } else if (word.length >= 2) {
            for (index in 0 until word.length - 1) add(word.substring(index, index + 2))
            if (word.length <= 8) add(word, 2)
        }
    }
    return weights.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(32).map { it.key }
}

internal fun briefTerms(item: BriefItem): List<String> = briefTerms(
    listOf(item.repo, item.title, item.tagline, item.summary).joinToString(" "),
)

internal data class BriefQuotas(val fresh: Int, val preference: Int, val hot: Int) {
    val total: Int get() = fresh + preference + hot
    operator fun get(bucket: BriefBucket): Int = when (bucket) {
        BriefBucket.FRESH -> fresh
        BriefBucket.PREFERENCE -> preference
        BriefBucket.HOT -> hot
    }
}

/**
 * Default weights are 30% fresh, 40% long-term preference, 30% hot. Explicit saves and
 * ignores move the weights in small bounded steps; exploration keeps a minimum fresh share.
 */
internal fun briefQuotas(feedback: List<BriefFeedback>, limit: Int = 10): BriefQuotas {
    require(limit in 0..100)
    if (limit == 0) return BriefQuotas(0, 0, 0)
    val nets = BriefBucket.entries.map { bucket ->
        feedback.filter { it.bucket == bucket }.sumOf { it.delta }.coerceIn(-4, 4)
    }
    val base = intArrayOf(6, 8, 6)
    val minimum = intArrayOf(3, 5, 4)
    val maximum = intArrayOf(10, 11, 9)
    val weights = IntArray(3) { index -> (base[index] + 2 * nets[index]).coerceIn(minimum[index], maximum[index]) }
    val total = weights.sum()
    val seats = IntArray(3) { index -> limit * weights[index] / total }
    var left = limit - seats.sum()
    val order = (0..2).sortedWith(
        compareByDescending<Int> { (limit * weights[it]) % total }.thenBy { it },
    )
    var cursor = 0
    while (left > 0) {
        seats[order[cursor % 3]]++
        cursor++
        left--
    }
    return BriefQuotas(seats[0], seats[1], seats[2])
}

internal data class BriefPick(
    val item: BriefItem,
    val bucket: BriefBucket,
    val reason: String,
    val matched: List<String> = emptyList(),
    val score: Int = 0,
    val fill: Boolean = false,
)

internal data class BriefPlan(
    val picks: List<BriefPick>,
    val quotas: BriefQuotas,
    val coldStart: Boolean,
    val candidateCount: Int,
) {
    fun count(bucket: BriefBucket): Int = picks.count { it.bucket == bucket }
}

/** Sync bucket for an item that is not in the current ten-slot plan (for save/ignore feedback). */
internal fun briefBucket(item: BriefItem, existing: List<Keepsake> = emptyList(), state: BriefState = BriefState()): BriefBucket {
    if (item.sectionKind == BriefSectionKind.RISING) return BriefBucket.HOT
    if (item.sectionKind == BriefSectionKind.OTHER && item.kind == BriefItemKind.ARTICLE) return BriefBucket.FRESH
    val interest = briefInterest(existing, state)
    val score = briefTerms(item).sumOf { interest.weights[it] ?: 0 }
    return if (score > 0) BriefBucket.PREFERENCE else BriefBucket.FRESH
}

private data class ScoredBrief(
    val item: BriefItem,
    val score: Int,
    val matched: List<String>,
    val bucket: BriefBucket,
)

private data class BriefInterest(val weights: Map<String, Int>, val coldStart: Boolean)

private fun briefInterest(existing: List<Keepsake>, state: BriefState): BriefInterest {
    val weights = linkedMapOf<String, Int>()
    fun add(term: String, delta: Int) {
        weights[term] = (weights[term] ?: 0) + delta
    }
    val github = existing.filter { it.origin == Origin.GITHUB && !it.unavailable }.take(4_000)
    for (row in github) {
        // Only public repository metadata; private notes and local titles stay out of recommendations.
        val text = listOf(
            row.title, row.by, row.language, row.caption, row.theme,
            row.topics.joinToString(" "), row.words.joinToString(" "),
        ).joinToString(" ")
        for (term in briefTerms(text).take(24)) add(term, 1)
    }
    for (event in state.feedback.takeLast(40)) {
        for (term in event.terms.take(16)) add(term, if (event.delta > 0) 3 else -3)
    }
    return BriefInterest(
        weights.filterValues { it != 0 },
        coldStart = github.isEmpty() && state.feedback.isEmpty(),
    )
}

private fun briefSectionPriority(kind: BriefSectionKind): Int = when (kind) {
    BriefSectionKind.RISING -> 0
    BriefSectionKind.EARLY -> 1
    BriefSectionKind.CHINA -> 2
    BriefSectionKind.OTHER -> 3
}

private fun briefFreshPriority(kind: BriefSectionKind): Int = when (kind) {
    BriefSectionKind.EARLY -> 0
    BriefSectionKind.CHINA -> 1
    BriefSectionKind.OTHER -> 2
    BriefSectionKind.RISING -> 3
}

private fun latestDay(a: java.time.LocalDate?, b: java.time.LocalDate?): java.time.LocalDate? = when {
    a == null -> b
    b == null -> a
    b.isAfter(a) -> b
    else -> a
}

internal fun originalBrief(candidates: List<BriefItem>): List<BriefItem> {
    val result = linkedMapOf<String, BriefItem>()
    for (row in candidates) {
        val key = normalizeBriefKey(row.key)
        result[key] = result[key]?.withMissingFields(row) ?: row
    }
    return result.values.toList()
}

private fun mergeBriefCandidates(old: BriefItem, incoming: BriefItem): BriefItem {
    val oldDay = old.day?.toEpochDay() ?: Long.MIN_VALUE
    val newDay = incoming.day?.toEpochDay() ?: Long.MIN_VALUE
    val incomingBetter = when {
        newDay != oldDay -> newDay > oldDay
        old.sectionKind != incoming.sectionKind ->
            briefSectionPriority(incoming.sectionKind) < briefSectionPriority(old.sectionKind)
        else -> incoming.order < old.order
    }
    val winner = if (incomingBetter) incoming else old
    val loser = if (incomingBetter) old else incoming
    return winner.withMissingFields(loser)
}

private fun BriefItem.withMissingFields(loser: BriefItem): BriefItem {
    val winner = this
    return winner.copy(
        tagline = winner.tagline.ifBlank { loser.tagline },
        summary = winner.summary.ifBlank { loser.summary },
        image = winner.image.ifBlank { loser.image },
        caption = winner.caption.ifBlank { loser.caption },
        url = winner.url.ifBlank { loser.url },
        day = latestDay(winner.day, loser.day),
    )
}

private fun briefDay(item: BriefItem): Long = item.day?.toEpochDay() ?: Long.MIN_VALUE

/**
 * Pure local planner. It deduplicates by stable key, excludes already saved/ignored or
 * collected repositories, meets the quota when candidates exist, and explains every pick.
 */
internal fun planBrief(
    candidates: List<BriefItem>,
    existing: List<Keepsake> = emptyList(),
    state: BriefState = BriefState(),
    limit: Int = 10,
): BriefPlan {
    require(limit in 0..100)
    val quotas = briefQuotas(state.feedback, limit)
    val interest = briefInterest(existing, state)
    if (limit == 0) return BriefPlan(emptyList(), quotas, interest.coldStart, 0)
    val unavailable = buildSet {
        for (key in state.saved) add(normalizeBriefKey(key))
        for (key in state.ignored) add(normalizeBriefKey(key))
        for (row in existing) {
            if (row.origin == Origin.GITHUB && !row.unavailable) add(normalizeBriefKey(row.key))
        }
    }
    val merged = LinkedHashMap<String, BriefItem>()
    for (raw in candidates) {
        val key = normalizeBriefKey(raw.key)
        if (key.isEmpty() || key in unavailable) continue
        val item = if (raw.key == key) raw else raw.copy(key = key)
        val prior = merged[key]
        merged[key] = if (prior == null) item else mergeBriefCandidates(prior, item)
    }
    val scored = merged.values.map { item ->
        val terms = briefTerms(item)
        val score = terms.sumOf { interest.weights[it] ?: 0 }
        val matched = if (score <= 0) emptyList() else terms
            .filter { (interest.weights[it] ?: 0) > 0 }
            .distinct()
            .sortedWith(compareByDescending<String> { interest.weights[it] ?: 0 }.thenBy { it })
            .take(3)
        val bucket = when {
            item.sectionKind == BriefSectionKind.RISING -> BriefBucket.HOT
            score > 0 -> BriefBucket.PREFERENCE
            else -> BriefBucket.FRESH
        }
        ScoredBrief(item, score, matched, bucket)
    }
    val picks = mutableListOf<BriefPick>()
    val used = mutableSetOf<String>()
    fun add(scoredItem: ScoredBrief, bucket: BriefBucket, reason: String, fill: Boolean) {
        if (picks.size >= limit || !used.add(scoredItem.item.key)) return
        picks += BriefPick(
            item = scoredItem.item,
            bucket = bucket,
            reason = reason,
            matched = if (bucket == BriefBucket.PREFERENCE) scoredItem.matched else emptyList(),
            score = scoredItem.score,
            fill = fill,
        )
    }
    fun take(bucket: BriefBucket, pool: List<ScoredBrief>, reason: (ScoredBrief) -> String) {
        var chosen = 0
        for (candidate in pool) {
            if (chosen >= quotas[bucket] || picks.size >= limit) break
            if (candidate.item.key in used) continue
            add(candidate, bucket, reason(candidate), false)
            chosen++
        }
    }
    val byNewest = compareByDescending<ScoredBrief> { briefDay(it.item) }
        .thenBy { briefFreshPriority(it.item.sectionKind) }
        .thenBy { it.item.order }
    val hotPool = scored.filter { it.bucket == BriefBucket.HOT }.sortedWith(
        compareByDescending<ScoredBrief> { briefDay(it.item) }.thenBy { it.item.order },
    )
    val preferencePool = scored.filter { it.bucket == BriefBucket.PREFERENCE }.sortedWith(
        compareByDescending<ScoredBrief> { it.score }.thenByDescending { briefDay(it.item) }.thenBy { it.item.order },
    )
    val freshPool = scored.filter { it.bucket == BriefBucket.FRESH }.sortedWith(byNewest)
    take(BriefBucket.HOT, hotPool) { "来自本期「${it.item.section}」热门栏目" }
    take(BriefBucket.PREFERENCE, preferencePool) {
        "和你收藏的主题相近：" + it.matched.take(3).joinToString("、")
    }
    take(BriefBucket.FRESH, freshPool) {
        "本期新内容 · 来自「${it.item.section}」栏目"
    }
    val remaining = scored.filter { it.item.key !in used }.sortedWith(
        compareByDescending<ScoredBrief> { briefDay(it.item) }
            .thenBy { it.item.order }.thenBy { it.item.key },
    )
    var cursor = 0
    for (bucket in BriefBucket.entries) {
        var need = quotas[bucket] - picks.count { it.bucket == bucket }
        while (need > 0 && picks.size < limit && cursor < remaining.size) {
            val candidate = remaining[cursor++]
            if (candidate.item.key in used) continue
            val reason = when (bucket) {
                BriefBucket.FRESH -> "本期新内容较少，按发布时间补充"
                BriefBucket.PREFERENCE -> if (interest.coldStart) {
                    "暂无足够的收藏偏好，按发布时间补充"
                } else {
                    "匹配收藏偏好的内容较少，按发布时间补充"
                }
                BriefBucket.HOT -> "热门栏目的内容较少，按发布时间补充"
            }
            add(candidate, bucket, reason, true)
            need--
        }
    }
    return BriefPlan(picks, quotas, interest.coldStart, scored.size)
}
