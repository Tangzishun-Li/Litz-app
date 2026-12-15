package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.FlacLead

class FlacLeadTest {
    private fun header(size:Int,last:Boolean=true):ByteArray {
        val block=ByteArray(512)
        "fLaC".toByteArray().copyInto(block)
        block[7]=34
        block[42]=4
        block[45]=19
        block[65]=(if(last)134 else 6).toByte()
        block[66]=(size shr 16).toByte()
        block[67]=(size shr 8).toByte()
        block[68]=size.toByte()
        return block
    }
    @Test fun followsMetadataBoundariesAndAvoidsUnknownOrTruncatedInput() {
        for (size in listOf(192*1024,2_250_378,10_313_250,0xffffff)) {
            val h=header(size,size%2==0)
            val at=checkNotNull(FlacLead.picture(h,23_000_000))
            assertEquals(65,at.header)
            assertEquals(69+size,at.resume)
            for (end in 0..68) assertNull(FlacLead.picture(h.copyOf(end),23_000_000))
            assertNull(FlacLead.picture(h,at.resume.toLong()))
        }
        assertNull(FlacLead.picture(header(4096),23_000_000))
        assertNull(FlacLead.picture(header(1_000_000).also{it[42]=127},23_000_000))
        assertNull(FlacLead.picture(header(1_000_000).also{it[4]=6},23_000_000))
        assertNull(FlacLead.picture(header(1_000_000).also{it[42]=132.toByte()},23_000_000))
        assertNull(FlacLead.picture(header(1_000_000).also{it[1]=1},23_000_000))
    }
}
