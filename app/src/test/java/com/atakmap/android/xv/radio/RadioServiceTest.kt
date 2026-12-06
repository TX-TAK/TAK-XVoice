package com.atakmap.android.xv.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioServiceTest {
    @Test
    fun `every service default is within its own limit`() {
        for (s in RadioService.entries) {
            assertTrue("${s.code} default exceeds max", s.defaultTx.ordinal <= s.maxTx.ordinal || s.defaultTx == s.maxTx)
            assertEquals(s.defaultTx, s.effectiveTx(s.defaultTx))
        }
    }

    @Test
    fun `receive only services can never transmit`() {
        for (s in listOf(RadioService.P80, RadioService.P87)) {
            assertFalse(s.canTransmit)
            assertEquals(TxMode.OFF, s.effectiveTx(TxMode.MEMBERS))
        }
    }

    @Test
    fun `license free services have no license or call sign requirement`() {
        for (s in listOf(RadioService.P95B, RadioService.P95J, RadioService.P95D)) {
            assertEquals(LicenseRequirement.NONE, s.license)
            assertFalse(s.needsStationId)
            assertNull(s.idIntervalSec)
        }
    }

    @Test
    fun `licensed services require a station id and identify periodically`() {
        for (s in listOf(RadioService.P97, RadioService.P90, RadioService.P95E)) {
            assertEquals(LicenseRequirement.REQUIRED, s.license)
            assertTrue(s.needsStationId)
            assertTrue(s.idIntervalSec!! > 0)
        }
    }

    @Test
    fun `GMRS and FRS are distinct codes in the same CFR part`() {
        assertEquals("GMRS", RadioService.P95E.label)
        assertEquals("FRS", RadioService.P95B.label)
        assertTrue(RadioService.P95E.code.startsWith("P95") && RadioService.P95B.code.startsWith("P95"))
        assertTrue(RadioService.P95E.code != RadioService.P95B.code)
    }

    @Test
    fun `part 90 offers the public safety commercial and business classifiers`() {
        assertEquals(
            listOf(RadioClass.PUBLIC_SAFETY, RadioClass.COMMERCIAL, RadioClass.BUSINESS),
            RadioService.P90.classes,
        )
    }

    @Test
    fun `lookup by code is case insensitive`() {
        assertEquals(RadioService.P97, RadioService.fromCode("p97"))
        assertNull(RadioService.fromCode("nope"))
        assertNull(RadioService.fromCode(null))
    }

    @Test
    fun `tx mode coerce picks the stricter`() {
        assertEquals(TxMode.OFF, TxMode.MEMBERS.coerceAtMost(TxMode.OFF))
        assertEquals(TxMode.CONTROL_OPERATOR, TxMode.CONTROL_OPERATOR.coerceAtMost(TxMode.MEMBERS))
    }

    @Test
    fun `tone parsing`() {
        assertEquals(ToneSpec.None, ToneSpec.parse("none"))
        assertEquals(ToneSpec.Ctcss(100.0), ToneSpec.parse("ctcss:100.0"))
        assertEquals(ToneSpec.Dcs("023", false), ToneSpec.parse("dcs:023N"))
        assertEquals(ToneSpec.Dcs("754", true), ToneSpec.parse("dcs:754I"))
        assertNull(ToneSpec.parse("ctcss:5"))
        assertNull(ToneSpec.parse("dcs:089N"))
        assertNull(ToneSpec.parse("dcs:023X"))
        assertNull(ToneSpec.parse("garbage"))
        assertEquals("PL 141.3", ToneSpec.Ctcss(141.3).label)
        assertEquals("DPL 023I", ToneSpec.Dcs("023", true).label)
    }
}
