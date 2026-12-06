package com.atakmap.android.xv.radio

import com.atakmap.android.xv.radio.BridgeContainment.State
import com.atakmap.android.xv.radio.BridgeContainment.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeContainmentTest {
    private val ok = State(connected = true, radioChannelId = 7, bridgeChannelId = 7, linkedChannelIds = emptySet())

    @Test
    fun `contained bridge passes both directions for normal talk only`() {
        val v = BridgeContainment.verdict(ok)
        assertEquals(Verdict.OK, v)
        assertNull(v.message)
        assertTrue(BridgeContainment.allowRadioToChannel(v))
        assertTrue(BridgeContainment.allowChannelToRadio(v, voiceTarget = 0))
        assertFalse(BridgeContainment.allowChannelToRadio(v, voiceTarget = 1))
        assertFalse(BridgeContainment.allowChannelToRadio(v, voiceTarget = 31))
    }

    @Test
    fun `moved out of the radio channel closes both directions`() {
        val v = BridgeContainment.verdict(ok.copy(bridgeChannelId = 3))
        assertEquals(Verdict.WRONG_CHANNEL, v)
        assertFalse(BridgeContainment.allowRadioToChannel(v))
        assertFalse(BridgeContainment.allowChannelToRadio(v, 0))
    }

    @Test
    fun `unknown state is closed`() {
        assertEquals(Verdict.UNRESOLVED, BridgeContainment.verdict(ok.copy(radioChannelId = null)))
        assertEquals(Verdict.WRONG_CHANNEL, BridgeContainment.verdict(ok.copy(bridgeChannelId = null)))
        assertEquals(Verdict.OFFLINE, BridgeContainment.verdict(ok.copy(connected = false)))
    }

    @Test
    fun `a linked radio channel is refused`() {
        val v = BridgeContainment.verdict(ok.copy(linkedChannelIds = setOf(9)))
        assertEquals(Verdict.LINKED, v)
        assertFalse(BridgeContainment.allowRadioToChannel(v))
        assertFalse(BridgeContainment.allowChannelToRadio(v, 0))
    }

    @Test
    fun `rejoin is limited and then the bridge stays out`() {
        val r = BridgeContainment.Rejoin(maxAttempts = 2)
        val moved = Verdict.WRONG_CHANNEL
        assertTrue(r.shouldRejoin(moved))
        assertFalse(r.lockedOut(moved))
        assertTrue(r.shouldRejoin(moved))
        assertFalse(r.shouldRejoin(moved))
        assertTrue(r.lockedOut(moved))
        // Back in place resets it.
        assertFalse(r.shouldRejoin(Verdict.OK))
        assertTrue(r.shouldRejoin(moved))
    }

    @Test
    fun `only a wrong channel triggers a rejoin`() {
        val r = BridgeContainment.Rejoin()
        assertFalse(r.shouldRejoin(Verdict.OFFLINE))
        assertFalse(r.shouldRejoin(Verdict.LINKED))
        assertFalse(r.shouldRejoin(Verdict.UNRESOLVED))
    }
}
