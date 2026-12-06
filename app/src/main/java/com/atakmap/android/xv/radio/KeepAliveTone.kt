package com.atakmap.android.xv.radio

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Phase-continuous high-pitched tone mixed under the whole transmission to
 * hold an audio-triggered PTT cable keyed. Above the radio's microphone
 * passband, so nothing is audible on air.
 */
class KeepAliveTone(
    private val sampleRate: Int = 48_000,
    private val hz: Double = DEFAULT_HZ,
    /** Peak level, 0..1 of full scale. The cable keys from about 0.02; 0.06 leaves 3x margin. */
    private val level: Double = DEFAULT_LEVEL,
) {
    private var phase = 0.0
    private val step = 2.0 * PI * hz / sampleRate

    /** Adds the tone to the first [n] samples of [pcm] (clipping safely). */
    fun mixInto(pcm: ShortArray, n: Int = pcm.size) {
        val amp = level * Short.MAX_VALUE
        for (i in 0 until n) {
            val v = pcm[i] + (amp * sin(phase)).roundToInt()
            pcm[i] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            phase += step
            if (phase > 2.0 * PI) phase -= 2.0 * PI
        }
    }

    /** Fills [n] samples with the tone alone. */
    fun fill(pcm: ShortArray, n: Int = pcm.size) {
        java.util.Arrays.fill(pcm, 0, n, 0.toShort())
        mixInto(pcm, n)
    }

    companion object {
        const val DEFAULT_HZ = 18_000.0
        const val DEFAULT_LEVEL = 0.06
    }
}
