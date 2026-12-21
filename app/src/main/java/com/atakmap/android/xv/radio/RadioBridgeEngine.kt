package com.atakmap.android.xv.radio

import com.atakmap.android.xv.audio.OpusDecoder
import com.atakmap.android.xv.audio.OpusEncoder

/**
 * The audio brain of the bridge, independent of Android: radio receive ->
 * software squelch -> Opus out (and a local monitor), and channel Opus in ->
 * keyer + keep-alive tone -> radio transmit. Pure so the timing rules are
 * unit-tested with a fake radio.
 *
 * A radio with [RadioCapability.PTT_CONTROL] (a Bluetooth handheld) is keyed
 * with [RadioInterface.setKeyed] for exactly the span the keep-alive tone
 * would cover, and gets no tone: the tone only exists to hold an
 * audio-triggered cable keyed.
 *
 * Threading: [onRxAudio] runs on the radio's receive thread; [submitTxOpus]
 * on the caller's thread; [tick] on one pump thread, every few milliseconds.
 * Squelch, keyer and link state are shared by the first and last, and are
 * guarded by one lock so "is the radio receiving" and "may we key" cannot
 * interleave.
 */
class RadioBridgeEngine(
    private val radio: RadioInterface,
    private val encoder: OpusEncoder,
    private val decoder: OpusDecoder,
    private val sink: Sink,
    private val txMode: TxMode,
    txTimeoutMs: Long,
    private val clock: () -> Long,
) : RadioInterface.Listener {
    interface Sink {
        /** Radio audio to play on this phone while the squelch is open. */
        fun monitor(pcm: ShortArray, n: Int)

        /** One Opus frame of radio audio for the channel; an empty array ends the transmission. */
        fun rxOpus(opus: ByteArray)

        fun link(link: BridgeLink, reason: String?)
    }

    private val frame = encoder.frameSamples
    private val hostPtt = RadioCapability.PTT_CONTROL in radio.capabilities
    private var pttAsserted = false
    private val stateLock = Any()
    private val keyer = Keyer(timeoutMs = txTimeoutMs)
    private val tone = KeepAliveTone()
    private val squelch = Squelch()
    private val rxDsp = RxConditioner()
    private val txDsp = TxConditioner()

    fun setLevels(
        rxPct: Int,
        txPct: Int,
        autoGain: Boolean,
        noiseReduction: Boolean,
    ) {
        rxDsp.levelPct = rxPct
        txDsp.levelPct = txPct
        rxDsp.autoGain = autoGain
        rxDsp.noiseReduction = noiseReduction
    }

    private val acc = ShortArray(frame)
    private var accN = 0

    @Volatile private var rxOpen = false

    @Volatile private var rxDeaf = false

    @Volatile private var radioUp = false

    private val txQueue = ArrayDeque<ShortArray>()
    private var txTalkerDone = false
    private var lastTxFrameMs: Long? = null
    private var lastLink: BridgeLink? = null

    override fun onLinkChanged(
        up: Boolean,
        reason: String?,
    ): Unit =
        synchronized(stateLock) {
            radioUp = up
            if (!up) {
                if (rxOpen) endRx()
                synchronized(txQueue) { txQueue.clear() }
                keyer.reset()
                pttAsserted = false
            }
            publish(reason)
        }

    // ---- Radio -> channel ----

    override fun onRxAudio(
        pcm: ShortArray,
        n: Int,
    ) {
        var i = 0
        while (i < n) {
            val take = minOf(n - i, frame - accN)
            System.arraycopy(pcm, i, acc, accN, take)
            accN += take
            i += take
            if (accN == frame) {
                accN = 0
                synchronized(stateLock) { rxFrame(acc) }
            }
        }
    }

    private fun rxFrame(f: ShortArray) {
        // Our own transmission (and the cable's hold time after it) is not received traffic.
        if (rxDeaf) {
            if (rxOpen) endRx()
            return
        }
        val open = squelch.update(levelDb(f, frame), clock())
        // Squelch judges the raw level; every frame is conditioned, quiet ones
        // too, so the noise reduction keeps learning the radio's hiss.
        val clean = f.copyOf()
        rxDsp.process(clean, frame, speech = open)
        if (open) {
            if (!rxOpen) {
                rxOpen = true
                rxDsp.reset()
                publish(null)
            }
            sink.monitor(clean, frame)
            sink.rxOpus(encoder.encode(clean.copyOf()))
        } else if (rxOpen) {
            endRx()
        }
    }

    private fun endRx() {
        rxOpen = false
        sink.rxOpus(ByteArray(0))
        publish(null)
    }

    // ---- Channel -> radio ----

    /** One Opus frame of channel audio to transmit; an empty array means the talker stopped. */
    fun submitTxOpus(opus: ByteArray) {
        if (txMode == TxMode.OFF) return
        if (opus.isEmpty()) {
            synchronized(txQueue) { txTalkerDone = true }
            return
        }
        val pcm =
            try {
                decoder.decode(opus)
            } catch (_: Throwable) {
                return
            }
        if (pcm.size < frame) return
        synchronized(txQueue) {
            txTalkerDone = false
            lastTxFrameMs = clock()
            for (off in 0 until pcm.size / frame) {
                if (txQueue.size >= MAX_QUEUED_FRAMES) txQueue.removeFirst()
                txQueue.addLast(pcm.copyOfRange(off * frame, off * frame + frame))
            }
        }
    }

    /** Advance the keyer and feed the radio. Call every few milliseconds from one thread. */
    fun tick(): Unit = synchronized(stateLock) {
        if (!radioUp) return
        val now = clock()
        var queued = false
        var talking = false
        synchronized(txQueue) {
            queued = txQueue.isNotEmpty()
            talking = lastTxFrameMs?.let { now - it < TALKER_GAP_MS } == true
        }
        val busy = rxOpen
        val out = keyer.step(now, wantTx = queued, canKey = !busy, talking = talking)
        rxDeaf = out.rxDeaf
        if (out.timedOut || (keyer.state == Keyer.State.IDLE && queued && busy)) {
            // Cut by the time limit, or the channel is busy so this speech cannot go out: do not send it late.
            synchronized(txQueue) { txQueue.clear() }
        }
        if (hostPtt && out.toneOn != pttAsserted) {
            // Key before the first frame goes out; un-key as soon as the tail ends.
            pttAsserted = out.toneOn
            radio.setKeyed(pttAsserted)
        }
        if (out.toneOn || out.speechOpen) pump(out)
        publish(null)
    }

    private fun pump(out: Keyer.Output) {
        val buffered = radio.txBufferedSamples()
        var frames = if (buffered < 0) 1 else ((TARGET_BUFFER_SAMPLES - buffered) / frame).coerceIn(0, MAX_FRAMES_PER_TICK)
        while (frames-- > 0) {
            val f = ShortArray(frame)
            if (out.speechOpen) {
                val speech = synchronized(txQueue) { txQueue.removeFirstOrNull() }
                if (speech != null) {
                    txDsp.process(speech, frame)
                    System.arraycopy(speech, 0, f, 0, frame)
                }
            }
            if (out.toneOn && !hostPtt) tone.mixInto(f, frame)
            radio.writeTxAudio(f, frame)
        }
    }

    private fun publish(reason: String?) {
        val link =
            when {
                !radioUp -> BridgeLink.NO_RADIO
                keyer.state != Keyer.State.IDLE -> BridgeLink.TX
                rxOpen -> BridgeLink.RX
                else -> BridgeLink.READY
            }
        if (link != lastLink) {
            lastLink = link
            sink.link(link, reason)
        }
    }

    companion object {
        private const val MAX_QUEUED_FRAMES = 300 // 3 s
        private const val TARGET_BUFFER_SAMPLES = 2400 // 50 ms ahead of the device
        private const val MAX_FRAMES_PER_TICK = 8

        // Silence from the channel this long counts as the talker letting go.
        private const val TALKER_GAP_MS = 600L
    }
}
