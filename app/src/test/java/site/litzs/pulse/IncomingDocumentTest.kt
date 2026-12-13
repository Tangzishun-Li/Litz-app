package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.reader.IncomingBook

class IncomingDocumentTest {
    @Test fun acceptsEphemeralStreams() {
        assertEquals("收到的书籍.epub", IncomingBook.name(null, null, "application/epub+zip"))
        assertEquals("画册.epub", IncomingBook.name("画册.bin", "application/octet-stream",
            "APPLICATION/EPUB+ZIP; charset=UTF-8"))
        assertEquals("画册.epub", IncomingBook.name("画册.zip", "application/epub+zip", null))
        assertEquals("画册.EPUB", IncomingBook.name("画册.EPUB", null, null))
    }

    @Test fun recognizesOnlySupportedTypes() {
        assertNull(IncomingBook.name(null, "application/octet-stream", "text/unknown"))
        assertNull(IncomingBook.name("file.apk", null, null))
        assertEquals("一页.pdf", IncomingBook.name("一页", "application/pdf", null))
        assertEquals("文件.epub", IncomingBook.name("../文\u202E件.epub", null, null))
    }
}
