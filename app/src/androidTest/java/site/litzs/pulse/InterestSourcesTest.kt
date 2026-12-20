package site.litzs.pulse

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import site.litzs.pulse.data.PhoneIdentity
import site.litzs.pulse.interests.*

/** All response bodies below are generated locally. No account, cookies or public API requests. */
class InterestSourcesTest {
    @Before fun sandbox() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
    }

    private fun rows(start: Int, end: Int): String = JSONArray((start..end).map { index ->
        val repo = JSONObject().put("id", index).put("full_name", "demo-litz/repo-$index")
            .put("language", "Kotlin").put("topics", JSONArray(listOf("android")))
            .put("description", "开源阅读器").put("stargazers_count", 50 + index)
        JSONObject().put("repo", repo).put("starred_at", "2022-04-08T12:00:00Z")
    }).toString()

    @Test fun pagedStarsRetainFullHistoryOnFailuresAndNameChanges() = runBlocking {
        val calls = mutableListOf<String>()
        val catalog = PublicCatalog { url, dated ->
            check(dated)
            calls.add(url)
            if (url.endsWith("&page=1")) PublicPage(rows(1, 100), true)
            else PublicPage(rows(101, 101), false)
        }
        val complete = catalog.collect("demo-litz", true, 1000) { _, _ -> }
        assertEquals(101, complete.rows.size)
        assertFalse(complete.capture.partial)
        assertEquals(2, calls.size)
        assertTrue(calls.first().endsWith("/users/demo-litz/starred?per_page=100&page=1"))
        assertEquals(2022, complete.rows.first().saved?.year)
        val before = complete.applyTo(Atlas())
        val empty = PublicCatalog { _, _ -> PublicPage("[]", false) }.collect("demo-litz", true, 1500) { _, _ -> }
        val held = empty.applyTo(before).active
        assertEquals(101, Browse(unavailableOnly = true).apply(held.entries).size)
        assertTrue(complete.applyTo(Atlas(listOf(held))).active.entries.none { it.unavailable })
        val subset = complete.applyTo(before, complete.rows.take(1)).active
        assertTrue(subset.limited)
        assertEquals(101, subset.entries.count { !it.unavailable })
        val legacy = JSONObject(InterestCodec.encode(before)).apply { remove("revision") }
        assertEquals(before, InterestCodec.decode(legacy.toString()))
        val revised = before.copy(revision = 5L)
        assertEquals(revised, InterestCodec.decode(InterestCodec.encode(revised)))
        val interrupted = PublicCatalog { url, _ ->
            if (url.endsWith("&page=2")) throw InterestProblem("合成分页失败")
            PublicPage(rows(1, 100), true)
        }.collect("demo-litz", true, 2000) { _, _ -> }
        assertTrue(interrupted.capture.gap.contains("第 2 页"))
        val after = interrupted.applyTo(before)
        assertEquals(101, after.active.entries.size)
        assertFalse(after.active.entries.last().unavailable)
        assertEquals(1000L, after.active.imports.single().lastFull)
        val shifted = PublicCatalog { url, _ ->
            if (url.endsWith("&page=1")) PublicPage(rows(1, 100), true)
            else PublicPage(rows(100, 100).replace("repo-100", "moved"), false)
        }.collect("demo-litz", true, 2100) { _, _ -> }
        assertTrue(shifted.capture.partial)
        assertEquals(1, shifted.repeats)
        assertTrue(shifted.applyTo(before).active.entries.none { it.unavailable })
        val changed = PublicCatalog { _, _ ->
            PublicPage(rows(101, 101).replace("repo-101", "new-title"), false)
        }.collect("demo-litz", true, 3000) { _, _ -> }.applyTo(after)
        assertEquals(101, changed.active.entries.size)
        assertEquals(100, changed.active.entries.count { it.unavailable })
        assertEquals("demo-litz/new-title", changed.active.entries.single { !it.unavailable }.title)
        assertEquals(changed, InterestCodec.decode(InterestCodec.encode(changed)))
        val separate = complete.copy(user = "demo-other").applyTo(changed)
        assertEquals(2, separate.spaces.size)
        assertEquals(changed.active, separate.spaces.first())
        assertEquals(0, separate.active.entries.count { it.unavailable })
    }

    @Test fun exportedFilesAndAnonymousPagesPreserveFoldersAndDates() = runBlocking {
        val csv = "bvid,title,fav_time,folder\r\nBV0000000001,\"木工, 入门\",2022-12-05,甲\r\n" +
            "BV0000000001,\"木工, 入门\",2022-12-05,乙\r\nBAD,跳过,2020-01-01,无"
        val imported = InterestImport.file(csv, 1)
        assertEquals(3, imported.capture.rows)
        assertEquals(1, imported.capture.skipped)
        assertEquals(1, imported.repeats)
        assertEquals(setOf("甲","乙"), imported.rows.single().folders)
        assertEquals("木工, 入门", imported.rows.single().title)
        val page = """{"code":0,"data":{"info":{"title":"手作","media_count":3},"medias":[
            {"type":2,"bvid":"BV0000000001","title":"木工","fav_time":1670198400,"id":1,"upper":{"name":"示例工坊"}},
            {"type":2,"bvid":"BV0000000002","title":"已失效视频","id":2},
            {"type":24,"id":3,"title":"其他内容"}],"has_more":false}}"""
        val batch = PublicCatalog { url, dated ->
            check(!dated && url.endsWith("media_id=1001&ps=20&pn=1"))
            PublicPage(page)
        }.collect("ml1001", false, 2) { _, _ -> }
        assertEquals(2, batch.rows.size)
        assertTrue(batch.capture.partial)
        assertTrue(batch.rows.last().unavailable)
        assertNull(batch.rows.last().saved)
        val joined = batch.applyTo(imported.applyTo(Atlas()))
        assertEquals(2, joined.active.entries.size)
        assertEquals(setOf("甲","乙","手作"), joined.active.entries.first().folders)
        assertEquals(LocalDate.parse("2022-12-05"), joined.active.entries.first().saved)
        val rejected = PublicCatalog { _, _ -> PublicPage("""{"code":-403}""") }
            .collect("1001",false,3) { _, _ -> }
        assertTrue(rejected.capture.partial)
        assertEquals(joined.active.entries,rejected.applyTo(joined).active.entries)
        assertEquals(1, Browse(unavailableOnly = true).apply(joined.active.entries).size)
        assertTrue(Browse(excludedThemes = setOf("手作")).apply(joined.active.entries).isEmpty())
        assertTrue(runCatching { InterestImport.file("[".repeat(10000), 4) }.isFailure)
        assertTrue(runCatching { InterestImport.file("""[{"url":"file:///no"}]""", 4) }.isFailure)
    }

    @Test fun discoverAndFollowStableReleasesWithoutRepeatingTheBaseline() = runBlocking {
        var tag = "v1.0"
        val catalog = PublicCatalog { url, _ ->
            if (url.contains("/search/")) {
                check(url.contains("archived%3Afalse"))
                val repo = JSONArray(rows(1,1)).getJSONObject(0).getJSONObject("repo")
                PublicPage(JSONObject().put("items", JSONArray().put(repo)).toString())
            } else {
                check(url.endsWith("/repos/demo-litz/repo-1/releases/latest"))
                PublicPage("""{"tag_name":"$tag","published_at":"2024-04-10T09:00:00Z"}""")
            }
        }
        val chosen = catalog.discover("阅读", false, 11).single().copy(tracking = true, note = "测试备注")
        val first = catalog.releases(Cabinet(entries = listOf(chosen)),12) { _, _ -> }
        assertFalse(first.entries.single().edition!!.unseen)
        tag = "v1.1"
        val second = catalog.releases(first,13) { _, _ -> }
        assertTrue(second.entries.single().edition!!.unseen)
        val read = second.copy(entries = second.entries.map { it.copy(edition = it.edition?.copy(unseen = false)) })
        val repeat = catalog.releases(read,14) { _, _ -> }
        assertEquals(read.entries, repeat.entries)
        val offline = PublicCatalog { _, _ -> throw InterestProblem("离线") }.releases(repeat,15) { _, _ -> }
        assertEquals(repeat.entries,offline.entries)
        assertTrue(offline.updateInfo.contains("离线"))
        assertEquals(offline, InterestCodec.decode(InterestCodec.encode(Atlas(listOf(offline)))).active)
        val cancelled = runCatching {
            PublicCatalog { _, _ -> throw CancellationException() }.collect("demo", true, 2) { _, _ -> }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    @Test fun briefPreferenceStateIsIsolatedBySpaceAndSurvivesTheEncryptedCodec() {
        val one = BriefItem(
            "g:example/one", BriefItemKind.REPOSITORY, "最近在升温", BriefSectionKind.RISING, 1,
            title = "example/one", repo = "example/one", url = "https://github.com/example/one",
        )
        val two = BriefItem(
            "g:example/two", BriefItemKind.REPOSITORY, "值得早发现", BriefSectionKind.EARLY, 2,
            title = "example/two", repo = "example/two", url = "https://github.com/example/two",
        )
        val brief = BriefState().save(one, BriefBucket.HOT, 100L).ignore(two, BriefBucket.FRESH, 200L)
        val atlas = Atlas(
            spaces = listOf(Cabinet(name = "甲"), Cabinet(name = "乙", brief = brief)),
            current = 1, revision = 4L,
        )
        val round = InterestCodec.decode(InterestCodec.encode(atlas))
        assertEquals(atlas, round)
        assertTrue(round.spaces[0].brief.isEmpty)
        assertEquals(BriefDisposition.SAVED, round.spaces[1].brief.disposition(one.key))
        assertEquals(BriefDisposition.IGNORED, round.spaces[1].brief.disposition(two.key))
        assertEquals(brief.feedback, round.spaces[1].brief.feedback)
        assertEquals(brief, round.spaces[1].brief)
        val accountOne = round.copy(current = 0)
        val accountTwo = round.copy(current = 1)
        assertTrue(accountOne.active.brief.isEmpty)
        assertEquals(brief, accountTwo.active.brief)
        assertTrue(InterestCodec.decode(InterestCodec.encode(accountOne)).active.brief.isEmpty)
        assertEquals(brief, InterestCodec.decode(InterestCodec.encode(accountTwo)).active.brief)
        val undone = round.spaces[1].brief.undoLast()
        assertEquals(BriefDisposition.NONE, undone.disposition(two.key))
        assertEquals(BriefDisposition.SAVED, undone.disposition(one.key))

        // An archive saved before brief existed has no "brief" object and reads as empty state.
        val legacyJson = JSONObject(InterestCodec.encode(Atlas(spaces = listOf(Cabinet(name = "旧档", brief = brief)))))
        legacyJson.getJSONArray("spaces").getJSONObject(0).remove("brief")
        val legacy = InterestCodec.decode(legacyJson.toString())
        assertTrue(legacy.active.brief.isEmpty)
        assertEquals("旧档", legacy.active.name)
        val reencoded = JSONObject(InterestCodec.encode(legacy))
        assertFalse(reencoded.getJSONArray("spaces").getJSONObject(0).has("brief"))
    }
}
