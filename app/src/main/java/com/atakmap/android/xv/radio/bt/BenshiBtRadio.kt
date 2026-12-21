package com.atakmap.android.xv.radio.bt

import com.atakmap.android.xv.radio.RadioCapability
import com.atakmap.android.xv.radio.RadioInterface
import com.atakmap.android.xv.radio.RadioInterfaceKind
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A Benshi-family Bluetooth handheld (BTECH UV-PRO, possibly the UV-50PRO
 * mobile) as a [RadioInterface], over the radio's own Bluetooth audio
 * channel rather than any Android audio route.
 *
 * Scope is deliberately narrow: receive audio, transmit audio and PTT. The
 * radio's channels, tones and settings stay with BTECH's own app; this
 * class sends nothing but audio frames and the end-of-transmission marker,
 * so it cannot reprogram the radio.
 *
 * Safety: the radio only transmits while XV sends it audio frames, and this
 * class only sends them between [setKeyed] true and false. Audio written
 * while un-keyed is dropped, so nothing but bridge traffic can key the radio.
 * Phone audio never reaches it either, because Android does not route
 * system sound to this socket.
 *
 * Threads: a reader thread decodes received audio and calls the listener; a
 * writer thread drains a bounded queue to the socket so the bridge's pump
 * thread never blocks on Bluetooth.
 */
class BenshiBtRadio(
    private val link: BtRadioLink,
    private val sbc: SbcCodec,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : RadioInterface {
    override val kind = RadioInterfaceKind.BLUETOOTH_HT
    override val capabilities =
        setOf(RadioCapability.AUDIO_RX, RadioCapability.AUDIO_TX, RadioCapability.PTT_CONTROL)

    private val lock = Any()

    @Volatile private var listener: RadioInterface.Listener? = null

    @Volatile private var out: OutputStream? = null

    @Volatile private var generation = 0

    @Volatile private var keyed = false

    private val txQueue = LinkedBlockingQueue<ByteArray>(TX_QUEUE_FRAMES)
    private val down = LinearResampler(BRIDGE_RATE, SbcCodec.SAMPLE_RATE)
    private val up = LinearResampler(SbcCodec.SAMPLE_RATE, BRIDGE_RATE)
    private val txPcm = ShortArray(sbc.frameSamples)
    private var txPcmN = 0

    // Pacing: 48 kHz samples handed to the radio since keying, against the clock.
    private var keyedAtMs = 0L
    private var txSamples = 0L

    /** Why the last connection attempt or link failed, for the operator-facing status. */
    @Volatile var lastReason: String? = null
        private set

    /** Starts connecting in the background; link state arrives through [RadioInterface.Listener.onLinkChanged]. */
    override fun open(listener: RadioInterface.Listener): Boolean {
        val gen: Int
        synchronized(lock) {
            if (this.listener != null) return true
            this.listener = listener
            gen = ++generation
        }
        Thread({ run(gen, listener) }, "xv-bt-radio").start()
        return true
    }

    private fun run(
        gen: Int,
        l: RadioInterface.Listener,
    ) {
        val streams =
            try {
                link.connect()
            } catch (e: IOException) {
                if (generation == gen) {
                    lastReason = "Could not connect to the radio"
                    l.onLinkChanged(false, lastReason)
                }
                return
            }
        if (generation != gen) {
            link.close()
            return
        }
        out = streams.output
        val writer = Thread({ writeLoop(gen, streams.output) }, "xv-bt-radio-tx").also { it.start() }
        lastReason = null
        l.onLinkChanged(true, null)
        val decoder = BenshiAudioFrames.Decoder()
        val buf = ByteArray(READ_BYTES)
        try {
            while (generation == gen) {
                val n = streams.input.read(buf)
                if (n < 0) break
                decoder.feed(buf, 0, n) { msg -> onMessage(msg, l) }
            }
        } catch (_: IOException) {
            // Socket closed or radio gone; reported below.
        }
        writer.interrupt()
        if (generation == gen) {
            synchronized(lock) {
                keyed = false
                out = null
            }
            lastReason = "Radio disconnected"
            l.onLinkChanged(false, lastReason)
        }
    }

    private fun onMessage(
        msg: BenshiAudioMessage,
        l: RadioInterface.Listener,
    ) {
        if (msg !is BenshiAudioMessage.Audio) return
        sbc.decode(msg.sbc) { pcm, n ->
            val pcm48 = up.process(pcm, n)
            if (pcm48.isNotEmpty()) l.onRxAudio(pcm48, pcm48.size)
        }
    }

    private fun writeLoop(
        gen: Int,
        os: OutputStream,
    ) {
        try {
            while (generation == gen) {
                val frame = txQueue.poll(WRITER_POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                os.write(frame)
                os.flush()
            }
        } catch (_: InterruptedException) {
            // closing
        } catch (_: IOException) {
            link.close() // the reader sees the failure and reports it
        }
    }

    override fun setKeyed(keyed: Boolean) {
        synchronized(lock) {
            if (keyed == this.keyed) return
            if (keyed && out == null) return // no link: refuse to arm
            this.keyed = keyed
            if (keyed) {
                keyedAtMs = clock()
                txSamples = 0
                txPcmN = 0
                down.reset()
            } else {
                // Audio already queued finishes (the engine's tail is silence), then the radio un-keys.
                txPcmN = 0
                enqueue(BenshiAudioFrames.encode(BenshiAudioMessage.End))
            }
        }
    }

    override fun writeTxAudio(
        pcm: ShortArray,
        n: Int,
    ) {
        synchronized(lock) {
            if (!keyed || out == null || n <= 0) return // never transmit unless the bridge keyed us
            txSamples += n
            val pcm32 = down.process(pcm, n)
            var i = 0
            while (i < pcm32.size) {
                val take = minOf(pcm32.size - i, txPcm.size - txPcmN)
                System.arraycopy(pcm32, i, txPcm, txPcmN, take)
                txPcmN += take
                i += take
                if (txPcmN == txPcm.size) {
                    txPcmN = 0
                    enqueue(BenshiAudioFrames.encode(BenshiAudioMessage.Audio(sbc.encode(txPcm.copyOf()))))
                }
            }
        }
    }

    /** Never blocks: if Bluetooth has fallen behind, the oldest queued frame makes room. Call with [lock] held. */
    private fun enqueue(frame: ByteArray) {
        while (!txQueue.offer(frame)) txQueue.poll()
    }

    /** 48 kHz samples written since keying that real time has not yet consumed; keeps the bridge just ahead of the radio. */
    override fun txBufferedSamples(): Int {
        synchronized(lock) {
            if (out == null) return -1
            if (!keyed) return 0
            val played = (clock() - keyedAtMs) * BRIDGE_RATE / 1000
            return (txSamples - played).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (listener == null) return
            listener = null
            if (keyed) setKeyed(false) // queues the end-of-transmission marker
        }
        // Give the writer a moment to send the un-key before the socket goes, in case the radio does not un-key on disconnect.
        val deadline = System.nanoTime() + CLOSE_DRAIN_MS * 1_000_000
        while (txQueue.isNotEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        synchronized(lock) {
            generation++
            out = null
            txQueue.clear()
        }
        link.close()
        sbc.close()
    }

    companion object {
        private const val BRIDGE_RATE = 48_000
        private const val READ_BYTES = 1024
        private const val TX_QUEUE_FRAMES = 64 // 256 ms of 4 ms SBC frames
        private const val WRITER_POLL_MS = 50L
        private const val CLOSE_DRAIN_MS = 200L
    }
}
