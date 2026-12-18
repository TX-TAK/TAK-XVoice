package com.atakmap.android.xv.radio.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAudioDescriptorsTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun iface(
        num: Int,
        alt: Int,
        sub: Int,
    ) = bytes(9, 4, num, alt, if (alt == 0) 0 else 1, 1, sub, 0, 0)

    private fun format(
        ch: Int,
        subframe: Int,
        bits: Int,
        vararg rates: Int,
    ): ByteArray {
        val body = ArrayList<Int>()
        body += listOf(8 + 3 * rates.size, 0x24, 0x02, 0x01, ch, subframe, bits, rates.size)
        rates.forEach { body += listOf(it and 0xff, (it shr 8) and 0xff, (it shr 16) and 0xff) }
        return bytes(*body.toIntArray())
    }

    private fun endpoint(
        addr: Int,
        maxPkt: Int,
    ) = bytes(9, 5, addr, 0x01, maxPkt and 0xff, maxPkt shr 8, 1, 0, 0)

    /** Control interface, then OUT (iface 1) and IN (iface 2) streaming interfaces, alt 0 + alt 1 each. */
    private fun cableConfig(): ByteArray =
        listOf(
            iface(0, 0, 1),
            iface(1, 0, 2),
            iface(1, 1, 2),
            format(2, 2, 16, 48000),
            endpoint(0x03, 384),
            iface(2, 0, 2),
            iface(2, 1, 2),
            format(1, 2, 16, 48000),
            endpoint(0x83, 96),
        ).fold(ByteArray(0)) { a, b -> a + b }

    @Test
    fun `finds out and in streams with their formats`() {
        val s = UsbAudioDescriptors.parse(cableConfig())
        val out = s.out!!
        assertEquals(1, out.interfaceNumber)
        assertEquals(1, out.alternate)
        assertEquals(0x03, out.endpoint)
        assertEquals(384, out.maxPacket)
        assertEquals(2, out.channels)
        assertTrue(out.isPcm16)
        assertTrue(out.supportsRate(48000))
        val inp = s.inp!!
        assertEquals(2, inp.interfaceNumber)
        assertEquals(0x83, inp.endpoint)
        assertEquals(1, inp.channels)
        assertFalse(inp.supportsRate(44100))
    }

    @Test
    fun `alt zero and non streaming interfaces are ignored`() {
        val cfg = iface(0, 0, 1) + endpoint(0x81, 8) + iface(1, 0, 2)
        val s = UsbAudioDescriptors.parse(cfg)
        assertNull(s.out)
        assertNull(s.inp)
    }

    @Test
    fun `continuous rate range is understood`() {
        val cfg =
            iface(1, 1, 2) +
                bytes(14, 0x24, 0x02, 0x01, 2, 2, 16, 0, 0x40, 0x1f, 0, 0x80, 0xbb, 0) +
                endpoint(0x03, 384)
        val out = UsbAudioDescriptors.parse(cfg).out!!
        assertTrue(out.continuousRates)
        assertTrue(out.supportsRate(48000))
        assertFalse(out.supportsRate(96000))
    }

    @Test
    fun `truncated or garbage descriptors do not throw`() {
        assertNotNull(UsbAudioDescriptors.parse(ByteArray(0)))
        assertNotNull(UsbAudioDescriptors.parse(bytes(9, 4, 1)))
        assertNotNull(UsbAudioDescriptors.parse(bytes(0, 0, 0, 0)))
        val cut = cableConfig().copyOf(40)
        assertNotNull(UsbAudioDescriptors.parse(cut))
    }
}
