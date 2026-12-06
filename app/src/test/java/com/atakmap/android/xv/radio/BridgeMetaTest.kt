package com.atakmap.android.xv.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeMetaTest {
    @Test
    fun `comment round trips every field`() {
        val meta = BridgeMeta(
            id = "B2",
            service = RadioService.P90,
            radioClass = RadioClass.PUBLIC_SAFETY,
            stationId = "UNIT-12",
            channelLabel = "151.625",
            tone = ToneSpec.Ctcss(100.0),
            txMode = TxMode.CONTROL_OPERATOR,
            iface = RadioInterfaceKind.BLUETOOTH_HT,
            net = "Example Club Net",
        )
        val parsed = BridgeMeta.parseComment(meta.toComment())
        assertEquals(meta, parsed)
    }

    @Test
    fun `comment carries the documented tag and fields`() {
        val c = BridgeMeta(service = RadioService.P97, stationId = "AA0AA", channelLabel = "146.520").toComment()
        assertTrue(c.startsWith("xv-bridge/1 "))
        assertTrue(c.contains("id=B1"))
        assertTrue(c.contains("svc=P97"))
        assertTrue(c.contains("cls=amateur"))
        assertTrue(c.contains("lic=req"))
        assertTrue(c.contains("stn=AA0AA"))
        assertTrue(c.contains("tx=members"))
        assertFalse(c.contains("\n"))
    }

    @Test
    fun `values are sanitised so the comment stays parseable`() {
        val c = BridgeMeta(service = RadioService.P95B, channelLabel = "ch 5; evil=1\nx").toComment()
        val parsed = BridgeMeta.parseComment(c)
        assertNotNull(parsed)
        assertEquals("ch_5__evil_1_x", parsed!!.channelLabel)
    }

    @Test
    fun `non bridge comments are rejected`() {
        assertNull(BridgeMeta.parseComment(null))
        assertNull(BridgeMeta.parseComment("hello"))
        assertNull(BridgeMeta.parseComment("xv-bridge/2 id=B1 svc=P97"))
        assertNull(BridgeMeta.parseComment("xv-bridge/1 id=X1 svc=P97"))
        assertNull(BridgeMeta.parseComment("xv-bridge/1 id=B1 svc=NOPE"))
    }

    @Test
    fun `effective transmit mode is limited by the service`() {
        val marine = BridgeMeta(service = RadioService.P80, txMode = TxMode.MEMBERS)
        assertEquals(TxMode.OFF, marine.effectiveTx)
        assertTrue(marine.toComment().contains("tx=off"))
        val gmrs = BridgeMeta(service = RadioService.P95E, txMode = TxMode.MEMBERS)
        assertEquals(TxMode.CONTROL_OPERATOR, gmrs.effectiveTx)
        val ham = BridgeMeta(service = RadioService.P97, txMode = TxMode.CONTROL_OPERATOR)
        assertEquals(TxMode.CONTROL_OPERATOR, ham.effectiveTx)
    }

    @Test
    fun `classifier outside the service falls back to its default`() {
        val c = "xv-bridge/1 id=B1 svc=P97 cls=pubsafety"
        assertEquals(RadioClass.AMATEUR, BridgeMeta.parseComment(c)!!.radioClass)
    }

    @Test
    fun `missing station id is flagged only where one is required`() {
        assertTrue(BridgeMeta(service = RadioService.P97).missingStationId)
        assertTrue(BridgeMeta(service = RadioService.P90, stationId = " ").missingStationId)
        assertFalse(BridgeMeta(service = RadioService.P97, stationId = "AA0AA").missingStationId)
        assertFalse(BridgeMeta(service = RadioService.P95B).missingStationId)
    }

    @Test
    fun `badge shows service class channel and tone`() {
        val b = BridgeMeta(
            service = RadioService.P97,
            channelLabel = "146.520",
            tone = ToneSpec.Ctcss(100.0),
        ).badge()
        assertEquals("RADIO · P97 Amateur · 146.520 · PL 100.0", b)
        assertEquals("RADIO · P95B Personal / license-free", BridgeMeta(service = RadioService.P95B).badge())
    }

    @Test
    fun `bridge usernames are recognised by suffix`() {
        assertTrue(BridgeMeta.isBridgeUsername("Alpha---a3f8b2B1"))
        assertTrue(BridgeMeta.isBridgeUsername("Alpha---a3f8b2B12"))
        assertFalse(BridgeMeta.isBridgeUsername("Alpha---a3f8b2VS1"))
        assertFalse(BridgeMeta.isBridgeUsername("Alpha"))
        assertFalse(BridgeMeta.isBridgeUsername(null))
    }

    @Test
    fun `bridge id validation`() {
        assertTrue(BridgeMeta.isValidId("B1"))
        assertTrue(BridgeMeta.isValidId("B12"))
        assertFalse(BridgeMeta.isValidId("B0"))
        assertFalse(BridgeMeta.isValidId("b1"))
        assertFalse(BridgeMeta.isValidId("B"))
    }

    @Test
    fun `net name is on the badge and in the details, with spaces surviving the comment`() {
        val m = BridgeMeta(service = RadioService.P97, stationId = "AA0AA", net = "Example Club Net", channelLabel = "146.520")
        assertTrue(m.badge().startsWith("RADIO · Example Club Net · P97"))
        assertTrue(m.details().contains("Net" to "Example Club Net"))
        assertTrue(m.toComment().contains("net=Example_Club_Net"))
        assertEquals("Example Club Net", BridgeMeta.parseComment(m.toComment())?.net)
        assertNull(BridgeMeta.parseComment(BridgeMeta(service = RadioService.P97).toComment())?.net)
    }
}
