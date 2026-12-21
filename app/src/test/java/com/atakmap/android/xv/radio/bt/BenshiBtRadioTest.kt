package com.atakmap.android.xv.radio.bt

import com.atakmap.android.xv.radio.RadioInterface
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenshiBtRadioTest {
    /** Encodes each 128-sample frame as 4 marker bytes; decodes each byte of SBC as one frame of 128 samples. */
    private class FakeSbc : SbcCodec {
        override val frameSamples = SbcCodec.FRAME_SAMPLES
        var encoded = 0

        override fun encode(pcm32k: ShortArray): ByteArray {
            assertEquals(frameSamples, pcm32k.size)
            encoded++
            return byteArrayOf(0x9C.toByte(), 1, 2, 3)
        }

        override fun decode(
            sbc: ByteArray,
            out: (ShortArray, Int) -> Unit,
        ): Int {
            sbc.forEach { out(ShortArray(frameSamples) { 1_000 }, frameSamples) }
            return sbc.size * frameSamples
        }
    }

    /** The radio's side of the socket: what XV sends lands in [sent]; [toPhone] feeds XV's reads. */
    private class FakeLink(private val fail: Boolean = false) : BtRadioLink {
        val sent = ByteArrayOutputStream()
        val toPhone = PipedOutputStream()
        private val phoneIn = PipedInputStream(toPhone, 65_536)

        override fun connect(): BtRadioLink.Streams {
            if (fail) throw IOException("no radio")
            val out =
                object : OutputStream() {
                    override fun write(b: Int) = synchronized(sent) { sent.write(b) }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) = synchronized(sent) { sent.write(b, off, len) }
                }
            return BtRadioLink.Streams(phoneIn, out)
        }

        override fun close() {
            try {
                toPhone.close()
            } catch (_: IOException) {
            }
        }

        fun sentMessages(): List<BenshiAudioMessage> {
            val msgs = ArrayList<BenshiAudioMessage>()
            BenshiAudioFrames.Decoder().feed(synchronized(sent) { sent.toByteArray() }) { msgs += it }
            return msgs
        }
    }

    private class Listener : RadioInterface.Listener {
        val links = CopyOnWriteArrayList<Boolean>()
        val rxSamples = java.util.concurrent.atomic.AtomicInteger()
        val up = CountDownLatch(1)
        val down = CountDownLatch(1)

        override fun onRxAudio(
            pcm: ShortArray,
            n: Int,
        ) {
            rxSamples.addAndGet(n)
        }

        override fun onLinkChanged(
            up: Boolean,
            reason: String?,
        ) {
            links += up
            if (up) this.up.countDown() else down.countDown()
        }
    }

    private var now = 0L
    private val sbc = FakeSbc()
    private val link = FakeLink()
    private val radio = BenshiBtRadio(link, sbc) { now }
    private val l = Listener()

    @After
    fun tearDown() = radio.close()

    private fun connected(): BenshiBtRadio {
        radio.open(l)
        assertTrue(l.up.await(2, TimeUnit.SECONDS))
        return radio
    }

    private fun waitFor(cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 2_000
        while (!cond() && System.currentTimeMillis() < until) Thread.sleep(5)
        assertTrue(cond())
    }

    @Test
    fun `nothing is sent while un-keyed`() {
        val r = connected()
        r.writeTxAudio(ShortArray(4_800) { 5_000 }, 4_800)
        Thread.sleep(100)
        assertEquals(0, link.sentMessages().size)
        assertEquals(0, sbc.encoded)
    }

    @Test
    fun `keyed audio goes out as SBC frames and un-keying sends the end marker`() {
        val r = connected()
        r.setKeyed(true)
        // 100 ms at 48 kHz = 3200 samples at 32 kHz = 25 SBC frames of 128.
        repeat(10) { r.writeTxAudio(ShortArray(480) { 5_000 }, 480) }
        r.setKeyed(false)
        waitFor { link.sentMessages().lastOrNull() === BenshiAudioMessage.End }
        val msgs = link.sentMessages()
        val audio = msgs.count { it is BenshiAudioMessage.Audio }
        assertTrue("got $audio audio frames", audio in 24..25)
        assertEquals(1, msgs.count { it === BenshiAudioMessage.End })
        // Audio after un-keying is dropped.
        r.writeTxAudio(ShortArray(480), 480)
        Thread.sleep(50)
        assertEquals(msgs.size, link.sentMessages().size)
    }

    @Test
    fun `cannot be keyed before the link is up`() {
        radio.setKeyed(true)
        radio.writeTxAudio(ShortArray(480), 480)
        connected()
        Thread.sleep(50)
        assertEquals(0, link.sentMessages().size)
    }

    @Test
    fun `the bridge is paced against real time while keyed`() {
        val r = connected()
        r.setKeyed(true)
        r.writeTxAudio(ShortArray(2_400), 2_400)
        assertEquals(2_400, r.txBufferedSamples())
        now += 25
        assertEquals(1_200, r.txBufferedSamples())
        now += 100
        assertEquals(0, r.txBufferedSamples())
    }

    @Test
    fun `received SBC audio reaches the listener at 48 kHz`() {
        connected()
        // Ten SBC "frames" of 128 samples at 32 kHz = 1280 samples = 1920 at 48 kHz.
        link.toPhone.write(BenshiAudioFrames.encode(BenshiAudioMessage.Audio(ByteArray(10))))
        link.toPhone.flush()
        waitFor { l.rxSamples.get() >= 1_918 }
        assertTrue(l.rxSamples.get() in 1_918..1_922)
    }

    @Test
    fun `closing while keyed un-keys the radio first`() {
        val r = connected()
        r.setKeyed(true)
        r.writeTxAudio(ShortArray(480), 480)
        r.close()
        waitFor { link.sentMessages().any { it === BenshiAudioMessage.End } }
    }

    @Test
    fun `a failed connection is reported`() {
        val failing = BenshiBtRadio(FakeLink(fail = true), FakeSbc())
        failing.open(l)
        assertTrue(l.down.await(2, TimeUnit.SECONDS))
        assertFalse(l.links.single())
        assertEquals("Could not connect to the radio", failing.lastReason)
    }

    @Test
    fun `the radio going away is reported`() {
        connected()
        link.close()
        assertTrue(l.down.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(true, false), l.links.toList())
    }
}
