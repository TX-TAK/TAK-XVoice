package com.atakmap.android.xv.radio

/** Who may cause the radio to transmit. Ordered: each mode is stricter than the next. */
enum class TxMode(val wire: String, val label: String) {
    /** Receive only; the bridge never keys the radio. */
    OFF("off", "Receive only"),

    /** Only the control operator's own speech is relayed to RF. */
    CONTROL_OPERATOR("ctl", "Control operator only"),

    /** Any channel member the server lets speak is relayed to RF. */
    MEMBERS("members", "Authorized members"),
    ;

    /** The stricter of this and [limit]. */
    fun coerceAtMost(limit: TxMode): TxMode = if (ordinal <= limit.ordinal) this else limit

    companion object {
        fun fromWire(s: String?): TxMode? = entries.firstOrNull { it.wire == s }
    }
}

/** Coarse operating class shown to the operator and published to the server. */
enum class RadioClass(val wire: String, val label: String) {
    AMATEUR("amateur", "Amateur"),
    PUBLIC_SAFETY("pubsafety", "Public safety"),
    COMMERCIAL("commercial", "Commercial"),
    BUSINESS("business", "Business / industrial"),
    PERSONAL("personal", "Personal / license-free"),
    MARINE("marine", "Marine"),
    AVIATION("aviation", "Aviation"),
    ;

    companion object {
        fun fromWire(s: String?): RadioClass? = entries.firstOrNull { it.wire == s }
    }
}

/** Whether operating this service requires a license. */
enum class LicenseRequirement(val wire: String, val label: String) {
    NONE("none", "No license"),
    REQUIRED("req", "License required"),
    VARIES("varies", "License depends on use"),
    ;

    companion object {
        fun fromWire(s: String?): LicenseRequirement? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * Radio services a bridge can serve, keyed by FCC 47 CFR part (with the
 * subpart where one part covers several services).
 *
 * The numbers here are conservative DEFAULTS and are not legal advice: the
 * per-service rules (identification interval, who may be connected to the
 * station, third-party traffic) must be verified against the current CFR
 * before they are relied on. The attached radio is assumed to be
 * type-certified for its service.
 */
enum class RadioService(
    val code: String,
    val label: String,
    val classes: List<RadioClass>,
    val license: LicenseRequirement,
    val defaultTx: TxMode,
    val maxTx: TxMode,
    /** Station identification interval in seconds, or null when none is required. */
    val idIntervalSec: Int?,
    /** Whether the operator must enter a call sign or unit ID. */
    val needsStationId: Boolean,
    /** Label for the station identifier field. */
    val stationIdLabel: String,
) {
    P97(
        "P97", "Amateur", listOf(RadioClass.AMATEUR), LicenseRequirement.REQUIRED,
        TxMode.MEMBERS, TxMode.MEMBERS, 600, true, "Call sign",
    ),
    P90(
        "P90", "Land mobile (business, commercial, public safety)",
        listOf(RadioClass.PUBLIC_SAFETY, RadioClass.COMMERCIAL, RadioClass.BUSINESS),
        LicenseRequirement.REQUIRED, TxMode.CONTROL_OPERATOR, TxMode.MEMBERS, 1800, true, "Call sign / unit ID",
    ),
    P95E(
        "P95E", "GMRS", listOf(RadioClass.PERSONAL), LicenseRequirement.REQUIRED,
        TxMode.CONTROL_OPERATOR, TxMode.CONTROL_OPERATOR, 900, true, "Call sign",
    ),
    P95B(
        "P95B", "FRS", listOf(RadioClass.PERSONAL), LicenseRequirement.NONE,
        TxMode.CONTROL_OPERATOR, TxMode.CONTROL_OPERATOR, null, false, "Unit ID",
    ),
    P95J(
        "P95J", "MURS", listOf(RadioClass.PERSONAL), LicenseRequirement.NONE,
        TxMode.CONTROL_OPERATOR, TxMode.CONTROL_OPERATOR, null, false, "Unit ID",
    ),
    P95D(
        "P95D", "Citizens band", listOf(RadioClass.PERSONAL), LicenseRequirement.NONE,
        TxMode.CONTROL_OPERATOR, TxMode.CONTROL_OPERATOR, null, false, "Unit ID",
    ),
    P80(
        "P80", "Marine", listOf(RadioClass.MARINE), LicenseRequirement.VARIES,
        TxMode.OFF, TxMode.OFF, null, false, "Vessel / unit ID",
    ),
    P87(
        "P87", "Aviation", listOf(RadioClass.AVIATION), LicenseRequirement.VARIES,
        TxMode.OFF, TxMode.OFF, null, false, "Unit ID",
    ),
    ;

    /** Default classifier for this service. */
    val defaultClass: RadioClass get() = classes.first()

    /** Whether this service can transmit at all in a bridge. */
    val canTransmit: Boolean get() = maxTx != TxMode.OFF

    /** The transmit mode to use: [requested] limited by what this service allows. */
    fun effectiveTx(requested: TxMode): TxMode = requested.coerceAtMost(maxTx)

    companion object {
        fun fromCode(code: String?): RadioService? = entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
    }
}
