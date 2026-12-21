package com.atakmap.android.xv.radio.bt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BenshiAudioFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun decodeAll(vararg chunks: ByteArray): List<BenshiAudioMessage> {
        val out = ArrayList<BenshiAudioMessage>()
        val d = BenshiAudioFrames.Decoder()
        chunks.forEach { c -> d.feed(c) { out += it } }
        return out
    }

    @Test
    fun `audio frames escape the flag and escape bytes`() {
        val enc = BenshiAudioFrames.encode(BenshiAudioMessage.Audio(bytes(0x9C, 0x7E, 0x01, 0x7D)))
        assertArrayEquals(bytes(0x7E, 0x00, 0x9C, 0x7D, 0x5E, 0x01, 0x7D, 0x5D, 0x7E), enc)
    }

    @Test
    fun `end of transmission is the type byte and eight zeros`() {
        val enc = BenshiAudioFrames.encode(BenshiAudioMessage.End)
        assertArrayEquals(bytes(0x7E, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0x7E), enc)
    }

    @Test
    fun `round trip across arbitrary read boundaries`() {
        val payload = ByteArray(300) { (it * 37).toByte() } // contains 0x7E and 0x7D
        val stream = BenshiAudioFrames.encode(BenshiAudioMessage.Audio(payload)) + BenshiAudioFrames.encode(BenshiAudioMessage.End)
        for (cut in 1 until stream.size) {
            val msgs = decodeAll(stream.copyOfRange(0, cut), stream.copyOfRange(cut, stream.size))
            assertEquals("cut at $cut", 2, msgs.size)
            assertArrayEquals((msgs[0] as BenshiAudioMessage.Audio).sbc, payload)
            assertTrue(msgs[1] === BenshiAudioMessage.End)
        }
    }

    @Test
    fun `garbage before the first flag is skipped and a shared flag between frames works`() {
        val d = BenshiAudioFrames.Decoder()
        val out = ArrayList<BenshiAudioMessage>()
        d.feed(bytes(0x11, 0x22, 0x7E, 0x00, 0xAA, 0x7E, 0x02, 0, 0x7E)) { out += it }
        assertEquals(2, out.size)
        assertArrayEquals(bytes(0xAA), (out[0] as BenshiAudioMessage.Audio).sbc)
        assertTrue(out[1] === BenshiAudioMessage.Ack)
        assertEquals(2L, d.discarded)
    }

    @Test
    fun `an oversized frame is dropped and the decoder recovers`() {
        val d = BenshiAudioFrames.Decoder(maxBody = 16)
        val out = ArrayList<BenshiAudioMessage>()
        d.feed(byteArrayOf(0x7E) + ByteArray(40) { 1 }) { out += it }
        d.feed(BenshiAudioFrames.encode(BenshiAudioMessage.End)) { out += it }
        assertEquals(listOf(BenshiAudioMessage.End), out)
    }

    @Test
    fun `unknown types are kept for diagnostics`() {
        val out = decodeAll(bytes(0x7E, 0x05, 0x01, 0x02, 0x7E))
        val u = out.single() as BenshiAudioMessage.Unknown
        assertEquals(5, u.type)
        assertArrayEquals(bytes(1, 2), u.body)
    }
}
