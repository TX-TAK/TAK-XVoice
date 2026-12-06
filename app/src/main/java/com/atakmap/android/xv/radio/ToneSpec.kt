package com.atakmap.android.xv.radio

/** Sub-audible access tone (PL) the radio uses on its channel. Informational: the bridge does not generate it. */
sealed class ToneSpec {
    abstract val wire: String
    abstract val label: String

    object None : ToneSpec() {
        override val wire = "none"
        override val label = "No tone"
    }

    /** CTCSS ("PL"), frequency in Hz. */
    data class Ctcss(val hz: Double) : ToneSpec() {
        override val wire get() = "ctcss:" + format(hz)
        override val label get() = "PL " + format(hz)
    }

    /** DCS ("DPL"), three octal digits, normal or inverted. */
    data class Dcs(val code: String, val inverted: Boolean) : ToneSpec() {
        override val wire get() = "dcs:" + code + if (inverted) "I" else "N"
        override val label get() = "DPL " + code + if (inverted) "I" else "N"
    }

    companion object {
        /** The standard CTCSS tone set, for pickers. */
        val CTCSS_HZ = doubleArrayOf(
            67.0, 69.3, 71.9, 74.4, 77.0, 79.7, 82.5, 85.4, 88.5, 91.5, 94.8, 97.4, 100.0, 103.5, 107.2,
            110.9, 114.8, 118.8, 123.0, 127.3, 131.8, 136.5, 141.3, 146.2, 151.4, 156.7, 159.8, 162.2,
            165.5, 167.9, 171.3, 173.8, 177.3, 179.9, 183.5, 186.2, 189.9, 192.8, 196.6, 199.5, 203.5,
            206.5, 210.7, 218.1, 225.7, 229.1, 233.6, 241.8, 250.3, 254.1,
        )

        private val DCS_RE = Regex("^[0-7]{3}$")

        private fun format(hz: Double) = String.format(java.util.Locale.US, "%.1f", hz)

        fun parse(s: String?): ToneSpec? {
            if (s == null) return null
            if (s == "none") return None
            if (s.startsWith("ctcss:")) {
                val hz = s.removePrefix("ctcss:").toDoubleOrNull() ?: return null
                return if (hz in 60.0..260.0) Ctcss(hz) else null
            }
            if (s.startsWith("dcs:") && s.length == 8) {
                val code = s.substring(4, 7)
                val pol = s[7]
                if (DCS_RE.matches(code) && (pol == 'N' || pol == 'I')) return Dcs(code, pol == 'I')
            }
            return null
        }
    }
}
