package site.litzs.pulse

import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Socket
import java.net.BindException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.reader.cast.PageLink
import site.litzs.pulse.reader.cast.ReadingAddress
import site.litzs.pulse.reader.cast.ShelfEndpoint
import site.litzs.pulse.reader.cast.ShelfReply
import site.litzs.pulse.reader.cast.WebPassage

class PageLinkTest {
    private fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
    private val loop = ReadingAddress(ip("127.0.0.1"), 32)
    private fun PageLink.req(route: String, more: String = "", origin: String = url.dropLast(1),
        host: String = url.dropLast(1).substringAfter("://")): String =
        Socket(loop.ip, url.dropLast(1).substringAfterLast(':').toInt()).use { socket ->
            socket.soTimeout = 3000
            val hdr = "$route HTTP/1.1\r\nHost: $host\r\nOrigin: $origin\r\n" +
                (if(more.isNotEmpty()) "$more\r\n" else "") + "\r\n"
            socket.getOutputStream().write(hdr.toByteArray())
            socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    private fun String.code() = substringAfter(' ').substringBefore(' ').toInt()
    private fun String.body() = substringAfter("\r\n\r\n")

    private fun PageLink.assertStopped() {
        // Closing the ServerSocket can wake a pending accept asynchronously. Wait for
        // its actual exit, then require refusal at connect, not a failed HTTP read.
        assertEquals(PageLink.State.CLOSED, state())
        assertNull(pairingCode())
        assertTrue("Listening thread did not stop", awaitListenerExit(3000))
        val endpoint = InetSocketAddress(loop.ip, url.dropLast(1).substringAfterLast(':').toInt())
        assertThrows(ConnectException::class.java) {
            Socket().use { it.connect(endpoint, 1500) }
        }
    }

    @Test fun exactLanScopeIncludingNonOctetSubnets() {
        val range = ReadingAddress(ip("192.168.11.50"),23)
        assertTrue(range.accepts(ip("192.168.10.30")))
        assertFalse(range.accepts(ip("192.168.9.30")))
        assertFalse(range.accepts(ip("127.0.0.1")))
        assertFalse(loop.accepts(ip("192.168.10.31")))
        assertTrue(runCatching { ReadingAddress(ip("198.51.100.2"), 24) }.isFailure)
        assertTrue(runCatching { ReadingAddress(ip("0.0.0.0"), 24) }.isFailure)
    }

    @Test fun oneReceiverOnlyAndNoOldOrDuplicateTurn() {
        val actions = mutableListOf<Boolean>()
        var now = 50L
        PageLink(loop, "<p>landing</p>", { now }) { actions.add(it) }.use { page ->
            val pin = page.pairingCode()!!
            val code = "X-Reading-Code: $pin"
            val first = page.req("GET /")
            assertEquals("<p>landing</p>",first.body())
            assertFalse(first.contains(pin))
            assertTrue(first.contains("Cache-Control: no-store"))
            assertEquals(400,page.req("GET /",host="unrelated.invalid").code())
            assertEquals(400,page.req("GET /","Host: another.invalid").code())
            assertEquals(403,page.req("POST /link",code,origin="https://unrelated.invalid").code())
            assertEquals(403,page.req("GET /page").code())
            assertEquals(403,page.req("POST /link","X-Reading-Code: 0").code())
            val token = page.req("POST /link",code).body()
            assertEquals(43,token.length)
            assertNull(page.pairingCode())
            assertEquals(403,page.req("POST /link",code).code())
            val auth="Authorization: Bearer $token"
            assertEquals(404,page.req("GET /book",auth).code())
            assertEquals(403,page.req("GET /page?token=$token").code())
            assertEquals(400,page.req("POST /next","$auth\r\nContent-Length: 8").code())
            page.publish("page one", true)
            val response = page.req("GET /page",auth)
            val etag = response.substringAfter("ETag: ").substringBefore("\r\n")
            assertEquals("page one",response.body())
            assertEquals(304,page.req("GET /page","$auth\r\nIf-None-Match: $etag").code())
            val binding="$auth\r\nIf-Match: $etag"
            assertEquals(204,page.req("POST /next",binding).code())
            assertEquals(409,page.req("POST /next",binding).code())
            page.publish("page two",true)
            assertEquals(409,page.req("POST /previous",binding).code())
            page.publish("page two",false)
            val id = page.req("GET /page",auth).substringAfter("ETag: ").substringBefore("\r\n")
            assertEquals(409,page.req("POST /next","$auth\r\nIf-Match: $id").code())
            assertEquals(listOf(true),actions)
            now+=90_001
            page.assertStopped()
        }
    }
    @Test fun endsAfterFiveIncorrectCodesOrThreeMinutesWaiting() {
        var now=0L
        PageLink(loop,"", {now}) {false}.use { page ->
            repeat(5) { assertEquals(403,page.req("POST /link","X-Reading-Code: 0").code()) }
            page.assertStopped()
        }
        PageLink(loop,"", {now}) {false}.use { page ->
            now+=180_000
            page.assertStopped()
        }
    }

    @Test fun shelfAuthorizationCanBeHandedOffButOldBrowserCannotWriteOrStopIt() {
        var now = 0L
        val writes = mutableListOf<String>()
        val began = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val shelf = ShelfEndpoint { request, commit ->
            if (request.route == "POST /position") {
                if (request.offset == "1") {
                    began.countDown()
                    check(resume.await(2, TimeUnit.SECONDS))
                }
                commit { writes.add(request.offset) }
            }
            ShelfReply(200)
        }
        PageLink(loop, "landing", { now }, library = shelf) { false }.use { page ->
            fun pair(code: String) = page.req("POST /link", "X-Reading-Code: $code")
            val pin = checkNotNull(page.pairingCode())
            assertEquals(403, page.req("GET /shelf").code())
            val auth = "Authorization: Bearer " + pair(pin).body()
            assertEquals(200, page.req("GET /shelf", auth).code())
            assertEquals(404, page.req("GET /page", auth).code())
            assertEquals(403, page.req("POST /position", auth, "https://other.invalid").code())
            val abandoned = page.req("POST /handoff", auth).body()
            assertEquals(204, page.req("POST /cancel", auth).code())
            assertEquals(403, pair(abandoned).code())
            val expired = page.req("POST /handoff", auth).body()
            now += 180_001
            assertNull(page.pairingCode())
            assertEquals(403, pair(expired).code())
            val fresh = page.req("POST /handoff", auth).body()
            assertEquals(8, fresh.length)
            val late = CompletableFuture.supplyAsync { page.req("POST /position", "$auth\r\nX-Offset: 1") }
            try {
                assertTrue(began.await(2, TimeUnit.SECONDS))
                val newAuth = "Authorization: Bearer " + pair(fresh).body()
                resume.countDown()
                assertEquals(403, late.get(3, TimeUnit.SECONDS).code())
                assertEquals(403, pair(fresh).code())
                assertEquals(403, page.req("POST /leave", auth).code())
                assertEquals(403, page.req("GET /chapter", auth).code())
                assertEquals(200, page.req("POST /position", "$newAuth\r\nX-Offset: 72").code())
                assertEquals(listOf("72"), writes)
                now += 1_800_001
                page.assertStopped()
            } finally { resume.countDown() }
        }
    }

    @Test fun aBusyPortIsNotReusedByASecondServerAndCanReopenAfterStop() {
        val port = PageLink(loop, "first") { false }.use { link ->
            val address = link.boundPort
            assertEquals("first", link.req("GET /").body())
            assertThrows(BindException::class.java) {
                PageLink(loop, "second", port = address) { false }.close()
            }
            address
        }
        // Restart immediately after each response, without a sleep, retry or test-side join.
        repeat(24) { cycle ->
            PageLink(loop, "again-$cycle", port = port) { false }.use { link ->
                assertEquals(port, link.boundPort)
                assertEquals("again-$cycle", link.req("GET /").body())
            }
        }
    }

    @Test fun epubPositionsRoundTripAcrossMarkupWithoutSendingSourceHtmlOrScripts() {
        val body = Jsoup.parse("""<body><h1>江岸</h1><p>  海面<b>微光</b>正好。</p>
            <div hidden>忽略</div><script>throw 1</script><p>末尾</p></body>""").body()
        val passage = WebPassage.markup(body, 1)
        assertEquals("江岸\n海面微光正好。\n末尾", passage.text)
        assertEquals("江岸" to 0, passage.headings.first())
        for (at in passage.text.indices.filter { passage.text[it] != '\n' }) {
            assertEquals(at, passage.start(passage.anchor(at)))
        }
        assertEquals(passage.text.indexOf("面"), passage.start("epubcfi(/6/4[ch]!/4/4/1:3)"))
        assertEquals(passage.text.indexOf("光"), passage.start("epubcfi(/6/4!/4/4/2,/1:1,/1:2)"))
        assertEquals(0, passage.start("unknown"))
    }
}
