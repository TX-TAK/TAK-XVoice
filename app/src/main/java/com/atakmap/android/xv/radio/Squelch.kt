package com.atakmap.android.xv.radio

import kotlin.math.log10
import kotlin.math.sqrt

/** RMS level of the first [n] samples in dBFS (-120 for silence). */
fun levelDb(pcm: ShortArray, n: Int = pcm.size): Double {
    if (n <= 0) return -120.0
    var sum = 0.0
    for (i in 0 until n) sum += pcm[i].toDouble() * pcm[i]
    val rms = sqrt(sum / n) / 32768.0
    return if (rms <= 1e-6) -120.0 else 20.0 * log10(rms)
}

/**
 * Software squelch for a radio with no carrier-detect line.
 *
 * Opens when the level rises [marginDb] above a tracked noise floor (but never
 * below [minOpenDb]), and closes after [hangMs] below that. The floor follows
 * the quiet level while closed, so a different radio or volume setting still
 * works. Spike measurements: floor about -68 dBFS, traffic -25 to -45 dBFS.
 */
class Squelch(
    private val marginDb: Double = 17.0,
    private val minOpenDb: Double = -60.0,
    private val hangMs: Long = 400,
) {
    var isOpen: Boolean = false
        private set

    /** Current tracked noise floor in dBFS. */
    var floorDb: Double = -68.0
        private set

    private var seeded = false
    private var lastLoud = 0L

    /** Feed one frame's level; returns whether the squelch is open for that frame. */
    fun update(levelDb: Double, nowMs: Long): Boolean {
        if (!seeded) {
            floorDb = levelDb.coerceAtMost(minOpenDb - 1.0)
            seeded = true
        }
        val threshold = maxOf(minOpenDb, floorDb + marginDb)
        if (levelDb > threshold) {
            lastLoud = nowMs
            isOpen = true
        } else if (isOpen && nowMs - lastLoud > hangMs) {
            isOpen = false
        }
        if (!isOpen) {
            // Follow the floor down quickly, up slowly, so a hiss that creeps up is learned
            // but a short burst of traffic is not mistaken for noise.
            floorDb += (levelDb - floorDb) * if (levelDb < floorDb) 0.2 else 0.01
        }
        return isOpen
    }

    fun reset() {
        isOpen = false
        seeded = false
    }
}
