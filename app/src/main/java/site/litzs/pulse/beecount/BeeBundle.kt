package site.litzs.pulse.beecount

import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

// The encrypted envelope uses the same versioned book records as the Android
// vault. Desktop-only attributes are opt-in extensions. No service settings.
internal const val BEE_BUNDLE = "LitzBeeLibrary1"
internal const val BEE_BUNDLE_MAX = 34 * 1024 * 1024
private const val BAD_BUNDLE = "无法识别通用备份，请核对密码和文件。旧版 .bee 请在原设备类型的单账本入口恢复。"
private const val LARGE_BUNDLE = "备份超过 34 MiB 或账本数量超过 64，请分批导出。"
private const val INCOMPATIBLE = "有字段、金额、币种或附件超出本机支持范围，请在来源设备调整后重试。"

private fun compatible(ok: Boolean, message: String = BAD_BUNDLE) {
    if (!ok) throw BeeMigrationIssue(message)
}

private fun JSONObject.forEachObject(key: String, max: Int, consumer: (JSONObject) -> Unit) {
    val objects = getJSONArray(key)
    compatible(objects.length() <= max, INCOMPATIBLE)
    for (n in 0 until objects.length()) consumer(objects.getJSONObject(n))
}

internal fun beeBundleExport(library: BeeLibrary, selected: Set<String>, password: String): ByteArray {
    val books = library.books.filter { it.id in selected }
    compatible(books.isNotEmpty() && books.size == selected.size && !library.hidden, "账本已改变，请重新选择。")
    val zone = ZoneId.systemDefault()
    fun stamp(record: JSONObject) {
        val date = LocalDateTime.parse(record.getString("date"))
        val offsets = zone.rules.getValidOffsets(date)
        if (offsets.size == 1) record.put("instant", date.toInstant(offsets.single()).toString())
    }
    val data = JSONArray()
    for (book in books) {
        val json = book.toJson()
        json.forEachObject("entries", BEE_ROWS_LIMIT) { stamp(it) }
        json.forEachObject("schedules", 500) { stamp(it.getJSONObject("template")) }
        data.put(json)
    }
    val raw = JSONObject().put("schema", 1).put("id", beeId()).put("origin", "android")
        .put("zone", zone.id).put("createdAt", Instant.now().toString()).put("books", data)
        .toString().toByteArray(Charsets.UTF_8)
    return try {
        compatible(raw.size <= BEE_BUNDLE_MAX - BEE_BUNDLE.length - 44, LARGE_BUNDLE)
        beeSeal(BEE_BUNDLE, raw, password, false)
    } finally { raw.fill(0) }
}

internal class BeeBundleItem(val name: String, val id: String, val book: BeeBookData?, val warning: String, val privateBook: Boolean = false)
internal class BeeBundlePreview(
    val platform: String, val zone: String, val created: String, val items: List<BeeBundleItem>,
) {
    fun apply(library: BeeLibrary, selected: Set<String>): BeeLibrary {
        val names = library.books.map { it.name }.toMutableSet()
        val known = library.books.map { it.id }.toMutableSet()
        val restored = items.filter { it.id in selected }.map { item ->
            val book = item.book ?: throw BeeMigrationIssue(INCOMPATIBLE)
            compatible(known.add(item.id), "已恢复过这个备份中的账本，请取消勾选。")
            var name = book.name
            var index = 0
            while (!names.add(name)) {
                index++
                name = book.name.take(48).trimEnd() + " · 恢复 $index"
            }
            book.copy(name = name, id = item.id, schedules = book.schedules.map { it.copy(active = false) })
        }
        compatible(restored.isNotEmpty() && restored.size == selected.size, "请选择可以恢复的账本。")
        val books = library.books + restored
        compatible(books.size <= 64 && books.sumOf { it.entries.size } <= BEE_ROWS_LIMIT,
            "恢复后将超过 64 个账本或 4 万笔流水，请减少勾选。")
        val target = library.copy(books = books, activeId = restored.first().id)
        try { target.validate() } catch (_: IllegalArgumentException) {
            throw BeeMigrationIssue("合并后的账本或图片总量超过本机容量，请减少勾选。")
        }
        beeCheckMigrationSize(target)
        return target
    }
}

internal fun beeCheckMigrationSize(target: BeeLibrary) {
    val bytes = BeeLocalJson.encode(target).toString().toByteArray()
    try { compatible(bytes.size <= 24 * 1024 * 1024 - 64, "合计超过 24 MiB 本机账本容量，请减少勾选。") }
    finally { bytes.fill(0) }
}

private const val PHOTO_ISSUE = "小票不是可识别的 JPEG、PNG 或 WebP，或超过本机图片上限。"
private fun normalizePhoto(image: JSONObject, single: Boolean, changed: () -> Unit) {
    val mime = image.getString("mime")
    val encoded = image.getString("data")
    compatible(encoded.length in 4..5_592_408, PHOTO_ISSUE)
    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
    try {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        compatible(mime in setOf("image/jpeg", "image/png", "image/webp") && size.outMimeType == mime &&
            minOf(size.outWidth, size.outHeight) > 0, PHOTO_ISSUE)
        if (mime != "image/jpeg" || encoded.length > 1_600_000 || maxOf(size.outHeight, size.outWidth) > BEE_RECEIPT_MAX_EDGE) {
            val converted = beeOriginalImage(bytes) ?: throw BeeMigrationIssue(PHOTO_ISSUE)
            image.put("mime", converted.mime).put("data", converted.data)
            changed()
        }
    } finally { bytes.fill(0) }
    if (image.has("extra")) image.forEachObject("extra", if (single) 0 else 8) {
        normalizePhoto(it, true, changed)
    }
}

private fun bundleBook(json: JSONObject, desktop: Boolean): Pair<BeeBookData, String> {
    val notes = mutableListOf<String>()
    var converted = 0
    if (desktop) {
        if (json.optBoolean("private", false)) notes.add("原账本开启了金额隐藏。本机按现有全局隐私设置显示。")
        if (json.has("remindAt") && !json.isNull("remindAt")) notes.add("不启用原桌面提醒。")
        if ((json.optJSONObject("rates")?.length() ?: 0) > 0) notes.add("账户保存对应汇率。无对应账户的独立汇率不会复制。")
        val walletCurrencies = mutableMapOf<String, String>()
        json.forEachObject("accounts", 512) { account ->
            walletCurrencies[account.getString("name")] = account.getString("currency")
            if (account.getString("type") == "负债") {
                account.put("type", "贷款")
                notes.add("桌面负债账户归为贷款。")
            }
        }
        for (field in listOf("accounts", "categories", "tags")) json.forEachObject(field, 1024) { entry ->
            val color = entry.getInt("color")
            compatible(color in 0..7, INCOMPATIBLE)
            if (color > 5) entry.put("color", color % 6)
        }
        val cards = json.getJSONArray("cards")
        val mapped = (0 until cards.length()).map { cards.getString(it) }.filter { it in beeCards }.distinct()
        json.put("cards", JSONArray(mapped))
        // Early desktop exports used the UI caption as a transfer category.
        // Normalize just that sentinel before validating both rows and templates.
        fun transfer(row: JSONObject) {
            if (row.getString("kind") != "transfer") return
            if (row.opt("category") == "转账") row.put("category", "")
            if (!row.isNull("toCurrency")) {
                compatible(row.getString("toCurrency") == walletCurrencies[row.getString("toAccount")], INCOMPATIBLE)
            }
        }
        json.forEachObject("entries", BEE_ROWS_LIMIT, ::transfer)
        json.forEachObject("schedules", 500) { item ->
            val template = item.getJSONObject("template")
            transfer(template)
            if (!item.isNull("clock")) {
                val local = LocalDateTime.parse(template.getString("date"))
                val time = LocalTime.parse(item.getString("clock"))
                template.put("date", local.toLocalDate().atTime(time).toString())
            }
        }
        notes.add("首页、配色与图标按手机端可用样式显示。")
    }
    json.forEachObject("entries", BEE_ROWS_LIMIT) { row ->
        if (row.has("receipt")) normalizePhoto(row.getJSONObject("receipt"), false) { converted++ }
    }
    if (json.has("coverJpeg")) {
        val temp = JSONObject().put("mime", "image/jpeg").put("data", json.getString("coverJpeg"))
        normalizePhoto(temp, true) { converted++ }
        json.put("coverJpeg", temp.getString("data"))
    }
    if (converted > 0) notes.add("$converted 张图片为适配手机尺寸或格式转存为 JPEG。")
    val book = BeeLocalJson.decode(json)
    val safe = book.copy(schedules = book.schedules.map { it.copy(active = false) })
    safe.validate()
    return safe to notes.distinct().joinToString(" ")
}

// An authenticated but malformed archive must not trigger unbounded JSON recursion.
private fun checkedText(data: ByteArray): String {
    val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
    var depth = 0
    var escaped = false
    var quoted = false
    var nodes = 0
    for (ch in raw) {
        when {
            escaped -> escaped = false
            quoted && ch == '\\' -> escaped = true
            ch == '"' -> quoted = !quoted
            quoted -> Unit
            ch == '{' || ch == '[' -> compatible(++depth <= 16 && ++nodes <= 250_000)
            ch == '}' || ch == ']' -> compatible(--depth >= 0)
        }
    }
    compatible(depth == 0 && !quoted && raw.startsWith('{') && raw.endsWith('}'))
    return raw
}

internal fun beeBundleOpen(bytes: ByteArray, password: String): BeeBundlePreview {
    compatible(bytes.size <= BEE_BUNDLE_MAX, LARGE_BUNDLE)
    val raw = try { beeSeal(BEE_BUNDLE, bytes, password, true) }
        catch (_: Exception) { throw BeeMigrationIssue(BAD_BUNDLE) }
    try {
        val root = JSONObject(checkedText(raw))
        compatible(root.get("schema") == 1, "此备份版本不受支持，请升级至匹配的版本。")
        val source = root.getString("origin")
        compatible(source == "desktop" || source == "android")
        val packageId = root.getString("id")
        val created = Instant.parse(root.getString("createdAt"))
        val zone = root.getString("zone")
        compatible(packageId.length in 1..80 && zone.length in 1..100 && zone.none(Char::isISOControl))
        val ids = mutableSetOf<String>()
        val books = mutableListOf<BeeBundleItem>()
        root.forEachObject("books", 64) { json ->
            val original = json.getString("id")
            compatible(ids.add(original))
            val id = "LB-" + beeDigest("$packageId|$original")
            val name = json.getString("name").take(64).filterNot(Char::isISOControl)
            try {
                val (book, note) = bundleBook(json, source == "desktop")
                books.add(BeeBundleItem(name, id, book, note, json.optBoolean("private", false)))
            } catch (issue: BeeMigrationIssue) {
                books.add(BeeBundleItem(name, id, null, issue.hint))
            } catch (_: Exception) {
                books.add(BeeBundleItem(name, id, null, INCOMPATIBLE))
            }
        }
        compatible(books.isNotEmpty())
        return BeeBundlePreview(if (source == "desktop") "桌面" else "Android", zone,
            java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'", java.util.Locale.ROOT)
                .withZone(java.time.ZoneOffset.UTC).format(created), books)
    } catch (issue: BeeMigrationIssue) { throw issue }
    catch (_: Exception) { throw BeeMigrationIssue(BAD_BUNDLE) }
    finally { raw.fill(0) }
}
