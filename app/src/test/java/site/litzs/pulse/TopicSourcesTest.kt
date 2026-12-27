package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.*

class TopicSourcesTest {
    @Test fun mixedRadarTextKeepsOnlyDistinctRepositories() {
        val pasted = "1. https://github.com/Demo/Tracker?campaign=demo\n" +
            "2. [晨间](https://github.com/Demo/Reader.git)  demo/tracker，Demo/Notebook\n" +
            "https://example.invalid/Demo/Other https://github.com@fake.invalid/foo/bar"
        assertEquals(listOf("Demo/Tracker", "Demo/Reader", "Demo/Notebook"), TopicSources.pasted(pasted))
        assertEquals("Owner/Project", TopicSources.repo(" HTTPS://GITHUB.COM/Owner/Project/#readme "))
        listOf("https://github.com.fake.invalid/a/b", "http://github.com/a/b", "https://x@github.com/a/b",
            "https://github.com:8443/a/b", "https://github.com/%61/b", "https://github.com/a/b/issues",
            "https://github.com/a//b", "owner/..", "owner/.", "bad--user/name", "a/b/c", "/a/b", "file:///a/b")
            .forEach { assertNull(it, TopicSources.repo(it)) }
        assertThrows(IllegalArgumentException::class.java) { TopicSources.pasted("a".repeat(65_537)) }
    }

    @Test fun manualAndRadarInputsRejectRepeatedGitSuffixesBeforeEditing() {
        val bad = listOf("Demo/Task.git.git", "Demo/Task.GIT.git", "Demo/Task.git.Git",
            "https://github.com/Demo/Task.git.git/?ref=example", "https://github.com/Demo/Task.git.git.git")
        bad.forEach { assertNull(it, TopicSources.repo(it)) }
        val valid = listOf("Demo/Task", "Demo/Task.git", "https://github.com/Demo/Task.git")
        for (input in valid) {
            val canonical = checkNotNull(TopicSources.repo(input))
            assertEquals("Demo/Task", canonical)
            assertEquals(canonical, TopicSources.repo(canonical))
            assertEquals(canonical, TopicDraft(canonical, TopicSource.MANUAL).repo)
        }
        assertEquals(listOf("Demo/Keep"), TopicSources.pasted((bad + "Demo/Keep.git").joinToString("\n")))
    }

    @Test fun pickerReadsActiveStarsAndBriefSeparatelyWithoutPrivateContent() {
        val row = checkNotNull(ShareLinks.parse("https://github.com/Demo/Star", 1)).copy(
            caption = "项目介绍", note = "私人收藏备注", localTitle = "本机标题")
        val cabinet = Cabinet(entries = listOf(row, row.copy(key = "past:demo", url = "https://github.com/Demo/Old"),
            row.copy(origin = Origin.BILI, url = "https://github.com/Demo/Foreign")),
            brief = BriefState(saved = setOf("g:demo/daily", "a:article", "g:../invalid"), ignored = setOf("g:demo/no")))
        val atlas = Atlas(listOf(Cabinet(), cabinet), 1)
        assertTrue(TopicSources.stars(atlas.spaces.first()).isEmpty())
        assertEquals(listOf("Demo/Star"), TopicSources.stars(atlas.active))
        assertEquals(listOf("demo/daily"), TopicSources.savedBrief(atlas.active))
        val issue = BriefParser.parse("1. Demo/New · 每日简报\n2. Demo/Other · 示例")
        assertEquals(listOf("Demo/New", "Demo/Other"), TopicSources.issue(issue))
        assertFalse(TopicDraft("Demo/Star", TopicSource.STARS, TopicFields(note = row.note)).toString().contains(row.note))
    }

    @Test fun onlyTopicCrudAndSafeFieldsAreValid() {
        val id = "00000000-0000-4000-8000-000000000001"
        assertTrue(topicRoute("GET", "/repo-topics"))
        assertTrue(topicRoute("POST", "/repo-topics"))
        assertTrue(topicRoute("PUT", "/repo-topics/$id"))
        for (bad in listOf("DELETE", "PATCH", "POST", "GET")) assertFalse(topicRoute(bad, "/repo-topics/$id"))
        for (bad in listOf("/repo-topics", "/repo-topics/generate", "/repo-topics/$id/publish",
            "/repo-topics/$id?admin=1", "/repo-topics/../documents/x", "/repo-topics/$id/"))
            assertFalse(topicRoute("PUT", bad))
        val fields = TopicFields(tag = "工具", score = 10, note = "👩".repeat(2000), imageUrl = "https://example.invalid/p.png")
        assertNull(fields.error)
        assertNotNull(fields.copy(note = fields.note + "字").error)
        assertNotNull(fields.copy(score = 0).error)
        assertNotNull(fields.copy(score = 11).error)
        assertNotNull(fields.copy(tag = "#开源").error)
        assertNotNull(fields.copy(tag = "有 空格").error)
        assertNotNull(fields.copy(summary = "写".repeat(601)).error)
        assertNotNull(fields.copy(imageUrl = "https://user@example.invalid/img").error)
        assertNotNull(fields.copy(referenceUrl = "http://example.invalid").error)
    }
}
