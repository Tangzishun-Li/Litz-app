package site.litzs.pulse

import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.reader.cast.PageLink
import site.litzs.pulse.reader.cast.ReadingAddress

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
}
