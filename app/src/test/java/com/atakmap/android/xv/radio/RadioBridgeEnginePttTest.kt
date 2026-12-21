package com.atakmap.android.xv.radio

import com.atakmap.android.xv.audio.OpusDecoder
import com.atakmap.android.xv.audio.OpusEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine with a radio that has its own PTT line (a Bluetooth handheld). */
class RadioBridgeEnginePttTest {
    private class FakeEncoder : OpusEncoder {
        override val sampleRateHz = 48_000
        override val channels = 1
        override val frameSamples = 480

        override fun encode(pcm: ShortArray) = byteArrayOf(1)

        override fun close() {}
    }

    private class FakeDecoder : OpusDecoder {
        override val sampleRateHz = 48_000
        override val channels = 1

        override fun decode(opusPayload: ByteArray) = ShortArray(480) { 10_000 }

        override fun close() {}
    }

    private class PttRadio : RadioInterface {
        override val kind = RadioInterfaceKind.BLUETOOTH_HT
        override val capabilities =
            setOf(RadioCapability.AUDIO_RX, RadioCapability.AUDIO_TX, RadioCapability.PTT_CONTROL)
        val events = ArrayList<String>()
        val written = ArrayList<ShortArray>()

        override fun open(listener: RadioInterface.Listener) = true

        override fun close() {}

        override fun setKeyed(keyed: Boolean) {
            events += if (keyed) "key" else "unkey"
        }

        override fun writeTxAudio(
            pcm: ShortArray,
            n: Int,
        ) {
            events += "audio"
            written += pcm.copyOf(n)
        }
    }

    private class NullSink : RadioBridgeEngine.Sink {
        override fun monitor(
            pcm: ShortArray,
            n: Int,
        ) {}

        override fun rxOpus(opus: ByteArray) {}

        override fun link(
            link: BridgeLink,
            reason: String?,
        ) {}
    }

    private var now = 0L
    private val radio = PttRadio()

    private fun engine() =
        RadioBridgeEngine(radio, FakeEncoder(), FakeDecoder(), NullSink(), TxMode.MEMBERS, 10_000, { now }).also {
            it.onLinkChanged(true, null)
        }

    @Test
    fun `keys before the first frame, sends no keep-alive tone, and un-keys after the tail`() {
        val e = engine()
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertEquals("key", radio.events.first())
        assertTrue("pre-roll is silence, not the tone", radio.written.all { f -> f.all { it.toInt() == 0 } })
        now += 400
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertTrue("speech goes out", radio.written.last().any { it.toInt() != 0 })
        e.submitTxOpus(ByteArray(0))
        // Tail (400 ms) and release (400 ms) run out.
        repeat(100) {
            now += 10
            e.tick()
        }
        assertEquals("unkey", radio.events.last())
        assertEquals("keyed exactly once", 1, radio.events.count { it == "key" })
        val n = radio.events.size
        now += 1_000
        e.tick()
        assertEquals("idle does nothing", n, radio.events.size)
    }

    @Test
    fun `losing the radio forgets the key state so the next transmission keys again`() {
        val e = engine()
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        e.onLinkChanged(false, "gone")
        e.onLinkChanged(true, null)
        now += 2_000
        e.submitTxOpus(byteArrayOf(1))
        e.tick()
        assertEquals(2, radio.events.count { it == "key" })
    }
}
