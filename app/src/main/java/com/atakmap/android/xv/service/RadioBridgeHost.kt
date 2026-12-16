package com.atakmap.android.xv.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.atakmap.android.xv.audio.ConcentusOpusDecoder
import com.atakmap.android.xv.audio.ConcentusOpusEncoder
import com.atakmap.android.xv.radio.BridgeLink
import com.atakmap.android.xv.radio.RadioBridgeConfig
import com.atakmap.android.xv.radio.RadioBridgeEngine
import com.atakmap.android.xv.radio.TxConditioner
import com.atakmap.android.xv.radio.TxMode
import com.atakmap.android.xv.radio.usb.UsbAudioCable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the radio bridge in the voice service process: owns the USB cable (USB
 * permission is per package, so this cannot live in ATAK's process), the
 * audio engine and its pump thread. Radio audio reaches the plugin as Opus
 * through [onRxOpus]; channel audio comes back through [submitTxOpus].
 */
class RadioBridgeHost(
    private val context: Context,
    private val monitor: (ShortArray, Int) -> Unit,
    private val onRxOpus: (ByteArray) -> Unit,
    private val onLink: (BridgeLink, String?) -> Unit,
) {
    private var cable: UsbAudioCable? = null
    private var engine: RadioBridgeEngine? = null
    private var pump: Thread? = null

    // One token per run, so a pump from an earlier start cannot be revived by the next one.
    private var running = AtomicBoolean(false)

    @Volatile private var rxPct = RadioBridgeConfig.DEFAULT_RX_LEVEL_PCT

    @Volatile private var txPct = TxConditioner.DEFAULT_LEVEL_PCT

    @Volatile private var agc = true

    @Volatile private var nr = true

    /** Levels and audio processing; kept so a later start uses them too. */
    fun setLevels(
        rx: Int,
        tx: Int,
        autoGain: Boolean,
        noiseReduction: Boolean,
    ) {
        rxPct = RadioBridgeConfig.clampLevel(rx)
        txPct = RadioBridgeConfig.clampLevel(tx)
        agc = autoGain
        nr = noiseReduction
        engine?.setLevels(rxPct, txPct, agc, nr)
    }

    @Synchronized
    fun start(
        txMode: TxMode,
        txTimeoutMs: Long,
    ) {
        stop()
        val c = UsbAudioCable(context)
        val sink =
            object : RadioBridgeEngine.Sink {
                override fun monitor(
                    pcm: ShortArray,
                    n: Int,
                ) = this@RadioBridgeHost.monitor(pcm, n)

                override fun rxOpus(opus: ByteArray) = onRxOpus(opus)

                override fun link(
                    link: BridgeLink,
                    reason: String?,
                ) = onLink(link, reason)
            }
        val e =
            RadioBridgeEngine(
                radio = c,
                encoder = ConcentusOpusEncoder(),
                decoder = ConcentusOpusDecoder(),
                sink = sink,
                txMode = txMode,
                txTimeoutMs = txTimeoutMs,
                clock = { SystemClock.elapsedRealtime() },
            )
        e.setLevels(rxPct, txPct, agc, nr)
        cable = c
        engine = e
        val run = AtomicBoolean(true)
        running = run
        pump =
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                while (run.get()) {
                    try {
                        e.tick()
                    } catch (t: Throwable) {
                        Log.w(TAG, "tick threw", t)
                    }
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }, "xv-radio-pump").also { it.start() }
        if (!c.open(e)) e.onLinkChanged(false, c.lastReason)
    }

    @Synchronized
    fun stop() {
        running.set(false)
        pump?.let {
            it.interrupt()
            try {
                it.join(PUMP_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        pump = null
        cable?.close()
        cable = null
        engine = null
    }

    fun submitTxOpus(opus: ByteArray) {
        engine?.submitTxOpus(opus)
    }

    private companion object {
        const val TAG = "XvRadioBridgeHost"
        const val TICK_MS = 5L
        const val PUMP_JOIN_MS = 500L
    }
}
