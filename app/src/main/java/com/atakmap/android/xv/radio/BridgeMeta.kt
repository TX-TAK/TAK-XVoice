package com.atakmap.android.xv.radio

/** How the radio is attached to the phone. */
enum class RadioInterfaceKind(val wire: String, val label: String) {
    /** USB audio cable with audio-triggered PTT: audio only, no radio control. */
    USB_CABLE("cable", "USB audio cable"),

    /** Bluetooth handheld with a control protocol (future): audio, PTT and settings. */
    BLUETOOTH_HT("bt-ht", "Bluetooth handheld"),
    ;

    companion object {
        fun fromWire(s: String?): RadioInterfaceKind? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * Everything a bridge tells the rest of the system about itself: shown on the
 * operator's status badge, and published in the bridge's Mumble user comment
 * so server tooling can recognise it and key permissions off it.
 *
 * Contains no secrets. [stationId] is operator configuration (a call sign or
 * unit ID) and must never be committed to the repository.
 */
data class BridgeMeta(
    val id: String = "B1",
    val service: RadioService,
    val radioClass: RadioClass = service.defaultClass,
    val stationId: String? = null,
    /** Free-form channel / frequency label, e.g. "146.520" or "Ch 5". */
    val channelLabel: String? = null,
    val tone: ToneSpec = ToneSpec.None,
    val txMode: TxMode = service.defaultTx,
    val iface: RadioInterfaceKind = RadioInterfaceKind.USB_CABLE,
    /** Name of the radio net this bridge serves on the RF side, e.g. a club or net name. Distinct from the server channel it is linked to. */
    val net: String? = null,
) {
    /** The transmit mode actually enforced (service limits applied). */
    val effectiveTx: TxMode get() = service.effectiveTx(txMode)

    /** Whether a call sign / unit ID is required but missing. */
    val missingStationId: Boolean get() = service.needsStationId && stationId.isNullOrBlank()

    /** One-line summary for the status badge. */
    fun badge(): String =
        buildList {
            add("RADIO")
            net?.takeIf { it.isNotBlank() }?.let { add(it) }
            add(service.code + " " + radioClass.label)
            channelLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (tone != ToneSpec.None) add(tone.label)
        }.joinToString(" · ")

    /** Label/value pairs for a detail view. */
    fun details(): List<Pair<String, String>> =
        buildList {
            add("Bridge" to id)
            net?.takeIf { it.isNotBlank() }?.let { add("Net" to it) }
            add("Service" to service.code + " " + service.label)
            add("Class" to radioClass.label)
            add("License" to service.license.label)
            stationId?.takeIf { it.isNotBlank() }?.let { add(service.stationIdLabel to it) }
            channelLabel?.takeIf { it.isNotBlank() }?.let { add("Channel" to it) }
            add("Tone" to tone.label)
            add("Transmit" to effectiveTx.label)
            add("Interface" to iface.label)
        }

    /** The Mumble user-comment line for server tooling. Single line, no spaces inside values. */
    fun toComment(): String =
        buildList {
            add("$TAG/$VERSION")
            add("id=${clean(id)}")
            net?.takeIf { it.isNotBlank() }?.let { add("net=${clean(it)}") }
            add("svc=${service.code}")
            add("cls=${radioClass.wire}")
            add("lic=${service.license.wire}")
            stationId?.takeIf { it.isNotBlank() }?.let { add("stn=${clean(it)}") }
            channelLabel?.takeIf { it.isNotBlank() }?.let { add("ch=${clean(it)}") }
            add("tone=${tone.wire}")
            add("tx=${effectiveTx.wire}")
            add("if=${iface.wire}")
        }.joinToString(" ")

    companion object {
        const val TAG = "xv-bridge"
        const val VERSION = 1
        private val ID_RE = Regex("^B[1-9][0-9]?$")

        fun isValidId(id: String) = ID_RE.matches(id)

        /** Values are limited to a small safe alphabet so the comment is trivially parseable. */
        private fun clean(s: String) = s.trim().replace(Regex("[^A-Za-z0-9._:/+-]"), "_").take(32)

        /** Parses a comment written by [toComment]; null if it is not a bridge comment. */
        fun parseComment(comment: String?): BridgeMeta? {
            if (comment == null) return null
            val parts = comment.trim().split(Regex("\\s+"))
            if (parts.isEmpty() || parts[0] != "$TAG/$VERSION") return null
            val kv = parts.drop(1).mapNotNull { p ->
                val i = p.indexOf('=')
                if (i <= 0) null else p.substring(0, i) to p.substring(i + 1)
            }.toMap()
            val id = kv["id"]?.takeIf { isValidId(it) } ?: return null
            val service = RadioService.fromCode(kv["svc"]) ?: return null
            val cls = RadioClass.fromWire(kv["cls"])?.takeIf { it in service.classes } ?: service.defaultClass
            return BridgeMeta(
                id = id,
                service = service,
                radioClass = cls,
                stationId = kv["stn"],
                channelLabel = kv["ch"],
                tone = ToneSpec.parse(kv["tone"]) ?: ToneSpec.None,
                txMode = TxMode.fromWire(kv["tx"]) ?: service.defaultTx,
                iface = RadioInterfaceKind.fromWire(kv["if"]) ?: RadioInterfaceKind.USB_CABLE,
                // The comment alphabet has no spaces; they travel as underscores.
                net = kv["net"]?.replace('_', ' ')?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        /** True when a Mumble username carries the bridge suffix, e.g. `...---abc123B1`. */
        fun isBridgeUsername(username: String?): Boolean = username != null && USERNAME_RE.containsMatchIn(username)

        private val USERNAME_RE = Regex("---[A-Za-z0-9]+B[1-9][0-9]?$")
    }
}
