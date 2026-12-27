package site.litzs.pulse.ui

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal class HomeEdition(val item: HomeUpdate, val label: String) {
    val unread get() = item.unread
}

private val issueDate = Regex("""(?<!\d)(\d{4})\s*(?:年|-)\s*(\d{1,2})\s*(?:月|-)\s*(\d{1,2})(?!\d)""")

private fun issueDay(title: String): LocalDate? {
    val (year, month, day) = issueDate.find(title)?.destructured ?: return null
    return try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
    } catch (_: DateTimeException) {
        null
    }
}

private class Issue(val item: HomeUpdate, zone: ZoneId) {
    // A delayed or corrected post can reach the reader on another day. Prefer the printed issue.
    private val published = item.published.takeIf { it > 0 }?.let { Instant.ofEpochSecond(it).atZone(zone) }
    val day = issueDay(item.title) ?: published?.toLocalDate()
    val period = when {
        item.kind != HomeUpdateKind.Radar -> ""
        "午间" in item.title || "午刊" in item.title || "午报" in item.title -> "午间"
        "晚间" in item.title || "晚刊" in item.title || "晚报" in item.title -> "晚间"
        // Legacy posts occasionally carry only a calendar date at midnight.
        published == null || published.hour < 11 -> ""
        published.hour >= 18 -> "晚间"
        else -> "午间"
    }

    fun label(today: LocalDate): String = when (day) {
        null -> if (period.isEmpty()) "最新一期" else period + "版"
        today -> "今天" + period
        today.minusDays(1) -> "昨天" + period
        else -> (if (day.year == today.year) "" else day.year.toString() + "/") +
            day.monthValue + "/" + day.dayOfMonth + period
    }
}

/** Keep the latest issue openable, then today's other edition or the nearest older unread issue. */
internal fun homeEditions(
    items: List<HomeUpdate>, kind: HomeUpdateKind, today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<HomeEdition> {
    if (kind != HomeUpdateKind.Radar && kind != HomeUpdateKind.Digest) return emptyList()
    return items.asSequence().filter { it.kind == kind }.map { Issue(it, zone) }
        .sortedWith(compareByDescending<Issue> { it.day }
            .thenByDescending { it.period == "晚间" }.thenByDescending { it.item.published })
        .distinctBy { it.item.target }
        .distinctBy { it.day to it.period }
        .filterIndexed { index, issue ->
            index == 0 || issue.day == today || issue.day != null && issue.day < today && issue.item.unread
        }
        .take(2).map { HomeEdition(it.item, it.label(today)) }.toList()
}
