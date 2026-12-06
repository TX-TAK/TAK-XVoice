package com.atakmap.android.xv.radio

/**
 * The radio bridge's status as carried in a `__xv_radio` CoT detail: what
 * the bridge is bridging to and how it is doing. Pure attribute mapping so
 * the wire shape is unit-tested and shared by the publisher and listener.
 *
 * Carries no secrets. [stationId] is the operator's call sign or unit ID,
 * which is deliberately on the air: the bridge identifies itself.
 */
data class RadioCotStatus(
    val meta: BridgeMeta,
    val link: BridgeLink,
    /** Settings read back from a control-capable radio; null for the audio cable. */
    val settings: RadioSettingsSnapshot? = null,
) {
    fun toAttributes(): Map<String, String> =
        buildMap {
            put("id", meta.id)
            meta.net?.takeIf { it.isNotBlank() }?.let { put("net", it) }
            put("svc", meta.service.code)
            put("cls", meta.radioClass.wire)
            put("lic", meta.service.license.wire)
            meta.stationId?.takeIf { it.isNotBlank() }?.let { put("stn", it) }
            val label = settings?.channelLabel ?: meta.channelLabel
            label?.takeIf { it.isNotBlank() }?.let { put("ch", it) }
            put("tone", (settings?.tone ?: meta.tone).wire)
            put("tx", meta.effectiveTx.wire)
            put("if", meta.iface.wire)
            put("link", link.name.lowercase())
            settings?.frequencyMhz?.let { put("freq", String.format(java.util.Locale.US, "%.4f", it)) }
            settings?.powerLabel?.let { put("pwr", it) }
            settings?.bandwidthLabel?.let { put("bw", it) }
            settings?.squelchLevel?.let { put("sql", it.toString()) }
        }

    companion object {
        /** Parses the attributes of a `__xv_radio` detail; null if required fields are missing or invalid. */
        fun fromAttributes(a: Map<String, String?>): RadioCotStatus? {
            val id = a["id"]?.takeIf { BridgeMeta.isValidId(it) } ?: return null
            val service = RadioService.fromCode(a["svc"]) ?: return null
            val cls = RadioClass.entries.firstOrNull { it.wire == a["cls"] } ?: service.defaultClass
            val tone = ToneSpec.parse(a["tone"]) ?: ToneSpec.None
            val tx = TxMode.entries.firstOrNull { it.wire == a["tx"] } ?: service.defaultTx
            val iface = RadioInterfaceKind.fromWire(a["if"]) ?: RadioInterfaceKind.USB_CABLE
            val link = BridgeLink.entries.firstOrNull { it.name.equals(a["link"], ignoreCase = true) } ?: BridgeLink.OFF
            val meta =
                BridgeMeta(
                    id = id,
                    service = service,
                    radioClass = cls,
                    stationId = a["stn"]?.takeIf { it.isNotBlank() },
                    channelLabel = a["ch"]?.takeIf { it.isNotBlank() },
                    tone = tone,
                    txMode = tx,
                    iface = iface,
                    net = a["net"]?.takeIf { it.isNotBlank() },
                )
            val hasSettings = listOf("freq", "pwr", "bw", "sql").any { a[it] != null }
            val settings =
                if (!hasSettings) {
                    null
                } else {
                    RadioSettingsSnapshot(
                        frequencyMhz = a["freq"]?.toDoubleOrNull(),
                        tone = tone,
                        channelLabel = meta.channelLabel,
                        powerLabel = a["pwr"],
                        bandwidthLabel = a["bw"],
                        squelchLevel = a["sql"]?.toIntOrNull(),
                    )
                }
            return RadioCotStatus(meta, link, settings)
        }
    }
}
