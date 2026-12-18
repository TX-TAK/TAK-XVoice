package com.atakmap.android.xv.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBridgeStatusTest {
    private val ready =
        RadioBridgeConfig(
            enabled = true,
            service = RadioService.P97,
            stationId = "AA0AA",
            radioChannel = "Radio",
            channelLabel = "146.520",
            tone = ToneSpec.Ctcss(100.0),
        )

    @Test
    fun `hidden when disabled`() {
        assertFalse(RadioBridgeStatus.compute(ready.copy(enabled = false), BridgeLink.READY, true).visible)
    }

    @Test
    fun `ready shows badge and ok severity`() {
        val s = RadioBridgeStatus.compute(ready, BridgeLink.READY, true)
        assertTrue(s.visible)
        assertEquals("B1 · Ready", s.chip)
        assertEquals(RadioBridgeStatus.Severity.OK, s.severity)
        assertTrue(s.detail.contains("146.520"))
        assertNull(s.warning)
    }

    @Test
    fun `missing call sign is a setup warning`() {
        val s = RadioBridgeStatus.compute(ready.copy(stationId = ""), BridgeLink.READY, true)
        assertEquals(RadioBridgeStatus.Severity.WARN, s.severity)
        assertNotNull(s.warning)
    }

    @Test
    fun `usb routing left on warns for the cable only`() {
        assertNotNull(RadioBridgeStatus.compute(ready, BridgeLink.READY, false).warning)
        assertNull(RadioBridgeStatus.compute(ready, BridgeLink.READY, null).warning)
        val bt = ready.copy(iface = RadioInterfaceKind.BLUETOOTH_HT)
        assertNull(RadioBridgeStatus.compute(bt, BridgeLink.READY, false).warning)
    }

    @Test
    fun `link states map to labels`() {
        assertEquals("B1 · No radio cable", RadioBridgeStatus.compute(ready, BridgeLink.NO_RADIO, true).chip)
        assertEquals("B1 · Waiting for server", RadioBridgeStatus.compute(ready, BridgeLink.NO_SERVER, true).chip)
        assertEquals(
            RadioBridgeStatus.Severity.ACTIVE,
            RadioBridgeStatus.compute(ready, BridgeLink.TX, true).severity,
        )
    }

    @Test
    fun `rx only service is called out`() {
        val marine = ready.copy(service = RadioService.P80, radioClass = RadioService.P80.defaultClass)
        assertTrue(RadioBridgeStatus.compute(marine, BridgeLink.READY, true).detail.endsWith("RX only"))
    }
}
