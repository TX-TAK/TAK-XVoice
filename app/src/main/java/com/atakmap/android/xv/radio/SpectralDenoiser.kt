package com.atakmap.android.xv.radio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Basic noise reduction for radio receive audio: frame-by-frame spectral
 * subtraction (512-point FFT, 50% overlap) against a noise floor tracked per
 * frequency bin. Feed it every frame, including the quiet ones between
 * transmissions: that is when it learns the radio's hiss. Adds about 10 ms.
 */
class SpectralDenoiser {
    private val window = DoubleArray(N) { sin(PI * (it + 0.5) / N) } // sqrt-Hann
    private val cosT = DoubleArray(N / 2) { cos(2 * PI * it / N) }
    private val sinT = DoubleArray(N / 2) { -sin(2 * PI * it / N) }

    private val hist = DoubleArray(N)
    private val outAcc = DoubleArray(N)
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val noise = DoubleArray(BINS)
    private val power = DoubleArray(BINS)
    private var hops = 0
    private val gainPrev = DoubleArray(BINS) { 1.0 }

    private val pend = ShortArray(HOP)
    private var pendN = 0
    private val ready = ShortArray(RING)
    private var readHead = 0
    private var readCount = HOP // primed with silence so output keeps pace with input

    /** Denoise [n] samples in place. */
    fun process(
        pcm: ShortArray,
        n: Int,
    ) {
        for (i in 0 until n) {
            pend[pendN++] = pcm[i]
            if (pendN == HOP) {
                pendN = 0
                hop()
            }
            pcm[i] = if (readCount > 0) pop() else 0
        }
    }

    private fun pop(): Short {
        val v = ready[readHead]
        readHead = (readHead + 1) % RING
        readCount--
        return v
    }

    private fun push(v: Short) {
        ready[(readHead + readCount) % RING] = v
        readCount++
    }

    private fun hop() {
        System.arraycopy(hist, HOP, hist, 0, N - HOP)
        for (i in 0 until HOP) hist[N - HOP + i] = pend[i].toDouble()
        for (i in 0 until N) {
            re[i] = hist[i] * window[i]
            im[i] = 0.0
        }
        fft(inverse = false)
        var total = 0.0
        var floor = 0.0
        for (k in 0 until BINS) {
            power[k] = re[k] * re[k] + im[k] * im[k]
            total += power[k]
            floor += noise[k]
        }
        // The noise floor is the average of frames that look like noise only (the
        // first few are assumed to be); during speech it is held, creeping up
        // very slowly so a genuinely louder background is eventually followed.
        val noiseOnly = hops < WARMUP_HOPS || total < QUIET_RATIO * floor
        val rate = if (hops < WARMUP_HOPS) 1.0 / (hops + 1) else AVERAGE
        hops++
        for (k in 0 until BINS) {
            val p = power[k]
            noise[k] = if (noiseOnly) noise[k] + rate * (p - noise[k]) else noise[k] * CREEP
            val want = if (p <= 1e-9) FLOOR else max(FLOOR, 1.0 - OVERSUB * noise[k] / p)
            val g = 0.5 * gainPrev[k] + 0.5 * want // smoothed, to avoid warbling
            gainPrev[k] = g
            re[k] *= g
            im[k] *= g
            if (k in 1 until N / 2) {
                re[N - k] = re[k]
                im[N - k] = -im[k]
            }
        }
        fft(inverse = true)
        for (i in 0 until N) outAcc[i] += re[i] * window[i] / N
        for (i in 0 until HOP) push(outAcc[i].toInt().coerceIn(-32768, 32767).toShort())
        System.arraycopy(outAcc, HOP, outAcc, 0, N - HOP)
        for (i in N - HOP until N) outAcc[i] = 0.0
    }

    // In-place radix-2 FFT of (re, im).
    private fun fft(inverse: Boolean) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val step = N / len
            for (start in 0 until N step len) {
                for (k in 0 until len / 2) {
                    val wr = cosT[k * step]
                    val wi = if (inverse) -sinT[k * step] else sinT[k * step]
                    val a = start + k
                    val b = a + len / 2
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
            }
            len = len shl 1
        }
    }

    companion object {
        private const val N = 512
        private const val HOP = N / 2
        private const val BINS = N / 2 + 1
        private const val RING = 8192
        private const val WARMUP_HOPS = 8
        private const val QUIET_RATIO = 2.5 // a frame this much above the floor is speech, not noise
        private const val AVERAGE = 0.05
        private const val CREEP = 1.0005 // per hop while held (about 10% per second)
        private const val OVERSUB = 1.6
        private const val FLOOR = 0.12 // about -18 dB: never fully silent, which sounds unnatural
    }
}
