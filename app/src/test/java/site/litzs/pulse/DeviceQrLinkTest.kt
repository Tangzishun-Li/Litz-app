package site.litzs.pulse

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class DeviceQrLinkTest {
    private val id = "ab12".repeat(8)
    private val code = "litz-device:1:$id"
    private val monitor = setOf(MacGrant.MONITOR)

    private class Scenario {
        var now = 10_000L
        var calls = 0
        var owner = true
        var books = true
        var disabled = emptySet<Part>()
        var offered = MacStatus(false, 0, supported = MacGrant.entries.toSet(), bookRequests = true)
        val sent = mutableListOf<DeviceQrDecision>()
        var intercept: suspend (DeviceQrDecision) -> Unit = {}
        val link = DeviceQrLink({ now }, { it !in disabled }, { only ->
            if (!owner || only && !books) throw MacLinkFailure("授权已变化")
        }, { calls++; offered }) { req ->
            sent += req
            intercept(req)
            when (req.action) {
                "scan" -> DeviceQrReply("scanned", req.id, "windows", "001234", 90)
                "approve" -> DeviceQrReply("approved", req.id,
                    grants = req.grants.map { it.wire }, booksOnly = true.takeIf { req.booksOnly })
                "deny" -> DeviceQrReply("denied", req.id)
                else -> error("Unexpected operation")
            }
        }
    }

    private suspend fun refuses(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected a rejected decision")
        } catch (e: MacLinkFailure) {
            assertFalse(e.hint.contains(id))
            assertFalse(e.hint.contains("001234"))
        }
    }

    @Test fun onlyLiteralDesktopCodesCanStartANetworkOperation() = runBlocking {
        val s = Scenario()
        for (raw in listOf("", id, " $code", "$code\n", code.uppercase(), code.dropLast(1),
            code.replace(":1:", ":2:"), code + "0", code + "?to=https://example.org",
            "https://example.org/?qr=$code", code.replaceFirst("1", "１"), code.replaceFirst("a", "A"))) {
            assertFalse(DeviceQrLink.accepts(raw))
            refuses { s.link.scan(raw) }
        }
        assertTrue(DeviceQrLink.accepts(code))
        assertEquals(0, s.calls)
        assertTrue(s.sent.isEmpty())
    }

    @Test fun scanningOnlyShowsAChallengeAndBindsItToOneLinkAndOneDecision() = runBlocking {
        val s = Scenario()
        val old = s.link.scan(code)
        val current = s.link.scan(code)
        assertEquals("windows", current.platform)
        assertEquals("001234", current.check)
        assertEquals(100_000L, current.expiresAtElapsedMs)
        assertFalse(current.toString().contains(id))
        assertEquals("DeviceQrScan(private)", current.toString())
        assertFalse(current.toString().contains(current.check))
        assertEquals(listOf("scan", "scan"), s.sent.map { it.action })
        refuses { s.link.approve(old, monitor) }
        refuses { Scenario().link.approve(current, monitor) }
        s.link.deny(current)
        refuses { s.link.approve(current, monitor) }
        assertEquals(listOf("scan", "scan", "deny"), s.sent.map { it.action })
        assertTrue(s.sent.all { it.grants.isEmpty() && !it.booksOnly })
    }

    @Test fun dependenciesModulesAndLatestServerCapabilitiesCanOnlyNarrowSelection() = runBlocking {
        val s = Scenario()
        s.disabled = setOf(Part.AI, Part.RSS, Part.MUSIC, Part.READER)
        s.offered = MacStatus(false, 0, supported = MacGrant.entries.toSet(), unsupported = setOf("nas"),
            bookRequests = true, pairDefaults = monitor)
        val scan = s.link.scan(code)
        assertEquals(setOf(MacGrant.MONITOR, MacGrant.DETAILS, MacGrant.FLOW, MacGrant.PROCESSES, MacGrant.OPS),
            scan.supported)
        assertFalse(scan.bookRequests)
        s.disabled = emptySet()
        refuses { s.link.approve(scan, setOf(MacGrant.NETEASE)) }
        refuses { s.link.approve(scan, setOf(MacGrant.FLOW)) }
        refuses { s.link.approve(scan, emptySet()) }
        refuses { s.link.approve(scan, emptySet(), booksOnly = true) }
        s.offered = MacStatus(false, 0, supported = setOf(MacGrant.DETAILS))
        refuses { s.link.approve(scan, monitor) }
        assertEquals(listOf("scan"), s.sent.map { it.action })
        assertTrue(s.link.scan(code).supported.isEmpty())
    }

    @Test fun approvingDoesNotAppendDefaultsOrMusicAndOnlyBooksRequiresItsOwnOwner() = runBlocking {
        val s = Scenario()
        s.offered = MacStatus(false, 0, supported = monitor + MacGrant.NETEASE, pairMusic = true,
            pairDefaults = monitor + MacGrant.NETEASE, bookRequests = true)
        val scan = s.link.scan(code)
        refuses { s.link.approve(scan, monitor, booksOnly = true) }
        s.link.approve(scan, monitor)
        assertEquals(monitor, s.sent.last().grants)
        assertFalse(s.sent.last().booksOnly)
        val book = s.link.scan(code)
        s.books = false
        refuses { s.link.approve(book, emptySet(), booksOnly = true) }
        assertEquals("scan", s.sent.last().action)
        s.books = true
        s.link.approve(s.link.scan(code), emptySet(), booksOnly = true)
        assertEquals("approve", s.sent.last().action)
        assertTrue(s.sent.last().grants.isEmpty() && s.sent.last().booksOnly)
    }

    @Test fun bindingChangesExpiryAndLostRepliesNeverRetryApproval() = runBlocking {
        val s = Scenario()
        val expired = s.link.scan(code)
        s.now = expired.expiresAtElapsedMs
        refuses { s.link.approve(expired, monitor) }
        val owner = s.link.scan(code)
        s.owner = false
        refuses { s.link.approve(owner, monitor) }
        s.owner = true
        val late = s.link.scan(code)
        s.intercept = { s.owner = false }
        refuses { s.link.approve(late, monitor) }
        s.owner = true
        s.intercept = {}
        val lost = s.link.scan(code)
        s.intercept = { throw IOException("connection lost") }
        refuses { s.link.approve(lost, monitor) }
        refuses { s.link.approve(lost, monitor) }
        assertEquals(2, s.sent.count { it.action == "approve" })
    }

    @Test fun cancelledDecisionCannotRaceWithAnotherOrBeReplayed() = runBlocking {
        val s = Scenario()
        val scan = s.link.scan(code)
        s.intercept = { awaitCancellation() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { s.link.approve(scan, monitor) }
        refuses { s.link.deny(scan) }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        s.intercept = {}
        refuses { s.link.approve(scan, monitor) }
        assertEquals(listOf("scan", "approve"), s.sent.map { it.action })
    }

    @Test fun everySuccessfulReplyMustEchoTheExactChallengeAndRequestedGrants() {
        val request = DeviceQrDecision("scan", id)
        for (platform in listOf("macos", "linux", "windows"))
            assertTrue(DeviceQrReply("scanned", id, platform, "000000", 120).matches(request))
        assertFalse(DeviceQrReply("scanned", id, "web", "000000", 120).matches(request))
        assertFalse(DeviceQrReply("scanned", id, "linux", "００００００", 120).matches(request))
        assertFalse(DeviceQrReply("scanned", id, "linux", "000000", 0).matches(request))
        assertFalse(DeviceQrReply("scanned", id, "linux", "000000", 121).matches(request))
        val approve = DeviceQrDecision("approve", id, monitor + MacGrant.DETAILS)
        val exact = listOf("details", "monitor")
        assertTrue(DeviceQrReply("approved", id, grants = exact).matches(approve))
        for (reply in listOf(
            DeviceQrReply("approved", "0".repeat(32), grants = exact),
            DeviceQrReply("denied", id, grants = exact),
            DeviceQrReply("approved", id, grants = exact, booksOnly = false),
            DeviceQrReply("approved", id, grants = listOf("monitor", "monitor")),
            DeviceQrReply("approved", id, grants = exact + "netease"),
            DeviceQrReply("approved", id, grants = listOf("monitor")),
            DeviceQrReply("approved", id, check = "001234", grants = exact),
        )) assertFalse(reply.matches(approve))
        val book = DeviceQrDecision("approve", id, booksOnly = true)
        assertFalse(DeviceQrReply("approved", id, grants = emptyList()).matches(book))
        assertTrue(DeviceQrReply("approved", id, grants = emptyList(), booksOnly = true).matches(book))
        assertFalse(DeviceQrReply("denied", id, grants = emptyList()).matches(DeviceQrDecision("deny", id)))
    }
}
