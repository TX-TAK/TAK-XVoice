package com.atakmap.android.xv.presence

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.atakmap.android.cot.CotMapComponent
import com.atakmap.android.xv.radio.RadioCotStatus
import com.atakmap.coremap.cot.event.CotDetail
import com.atakmap.coremap.cot.event.CotEvent
import com.atakmap.coremap.cot.event.CotPoint
import com.atakmap.coremap.maps.time.CoordinatedTime

/**
 * Publishes the radio bridge's status (service, classifier, call sign / unit
 * ID, channel, PL tone, link state and, for a control-capable radio, the
 * radio's own settings) as a standalone `__xv_radio` CoT event so the team
 * and server tooling can see "this is a bridge to an RF radio".
 *
 * Distinct from [XvBridgeCotPublisher] (`__xv_bridge`), which is local mesh
 * bridge election; this one is dispatched to everything including the TAK
 * Server, because the point is visibility. Immediate on change, then every
 * [PERIOD_MS].
 */
class XvRadioCotPublisher(
    private val deviceUid: String,
    private val dispatch: (CotEvent) -> Unit = { CotMapComponent.getExternalDispatcher().dispatch(it) },
) {
    @Volatile private var status: RadioCotStatus? = null

    @Volatile private var started = false

    private val handler = Handler(Looper.getMainLooper())
    private val token = Any()
    private val tick = Runnable { publishAndReschedule() }

    fun start() {
        started = true
        schedule(IMMEDIATE_DELAY_MS)
    }

    fun stop() {
        started = false
        handler.removeCallbacksAndMessages(token)
    }

    /** Null means the bridge is off: nothing is published. */
    fun setStatus(s: RadioCotStatus?) {
        if (s == status) return
        status = s
        if (started) schedule(IMMEDIATE_DELAY_MS)
    }

    private fun schedule(delayMs: Long) {
        handler.removeCallbacksAndMessages(token)
        handler.postAtTime(tick, token, android.os.SystemClock.uptimeMillis() + delayMs)
    }

    @Synchronized
    private fun publishAndReschedule() {
        if (!started) return
        status?.let {
            try {
                dispatch(build(deviceUid, it))
            } catch (t: Throwable) {
                Log.w(TAG, "radio CoT dispatch failed", t)
            }
        }
        schedule(PERIOD_MS)
    }

    companion object {
        const val DETAIL_NAME = "__xv_radio"
        private const val TAG = "XvRadioCotPublisher"
        private const val IMMEDIATE_DELAY_MS = 500L
        private const val PERIOD_MS = 15_000L

        @VisibleForTesting
        internal fun build(
            deviceUid: String,
            status: RadioCotStatus,
        ): CotEvent {
            val event = CotEvent()
            // Derived UID so it never overwrites the operator's own marker.
            event.uid = "$deviceUid-xv-radio"
            event.type = "b-m-p-s-m"
            event.how = "m-g"
            val now = CoordinatedTime()
            event.time = now
            event.start = now
            event.stale = CoordinatedTime(now.milliseconds + 45_000L)
            event.setPoint(CotPoint.ZERO)
            val root = CotDetail("detail")
            val d = CotDetail(DETAIL_NAME)
            d.setAttribute("uid", deviceUid)
            status.toAttributes().forEach { (k, v) -> d.setAttribute(k, v) }
            root.addChild(d)
            event.detail = root
            return event
        }
    }
}
