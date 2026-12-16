package com.atakmap.android.xv.transport

import android.util.Log
import com.atakmap.android.xv.radio.BridgeContainment
import com.atakmap.android.xv.radio.BridgeMeta
import com.atakmap.android.xv.transport.mumble.MumbleSession
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import mumble.MumbleProto

/**
 * The radio bridge's own Mumble session (`<callsign>---<id>B1`). It is not a
 * voice slot: it joins the configured radio channel, publishes the bridge
 * identity in its user comment, carries radio RX audio into the channel and
 * hands channel talk back to the radio. The server decides who may be in that
 * channel (ACLs); here we only stay in place and rejoin quietly if moved.
 */
class RadioBridgeMumble(
    private val host: String,
    private val port: Int,
    private val takServerHost: String,
    private val suffix: String,
    private val vxCompat: VxCompat,
    private val deviceUid: String?,
    private val radioChannel: () -> String,
    private val meta: () -> BridgeMeta,
    /** Channel talk for the radio; an empty array means the talker finished. */
    private val onChannelAudio: (ByteArray) -> Unit,
    /** Verdict or connection changed. */
    private val onState: (BridgeContainment.Verdict) -> Unit,
    /** Our own session id changed (0 = none); lets the voice slots skip our audio. */
    private val onSessionId: (Int) -> Unit,
) {
    @Volatile private var running = false

    @Volatile private var session: MumbleSession? = null

    @Volatile private var connected = false

    @Volatile private var verdict = BridgeContainment.Verdict.OFFLINE

    private val channelBySession = ConcurrentHashMap<Int, Int>()
    private val rejoin = BridgeContainment.Rejoin()
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "xv-radio-bridge-mumble") }
    private var attempt = 0

    // One talker at a time into the radio: frames of two speakers cannot share a decoder.
    private var activeTalker = 0L
    private var lastTalkerFrameMs = 0L

    val currentVerdict: BridgeContainment.Verdict get() = verdict

    /** Our Mumble session id while connected, else 0. */
    val sessionId: Int get() = session?.takeIf { connected }?.ourSessionId() ?: 0

    fun start() {
        if (running) return
        running = true
        attempt = 0
        exec.execute { open() }
    }

    fun stop() {
        running = false
        exec.execute { closeSession("stopped") }
    }

    /** Settings changed: republish the comment and re-check the channel. */
    fun refresh() {
        exec.execute {
            session?.takeIf { connected }?.setComment(meta().toComment())
            evaluate()
        }
    }

    /** Radio heard something: send it to the channel (empty = the transmission ended). */
    fun sendRadioAudio(opus: ByteArray) {
        val s = session ?: return
        if (!connected || !BridgeContainment.allowRadioToChannel(verdict)) return
        s.sendVoice(opus, target = 0, terminator = opus.isEmpty())
    }

    private fun open() {
        if (!running || session != null) return
        channelBySession.clear()
        val s =
            MumbleSession(
                host = host,
                port = port,
                listener = Bridge(),
                takServerHost = takServerHost,
                slotSuffix = suffix,
                vxCompat = vxCompat,
                deviceUid = deviceUid,
            )
        s.setComment(meta().toComment())
        session = s
        Log.i(TAG, "bridge session connecting suffix=$suffix")
        s.connect()
    }

    private fun closeSession(why: String) {
        val s = session ?: return
        session = null
        connected = false
        Log.i(TAG, "bridge session closing: $why")
        try {
            if (running.not()) s.sendVoice(ByteArray(0), target = 0, terminator = true)
        } catch (_: Throwable) {
        }
        try {
            s.disconnect()
        } catch (t: Throwable) {
            Log.w(TAG, "bridge disconnect threw", t)
        }
        onSessionId(0)
        publish(BridgeContainment.Verdict.OFFLINE)
    }

    private fun scheduleReconnect() {
        if (!running) return
        attempt++
        val delay = minOf(30L, 2L shl minOf(attempt, 4))
        Log.i(TAG, "bridge session reconnect in ${delay}s (attempt $attempt)")
        exec.schedule({
            if (running && session == null) open()
        }, delay, TimeUnit.SECONDS)
    }

    private fun publish(v: BridgeContainment.Verdict) {
        if (v == verdict) return
        verdict = v
        try {
            onState(v)
        } catch (t: Throwable) {
            Log.w(TAG, "onState threw", t)
        }
    }

    // Where we are against where we should be; rejoin quietly if out of place.
    private fun evaluate() {
        val s = session
        val radioId = s?.channelIdByName(radioChannel())
        val ours = s?.ourSessionId() ?: 0
        val here = if (ours != 0) channelBySession[ours] else null
        val v = BridgeContainment.verdict(BridgeContainment.State(connected && s != null, radioId, here))
        if (s != null && radioId != null && rejoin.shouldRejoin(v, System.currentTimeMillis())) {
            Log.i(TAG, "bridge out of radio channel (in $here) — rejoining id=$radioId")
            s.joinChannel(radioId)
        }
        publish(v)
    }

    private inner class Bridge : MumbleSession.Listener {
        override fun onConnected(welcomeText: String?) {
            exec.execute {
                connected = true
                attempt = 0
                val s = session ?: return@execute
                s.setComment(meta().toComment())
                onSessionId(s.ourSessionId())
                evaluate()
            }
        }

        override fun onChannel(channel: MumbleProto.ChannelState) {
            exec.execute { if (connected) evaluate() }
        }

        override fun onChannelRemove(channelId: Int) {
            exec.execute { if (connected) evaluate() }
        }

        override fun onUser(user: MumbleProto.UserState) {
            val known = channelBySession.containsKey(user.session)
            if (user.hasChannelId()) {
                channelBySession[user.session] = user.channelId
            } else if (!known) {
                channelBySession[user.session] = 0
            }
            exec.execute { if (connected) evaluate() }
        }

        override fun onUserRemove(remove: MumbleProto.UserRemove) {
            channelBySession.remove(remove.session)
        }

        override fun onTextMessage(msg: MumbleProto.TextMessage) {}

        override fun onReject(reject: MumbleProto.Reject) {
            Log.w(TAG, "bridge session rejected: ${reject.reason}")
        }

        override fun onPermissionDenied(denied: MumbleProto.PermissionDenied) {
            Log.w(TAG, "bridge permission denied: ${denied.reason}")
        }

        override fun onDisconnected(reason: String?) {
            exec.execute {
                Log.i(TAG, "bridge session disconnected: $reason")
                closeSession("disconnected")
                scheduleReconnect()
            }
        }

        override fun onError(t: Throwable) {
            Log.w(TAG, "bridge session error", t)
        }

        override fun onVoice(
            speakerSession: Long,
            sequence: Long,
            opusPayload: ByteArray,
            target: Int,
        ) {
            val s = session ?: return
            if (speakerSession == s.ourSessionId().toLong()) return
            if (!BridgeContainment.allowChannelToRadio(verdict, target)) return
            // The verdict is recomputed off this thread; a move takes effect on the very next frame.
            val radioId = s.channelIdByName(radioChannel())
            if (radioId == null || channelBySession[s.ourSessionId()] != radioId) return
            val now = System.currentTimeMillis()
            if (activeTalker != 0L && activeTalker != speakerSession && now - lastTalkerFrameMs < TALKER_HOLD_MS) return
            activeTalker = speakerSession
            lastTalkerFrameMs = now
            onChannelAudio(opusPayload)
            if (opusPayload.isEmpty()) activeTalker = 0L
        }
    }

    companion object {
        private const val TAG = "XvRadioBridgeMumble"
        private const val TALKER_HOLD_MS = 500L
    }
}
