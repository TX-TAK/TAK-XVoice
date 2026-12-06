package com.atakmap.android.xv.radio

/**
 * Operator configuration for the radio bridge on this phone. Persisted by
 * XvSettings. Never committed: [stationId] is a call sign or unit ID.
 */
data class RadioBridgeConfig(
    /** The bridge is switched on (it also needs the cable and a server link to do anything). */
    val enabled: Boolean = false,
    val bridgeId: String = "B1",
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
) {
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
        )

    /** Why the bridge cannot start yet, or null when it is ready. */
    fun blocker(): String? =
        when {
            radioChannel.isBlank() -> "Pick the radio channel"
            !BridgeMeta.isValidId(bridgeId) -> "Bridge ID must look like B1"
            meta().missingStationId -> "Enter your ${service.stationIdLabel.lowercase()}"
            else -> null
        }
}
