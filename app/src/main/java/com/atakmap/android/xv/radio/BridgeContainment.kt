package com.atakmap.android.xv.radio

/**
 * Fail-closed containment for the bridge. The server decides WHO may enter
 * and speak in the radio channel (ACLs); this decides when the bridge itself
 * must go quiet because something moved it or widened its audience, so that
 * RF audio never reaches the wrong listeners and the wrong speakers never
 * reach the transmitter.
 *
 * Everything is keyed on channel IDs, never names (a rename or a lookalike
 * channel must not satisfy the check), and an unknown state is a closed
 * state. The user-comment tag on the bridge session is self-asserted and is
 * never an input here.
 */
object BridgeContainment {
    enum class Verdict(val message: String?) {
        OK(null),

        /** Radio channel has not been resolved on the server (missing, or not yet synced). */
        UNRESOLVED("Radio channel not found on the server"),

        /** The bridge session is not in the radio channel (moved by an admin, or never arrived). */
        WRONG_CHANNEL("Bridge was moved out of the radio channel"),

        /** The radio channel is linked to others, which would carry RF audio beyond it. */
        LINKED("Radio channel is linked to other channels; unlink it on the server"),

        /** Not connected to the server. */
        OFFLINE("Not connected to the server"),
    }

    data class State(
        val connected: Boolean,
        /** Server channel ID of the configured radio channel, or null if it cannot be found. */
        val radioChannelId: Int?,
        /** Server channel ID the bridge session is currently in, or null if unknown. */
        val bridgeChannelId: Int?,
        /** Channel IDs linked to the radio channel by the server (excluding itself). */
        val linkedChannelIds: Set<Int>,
    )

    fun verdict(s: State): Verdict =
        when {
            !s.connected -> Verdict.OFFLINE
            s.radioChannelId == null -> Verdict.UNRESOLVED
            s.bridgeChannelId != s.radioChannelId -> Verdict.WRONG_CHANNEL
            s.linkedChannelIds.isNotEmpty() -> Verdict.LINKED
            else -> Verdict.OK
        }

    /** RF audio may be sent into the channel only when contained. */
    fun allowRadioToChannel(v: Verdict): Boolean = v == Verdict.OK

    /** Channel audio may key the radio only when contained AND it is ordinary channel talk (voice target 0), never a whisper or shout. */
    fun allowChannelToRadio(
        v: Verdict,
        voiceTarget: Int,
    ): Boolean = v == Verdict.OK && voiceTarget == 0

    /** Whether to try rejoining the radio channel; limited so an admin's deliberate move is not fought forever. */
    class Rejoin(private val maxAttempts: Int = 3) {
        private var attempts = 0

        fun shouldRejoin(v: Verdict): Boolean {
            if (v == Verdict.OK) {
                attempts = 0
                return false
            }
            if (v != Verdict.WRONG_CHANNEL) return false
            if (attempts >= maxAttempts) return false
            attempts++
            return true
        }

        /** True once the bridge has given up: stays quiet and tells the operator. */
        fun lockedOut(v: Verdict): Boolean = v == Verdict.WRONG_CHANNEL && attempts >= maxAttempts
    }
}
