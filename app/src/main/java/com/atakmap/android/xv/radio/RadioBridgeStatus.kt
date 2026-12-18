package com.atakmap.android.xv.radio

/** Live state of the bridge as the control operator sees it. */
enum class BridgeLink {
    /** Switched off in settings. */
    OFF,

    /** Enabled but the cable / radio link is absent. */
    NO_RADIO,

    /** Radio linked but the Mumble bridge session is not connected. */
    NO_SERVER,

    /** Fully up, idle. */
    READY,

    /** Radio is receiving and the audio is going to the channel. */
    RX,

    /** Channel audio is being sent out over RF. */
    TX,
}

/** What the main panel shows for the bridge: a chip plus an optional warning line. */
data class RadioBridgeStatus(
    val visible: Boolean,
    val chip: String,
    val detail: String,
    val warning: String?,
    val severity: Severity,
) {
    enum class Severity { NEUTRAL, OK, ACTIVE, WARN }

    companion object {
        val HIDDEN = RadioBridgeStatus(false, "", "", null, Severity.NEUTRAL)

        /**
         * @param usbRoutingDisabled whether Android's "Disable USB audio routing"
         *   developer option is on; null when it cannot be read.
         */
        fun compute(
            cfg: RadioBridgeConfig,
            link: BridgeLink,
            usbRoutingDisabled: Boolean?,
        ): RadioBridgeStatus {
            if (!cfg.enabled || link == BridgeLink.OFF) return HIDDEN
            val meta = cfg.meta()
            val badge = meta.badge()
            val tx = meta.effectiveTx
            val txNote = if (tx == TxMode.OFF) " · RX only" else ""
            val warning =
                cfg.blocker()
                    ?: if (cfg.iface == RadioInterfaceKind.USB_CABLE && usbRoutingDisabled == false) {
                        "Turn on \"Disable USB audio routing\" in Developer options, then replug the cable"
                    } else {
                        null
                    }
            val (label, sev) =
                when {
                    warning != null -> "Setup needed" to Severity.WARN
                    link == BridgeLink.NO_RADIO -> "No radio cable" to Severity.WARN
                    link == BridgeLink.NO_SERVER -> "Waiting for server" to Severity.WARN
                    link == BridgeLink.RX -> "Receiving" to Severity.ACTIVE
                    link == BridgeLink.TX -> "Transmitting" to Severity.ACTIVE
                    else -> "Ready" to Severity.OK
                }
            return RadioBridgeStatus(true, "${meta.id} · $label", badge + txNote, warning, sev)
        }
    }
}
