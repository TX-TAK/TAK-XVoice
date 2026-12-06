package com.atakmap.android.xv.radio

import com.atakmap.android.xv.radio.BridgeContainment.State
import com.atakmap.android.xv.radio.BridgeContainment.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeContainmentTest {
    private val ok = State(connected = true, radioChannelId = 7, bridgeChannelId = 7)

    @Test
    fun `in place passes both directions for normal talk only`() {
        val v = BridgeContainment.verdict(ok)
        assertEquals(Verdict.OK, v)
        assertNull(v.message)
        assertTrue(BridgeContainment.allowRadioToChannel(v))
        assertTrue(BridgeContainment.allowChannelToRadio(v, voiceTarget = 0))
        assertFalse(BridgeContainment.allowChannelToRadio(v, voiceTarget = 1))
        assertFalse(BridgeContainment.allowChannelToRadio(v, voiceTarget = 31))
    }

    @Test
    fun `moved out of the radio channel goes quiet both ways`() {
        val v = BridgeContainment.verdict(ok.copy(bridgeChannelId = 3))
        assertEquals(Verdict.WRONG_CHANNEL, v)
        assertFalse(BridgeContainment.allowRadioToChannel(v))
        assertFalse(BridgeContainment.allowChannelToRadio(v, 0))
    }

    @Test
    fun `unknown state is quiet`() {
        assertEquals(Verdict.UNRESOLVED, BridgeContainment.verdict(ok.copy(radioChannelId = null)))
        assertEquals(Verdict.WRONG_CHANNEL, BridgeContainment.verdict(ok.copy(bridgeChannelId = null)))
        assertEquals(Verdict.OFFLINE, BridgeContainment.verdict(ok.copy(connected = false)))
    }

    @Test
    fun `rejoins whenever out of place, paced, with no lockout`() {
        val r = BridgeContainment.Rejoin(minIntervalMs = 2_000)
        val moved = Verdict.WRONG_CHANNEL
        assertTrue(r.shouldRejoin(moved, 0))
        assertFalse(r.shouldRejoin(moved, 1_000))
        assertTrue(r.shouldRejoin(moved, 2_000))
        assertTrue(r.shouldRejoin(moved, 100_000))
        assertTrue(r.shouldRejoin(moved, 200_000))
    }

    @Test
    fun `only a wrong channel triggers a rejoin`() {
        val r = BridgeContainment.Rejoin()
        assertFalse(r.shouldRejoin(Verdict.OFFLINE, 0))
        assertFalse(r.shouldRejoin(Verdict.UNRESOLVED, 0))
        assertFalse(r.shouldRejoin(Verdict.OK, 0))
    }
}
