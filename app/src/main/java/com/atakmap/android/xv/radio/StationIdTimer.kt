package com.atakmap.android.xv.radio

/**
 * Tracks when a station identification is due for a service that requires one
 * (for example every N minutes during a transmission and at its end).
 *
 * The bridge asks [idDue] while keyed; after sending an ID it calls [markIdSent].
 */
class StationIdTimer(private val intervalMs: Long?) {
    private var lastIdAt = 0L
    private var txSinceId = false

    /** Note that a transmission started or continued at [nowMs]. */
    fun onTransmit(nowMs: Long) {
        if (!txSinceId) {
            txSinceId = true
            if (lastIdAt == 0L) lastIdAt = nowMs
        }
    }

    /** An ID is due mid-transmission (interval elapsed since the last ID or first transmission). */
    fun idDue(nowMs: Long): Boolean {
        val interval = intervalMs ?: return false
        return txSinceId && nowMs - lastIdAt >= interval
    }

    /** An ID is due now that a transmission has ended (anything sent since the last ID). */
    fun endIdDue(): Boolean = intervalMs != null && txSinceId

    fun markIdSent(nowMs: Long) {
        lastIdAt = nowMs
        txSinceId = false
    }
}
