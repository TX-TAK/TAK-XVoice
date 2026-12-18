package com.atakmap.android.xv.radio

/**
 * Keeps the bridge honest about where it is. The server decides WHO may be in
 * the radio channel (ACLs); this only makes sure the bridge never relays while
 * it is somewhere else: if it gets moved, both directions go quiet until it is
 * back, and it puts itself back without any operator action.
 *
 * Channels are compared by server ID, never by name, and an unknown state is
 * a quiet state. The self-asserted comment tag is never an input.
 */
object BridgeContainment {
    enum class Verdict(val message: String?) {
        OK(null),

        /** Radio channel not found on the server (missing, or not synced yet). */
        UNRESOLVED("Radio channel not found on the server"),

        /** The bridge session is not in the radio channel (moved, or still arriving). */
        WRONG_CHANNEL("Bridge is out of the radio channel"),

        /** Not connected to the server. */
        OFFLINE("Not connected to the server"),
    }

    data class State(
        val connected: Boolean,
        /** Server channel ID of the configured radio channel, or null if it cannot be found. */
        val radioChannelId: Int?,
        /** Server channel ID the bridge session is currently in, or null if unknown. */
        val bridgeChannelId: Int?,
    )

    fun verdict(s: State): Verdict =
        when {
            !s.connected -> Verdict.OFFLINE
            s.radioChannelId == null -> Verdict.UNRESOLVED
            s.bridgeChannelId != s.radioChannelId -> Verdict.WRONG_CHANNEL
            else -> Verdict.OK
        }

    /** RF audio may go into the channel only while the bridge is in it. */
    fun allowRadioToChannel(v: Verdict): Boolean = v == Verdict.OK

    /** Channel audio may key the radio only while in place, and only ordinary channel talk (voice target 0), never a whisper or shout. */
    fun allowChannelToRadio(
        v: Verdict,
        voiceTarget: Int,
    ): Boolean = v == Verdict.OK && voiceTarget == 0

    /** Rejoins the radio channel whenever the bridge is out of it, at most once per [minIntervalMs]. */
    class Rejoin(private val minIntervalMs: Long = 2_000) {
        private var lastMs = Long.MIN_VALUE

        fun shouldRejoin(
            v: Verdict,
            nowMs: Long,
        ): Boolean {
            if (v != Verdict.WRONG_CHANNEL) return false
            if (lastMs != Long.MIN_VALUE && nowMs - lastMs < minIntervalMs) return false
            lastMs = nowMs
            return true
        }
    }
}
