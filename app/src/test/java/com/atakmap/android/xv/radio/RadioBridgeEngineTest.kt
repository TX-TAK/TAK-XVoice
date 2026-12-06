package com.atakmap.android.xv.radio

import com.atakmap.android.xv.audio.OpusDecoder
import com.atakmap.android.xv.audio.OpusEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBridgeEngineTest {
    private class FakeEncoder : OpusEncoder {
        override val sampleRateHz = 48_000
        override val channels = 1
        override val frameSamples = 480

        override fun encode(pcm: ShortArray) = byteArrayOf(1)

        override fun close() {}
    }

    private class FakeDecoder(private val level: Short = 10_000) : OpusDecoder {
        override val sampleRateHz = 48_000
        override val channels = 1

        override fun decode(opusPayload: ByteArray) = ShortArray(480) { level }

        override fun close() {}
    }

    private class FakeRadio : RadioInterface {
        override val kind = RadioInterfaceKind.USB_CABLE
        override val capabilities = setOf(RadioCapability.AUDIO_RX, RadioCapability.AUDIO_TX)
        val written = ArrayList<ShortArray>()

        override fun open(listener: RadioInterface.Listener) = true

        override fun close() {}

        override fun writeTxAudio(
            pcm: ShortArray,
            n: Int,
        ) {
            written += pcm.copyOf(n)
        }
    }

    private class Rec : RadioBridgeEngine.Sink {
        val monitored = ArrayList<Int>()
        val opus = ArrayList<Int>() // frame sizes; 0 = end
        val links = ArrayList<BridgeLink>()

        override fun monitor(
            pcm: ShortArray,
            n: Int,
        ) {
            monitored += n
        }

        override fun rxOpus(opus: ByteArray) {
            this.opus += opus.size
        }

        override fun link(
            link: BridgeLink,
            reason: String?,
        ) {
            links += link
        }
    }

    private var now = 0L
    private val radio = FakeRadio()
    private val rec = Rec()

    private fun engine(mode: TxMode = TxMode.CONTROL_OPERATOR) =
        RadioBridgeEngine(radio, FakeEncoder(), FakeDecoder(), rec, mode, 10_000, { now }).also {
            it.onLinkChanged(true, null)
        }

    private fun loud() = ShortArray(480) { if (it % 2 == 0) 12_000 else -12_000 }

    private fun quiet() = ShortArray(480)

    @Test
    fun `squelch opens on traffic, forwards opus and monitor, and ends the transmission`() {
        val e = engine()
        repeat(10) {
            e.onRxAudio(quiet(), 480)
            now += 10
        }
        assertTrue(rec.opus.isEmpty())
        repeat(5) {
            e.onRxAudio(loud(), 480)
            now += 10
        }
        assertEquals(5, rec.monitored.size)
        assertEquals(List(5) { 1 }, rec.opus)
        assertTrue(rec.links.contains(BridgeLink.RX))
        repeat(60) {
            e.onRxAudio(quiet(), 480)
            now += 10
        }
        assertEquals(0, rec.opus.last())
        assertEquals(BridgeLink.READY, rec.links.last())
    }

    @Test
    fun `partial chunks are reassembled into whole frames`() {
        val e = engine()
        val l = loud()
        e.onRxAudio(l, 200)
        e.onRxAudio(l, 280)
        assertEquals(1, rec.monitored.size)
    }

    @Test
    fun `channel audio keys the radio with tone first, then speech over tone, then releases`() {
        val e = engine()
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertEquals(1, radio.written.size)
        val preroll = radio.written[0]
        assertTrue("tone only: well under the speech level", preroll.maxOf { Math.abs(it.toInt()) } < 3_000)
        assertEquals(BridgeLink.TX, rec.links.last())
        // Speech is held until the pre-roll has elapsed.
        now += 400
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        val speech = radio.written.last()
        assertTrue("speech now audible", speech.maxOf { Math.abs(it.toInt()) } > 5_000)
        // The frame queued during pre-roll goes out next.
        now += 10
        e.tick()
        // Talker stops: tail keeps the tone, then it releases and goes idle.
        e.submitTxOpus(ByteArray(0))
        now += 100
        e.tick()
        val tail = radio.written.last()
        assertTrue(tail.maxOf { Math.abs(it.toInt()) } in 1..3_000)
        now += 400
        e.tick()
        now += 400
        e.tick()
        val n = radio.written.size
        now += 10
        e.tick()
        assertEquals("idle writes nothing", n, radio.written.size)
        assertEquals(BridgeLink.READY, rec.links.last())
    }

    @Test
    fun `receive only mode never transmits`() {
        val e = engine(TxMode.OFF)
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertTrue(radio.written.isEmpty())
    }

    @Test
    fun `a busy channel blocks keying and drops the speech rather than sending it late`() {
        val e = engine()
        repeat(5) {
            e.onRxAudio(loud(), 480)
            now += 10
        }
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertTrue(radio.written.isEmpty())
        // Even after the channel clears, the stale speech is gone.
        repeat(60) {
            e.onRxAudio(quiet(), 480)
            now += 10
        }
        e.tick()
        assertTrue(radio.written.isEmpty())
    }

    @Test
    fun `received audio while we are keyed is ignored`() {
        val e = engine()
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        val before = rec.monitored.size
        e.onRxAudio(loud(), 480)
        assertEquals(before, rec.monitored.size)
    }

    @Test
    fun `time limit cuts the transmission off`() {
        val e = engine()
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        now += 400
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        now += 10_000
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        now += 10
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        val last = radio.written.last()
        assertTrue("only the keep-alive tone after the limit", last.maxOf { Math.abs(it.toInt()) } < 3_000)
    }

    @Test
    fun `unplugging the radio drops the link and clears state`() {
        val e = engine()
        repeat(5) {
            e.onRxAudio(loud(), 480)
            now += 10
        }
        e.onLinkChanged(false, "Cable unplugged")
        assertEquals(BridgeLink.NO_RADIO, rec.links.last())
        assertEquals(0, rec.opus.last())
        assertFalse(rec.links.isEmpty())
    }
}
