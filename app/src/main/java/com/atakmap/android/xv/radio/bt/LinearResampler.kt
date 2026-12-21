package com.atakmap.android.xv.radio.bt

/**
 * Streaming linear-interpolation rate converter, used between the bridge's
 * 48 kHz and the radio's 32 kHz. Voice is band-limited to about 3.4 kHz by
 * the bridge DSP, so linear interpolation (with [smoothDown] averaging
 * neighbours on the way down) is adequate for a first version; a polyphase
 * filter can replace it without changing callers. State carries across
 * calls so blocks join without clicks.
 */
class LinearResampler(
    private val inRate: Int,
    private val outRate: Int,
) {
    private val step = inRate.toDouble() / outRate
    private val smoothDown = outRate < inRate

    // Position of the next output, in input samples, measured from [prev].
    private var pos = 1.0
    private var prev = 0
    private var raw0 = 0
    private var raw1 = 0

    /** Converts [n] samples of [inp] and returns what is ready at the output rate. */
    fun process(
        inp: ShortArray,
        n: Int = inp.size,
    ): ShortArray {
        val out = ShortArray((n * outRate.toLong() / inRate + 2).toInt())
        var o = 0
        for (i in 0 until n) {
            val raw = inp[i].toInt()
            // On the way down, a 1-2-1 average (one sample of delay) takes the edge off content above the new Nyquist.
            val x = if (smoothDown) (raw0 + 2 * raw1 + raw) / 4 else raw
            raw0 = raw1
            raw1 = raw
            while (pos <= 1.0) {
                out[o++] = lerp(prev, x, pos)
                pos += step
            }
            prev = x
            pos -= 1.0
        }
        return out.copyOf(o)
    }

    private fun lerp(
        a: Int,
        b: Int,
        t: Double,
    ): Short = (a + (b - a) * t).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    fun reset() {
        pos = 1.0
        prev = 0
        raw0 = 0
        raw1 = 0
    }
}
