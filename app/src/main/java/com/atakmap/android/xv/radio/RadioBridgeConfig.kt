package com.atakmap.android.xv.radio

/**
 * Operator configuration for the radio bridge on this phone. Persisted by
 * XvSettings. Never committed: [stationId] is a call sign or unit ID.
 */
data class RadioBridgeConfig(
    /** The bridge is switched on (it also needs the cable and a server link to do anything). */
    val enabled: Boolean = false,
    val bridgeId: String = "B1",
    /** The radio net this bridge serves (RF side), e.g. a club or net name. The server channel is [radioChannel]. */
    val netName: String = "",
    val service: RadioService = RadioService.P97,
    val radioClass: RadioClass = service.defaultClass,
    val stationId: String = "",
    /** Frequency or channel label shown on the badge and published to the server. */
    val channelLabel: String = "",
    val tone: ToneSpec = ToneSpec.None,
    val txMode: TxMode = service.defaultTx,
    /** The Mumble channel the bridge joins; created by the server operator. */
    val radioChannel: String = "",
    val iface: RadioInterfaceKind = RadioInterfaceKind.USB_CABLE,
    /** Longest single transmission over RF before the bridge cuts it off. */
    val txTimeoutSec: Int = DEFAULT_TX_TIMEOUT_SEC,
    /** How loud received radio audio is, on top of the automatic leveling. */
    val rxLevelPct: Int = DEFAULT_RX_LEVEL_PCT,
    /** How hard channel speech drives the radio's audio input. */
    val txLevelPct: Int = TxConditioner.DEFAULT_LEVEL_PCT,
    /** Which of the operator's voice channels carries the radio channel: 1 (PTT 1) or 2 (PTT 2). */
    val radioSlot: Int = 2,
    /** Evens out weak and strong stations. */
    val autoGain: Boolean = true,
    /** Reduces the radio's background hiss. */
    val noiseReduction: Boolean = true,
) {
    /** Keyer limit in milliseconds, clamped to the supported range. */
    fun txTimeoutMs(): Long = clampTimeout(txTimeoutSec) * 1000L

    /** The metadata published for this configuration. */
    fun meta(): BridgeMeta =
        BridgeMeta(
            id = bridgeId,
            service = service,
            radioClass = radioClass.takeIf { it in service.classes } ?: service.defaultClass,
            stationId = stationId.ifBlank { null },
            channelLabel = channelLabel.ifBlank { null },
            tone = tone,
            txMode = txMode,
            iface = iface,
            net = netName.ifBlank { null },
        )

    /** Why the bridge cannot start yet, or null when it is ready. */
    fun blocker(): String? =
        when {
            radioChannel.isBlank() -> "Pick the radio channel"
            !BridgeMeta.isValidId(bridgeId) -> "Bridge ID must look like B1"
            meta().missingStationId -> "Enter your ${service.stationIdLabel.lowercase()}"
            else -> null
        }

    companion object {
        const val DEFAULT_TX_TIMEOUT_SEC = 60
        const val MIN_TX_TIMEOUT_SEC = 30
        const val MAX_TX_TIMEOUT_SEC = 180
        const val DEFAULT_RX_LEVEL_PCT = 100

        fun clampLevel(pct: Int): Int = pct.coerceIn(25, 300)

        /** Choices offered to the operator for both directions. */
        val LEVEL_CHOICES_PCT = listOf(25, 40, 50, 65, 80, 100, 130, 160, 200, 300)

        fun clampTimeout(sec: Int): Int = sec.coerceIn(MIN_TX_TIMEOUT_SEC, MAX_TX_TIMEOUT_SEC)

        /** Choices offered to the operator. */
        val TX_TIMEOUT_CHOICES_SEC = listOf(30, 60, 90, 120, 180)
    }
}
