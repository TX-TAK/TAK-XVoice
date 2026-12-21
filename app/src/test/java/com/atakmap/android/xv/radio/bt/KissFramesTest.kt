package com.atakmap.android.xv.radio.bt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class KissFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `data frames escape FEND and FESC`() {
        assertArrayEquals(
            bytes(0xC0, 0x00, 0x01, 0xDB, 0xDC, 0xDB, 0xDD, 0x02, 0xC0),
            KissFrames.encodeData(bytes(0x01, 0xC0, 0xDB, 0x02)),
        )
    }

    @Test
    fun `port goes in the high nibble of the command byte`() {
        assertEquals(0x30, KissFrames.encodeData(bytes(1), port = 3)[1].toInt() and 0xFF)
    }

    @Test
    fun `round trip across read boundaries, skipping empty frames`() {
        val ax25 = ByteArray(200) { (it * 31).toByte() }
        val stream = bytes(0xC0, 0xC0) + KissFrames.encodeData(ax25, port = 1)
        for (cut in 1 until stream.size) {
            val out = ArrayList<KissFrames.Frame>()
            val d = KissFrames.Decoder()
            d.feed(stream.copyOfRange(0, cut)) { out += it }
            d.feed(stream.copyOfRange(cut, stream.size)) { out += it }
            assertEquals("cut at $cut", 1, out.size)
            assertEquals(1, out[0].port)
            assertEquals(KissFrames.CMD_DATA, out[0].command)
            assertArrayEquals(ax25, out[0].data)
        }
    }

    @Test
    fun `an oversized frame is dropped`() {
        val out = ArrayList<KissFrames.Frame>()
        val d = KissFrames.Decoder(maxFrame = 8)
        d.feed(bytes(0xC0, 0x00) + ByteArray(20) { 1 } + bytes(0xC0)) { out += it }
        d.feed(KissFrames.encodeData(bytes(7))) { out += it }
        assertEquals(1, out.size)
        assertArrayEquals(bytes(7), out[0].data)
    }
}
