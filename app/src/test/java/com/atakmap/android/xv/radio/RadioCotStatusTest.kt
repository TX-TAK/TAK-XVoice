package com.atakmap.android.xv.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RadioCotStatusTest {
    private val meta =
        BridgeMeta(
            id = "B1",
            service = RadioService.P90,
            radioClass = RadioClass.PUBLIC_SAFETY,
            stationId = "UNIT-7",
            channelLabel = "151.625",
            tone = ToneSpec.Ctcss(100.0),
            txMode = TxMode.CONTROL_OPERATOR,
            net = "Example Club Net",
        )

    @Test
    fun `cable status round trips through attributes`() {
        val s = RadioCotStatus(meta, BridgeLink.READY)
        val back = RadioCotStatus.fromAttributes(s.toAttributes())
        assertEquals(s, back)
        assertFalse(s.toAttributes().containsKey("freq"))
    }

    @Test
    fun `control radio settings are mirrored and parsed back`() {
        val snap =
            RadioSettingsSnapshot(
                frequencyMhz = 151.625,
                tone = ToneSpec.Ctcss(100.0),
                channelLabel = "151.625",
                powerLabel = "High",
                bandwidthLabel = "25k",
                squelchLevel = 3,
            )
        val s = RadioCotStatus(meta.copy(iface = RadioInterfaceKind.BLUETOOTH_HT), BridgeLink.TX, snap)
        val a = s.toAttributes()
        assertEquals("151.6250", a["freq"])
        assertEquals("bt-ht", a["if"])
        assertEquals(s, RadioCotStatus.fromAttributes(a))
    }

    @Test
    fun `invalid or missing identity is rejected`() {
        assertNull(RadioCotStatus.fromAttributes(mapOf("svc" to "P97")))
        assertNull(RadioCotStatus.fromAttributes(mapOf("id" to "X9", "svc" to "P97")))
        assertNull(RadioCotStatus.fromAttributes(mapOf("id" to "B1", "svc" to "P00")))
        assertNotNull(RadioCotStatus.fromAttributes(mapOf("id" to "B1", "svc" to "P97")))
    }

    @Test
    fun `unknown optional values fall back to safe defaults`() {
        val s = RadioCotStatus.fromAttributes(mapOf("id" to "B1", "svc" to "P97", "tone" to "junk", "link" to "wat"))!!
        assertEquals(ToneSpec.None, s.meta.tone)
        assertEquals(BridgeLink.OFF, s.link)
    }
}
