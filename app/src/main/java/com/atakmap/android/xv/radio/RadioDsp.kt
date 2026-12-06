package com.atakmap.android.xv.radio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One second-order filter section (RBJ cookbook), state carried across frames. */
class Biquad private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    fun process(
        pcm: ShortArray,
        n: Int,
    ) {
        for (i in 0 until n) {
            val x = pcm[i].toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            pcm[i] = y.toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    companion object {
        fun highPass(
            sampleRate: Int,
            hz: Double,
        ): Biquad = make(sampleRate, hz, high = true)

        fun lowPass(
            sampleRate: Int,
            hz: Double,
        ): Biquad = make(sampleRate, hz, high = false)

        private fun make(
            sampleRate: Int,
            hz: Double,
            high: Boolean,
        ): Biquad {
            val w = 2 * PI * hz / sampleRate
            val alpha = sin(w) / (2 * 0.7071)
            val c = cos(w)
            val a0 = 1 + alpha
            val (b0, b1, b2) =
                if (high) {
                    Triple((1 + c) / 2, -(1 + c), (1 + c) / 2)
                } else {
                    Triple((1 - c) / 2, 1 - c, (1 - c) / 2)
                }
            return Biquad(b0 / a0, b1 / a0, b2 / a0, -2 * c / a0, (1 - alpha) / a0)
        }
    }
}

/**
 * Conditions radio receive audio for people to talk over: drops rumble and
 * sub-audible tone leakage (high-pass 300 Hz), trims hiss (low-pass 3.4 kHz),
 * and levels the voice so a weak and a strong station come out about equally
 * loud. [levelPct] is the operator's overall RX level on top of that.
 * [noiseReduction] and [autoGain] can each be switched off.
 */
class RxConditioner(sampleRate: Int = 48_000) {
    private val hp = Biquad.highPass(sampleRate, 300.0)
    private val lp = Biquad.lowPass(sampleRate, 3_400.0)
    private val denoiser = SpectralDenoiser()
    private var gain = 1.0

    @Volatile var levelPct = 100

    @Volatile var noiseReduction = true

    @Volatile var autoGain = true

    /** Start of a new transmission: forget the previous station's level. */
    fun reset() {
        gain = 1.0
    }

    /**
     * Condition one frame in place. Call it for every frame, also while the
     * squelch is closed ([speech] false): that is how the noise floor is
     * learned. The level follows only while [speech] is true.
     */
    fun process(
        pcm: ShortArray,
        n: Int,
        speech: Boolean = true,
    ) {
        if (n <= 0) return
        hp.process(pcm, n)
        lp.process(pcm, n)
        if (noiseReduction) denoiser.process(pcm, n)
        if (!speech) return
        if (!autoGain) {
            val g = levelPct / 100.0
            for (i in 0 until n) pcm[i] = softClip(pcm[i] * g)
            return
        }
        var sum = 0.0
        for (i in 0 until n) sum += pcm[i].toDouble() * pcm[i]
        val rms = sqrt(sum / n)
        // Only chase voice-level signal; hold the gain through near-silence.
        if (rms > QUIET_RMS) {
            val want = (TARGET_RMS / rms).coerceIn(MIN_GAIN, MAX_GAIN)
            gain = if (want < gain) gain + (want - gain) * ATTACK else gain + (want - gain) * RELEASE
        }
        val g = gain * levelPct / 100.0
        for (i in 0 until n) {
            pcm[i] = softClip(pcm[i] * g)
        }
    }

    companion object {
        private const val TARGET_RMS = 3_000.0 // about -20 dBFS
        private const val QUIET_RMS = 100.0
        private const val MIN_GAIN = 0.5
        private const val MAX_GAIN = 6.0
        private const val ATTACK = 0.5
        private const val RELEASE = 0.03

        internal fun softClip(v: Double): Short {
            val limit = 30_000.0
            val a = Math.abs(v)
            val out = if (a <= limit) a else limit + (32_767.0 - limit) * Math.tanh((a - limit) / (32_767.0 - limit))
            return (if (v < 0) -out else out).toInt().toShort()
        }
    }
}

/** Takes the rumble out of channel speech before it goes to the radio, then sets the drive level. */
class TxConditioner(sampleRate: Int = 48_000) {
    private val hp = Biquad.highPass(sampleRate, 300.0)

    @Volatile var levelPct = DEFAULT_LEVEL_PCT

    fun process(
        pcm: ShortArray,
        n: Int,
    ) {
        hp.process(pcm, n)
        val g = levelPct / 100.0
        for (i in 0 until n) pcm[i] = RxConditioner.softClip(pcm[i] * g)
    }

    companion object {
        const val DEFAULT_LEVEL_PCT = 65
    }
}
