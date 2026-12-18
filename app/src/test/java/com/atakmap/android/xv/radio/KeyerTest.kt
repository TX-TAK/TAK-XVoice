package com.atakmap.android.xv.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyerTest {
    private fun keyer() = Keyer(preRollMs = 400, tailMs = 400, releaseMs = 400, timeoutMs = 10_000)

    @Test
    fun `idle until there is speech and the channel is clear`() {
        val k = keyer()
        assertEquals(Keyer.State.IDLE, k.step(0, wantTx = false, canKey = true).state)
        assertEquals(Keyer.State.IDLE, k.step(20, wantTx = true, canKey = false).state)
        assertFalse(k.step(40, wantTx = true, canKey = false).rxDeaf)
    }

    @Test
    fun `preroll holds the tone but not the speech`() {
        val k = keyer()
        val o = k.step(0, wantTx = true, canKey = true)
        assertEquals(Keyer.State.PREROLL, o.state)
        assertTrue(o.toneOn)
        assertFalse(o.speechOpen)
        assertTrue(o.rxDeaf)
        assertEquals(Keyer.State.PREROLL, k.step(399, wantTx = true, canKey = true).state)
        val s = k.step(400, wantTx = true, canKey = true)
        assertEquals(Keyer.State.SPEAKING, s.state)
        assertTrue(s.speechOpen)
        assertTrue(s.toneOn)
    }

    @Test
    fun `pauses inside the tail do not release the radio`() {
        val k = keyer()
        k.step(0, true, true)
        k.step(400, true, true)
        assertEquals(Keyer.State.TAIL, k.step(500, wantTx = false, canKey = true).state)
        assertTrue(k.step(700, wantTx = false, canKey = true).toneOn)
        // Speech resumes inside the tail: back to speaking, tone never dropped.
        val resumed = k.step(800, wantTx = true, canKey = true)
        assertEquals(Keyer.State.SPEAKING, resumed.state)
        assertTrue(resumed.toneOn)
    }

    @Test
    fun `tail then release then idle`() {
        val k = keyer()
        k.step(0, true, true)
        k.step(400, true, true)
        k.step(500, false, true) // TAIL since 500
        val release = k.step(900, false, true)
        assertEquals(Keyer.State.RELEASING, release.state)
        assertFalse(release.toneOn)
        assertTrue("radio still keyed for the cable hold time", release.rxDeaf)
        assertEquals(Keyer.State.RELEASING, k.step(1299, false, true).state)
        val idle = k.step(1300, false, true)
        assertEquals(Keyer.State.IDLE, idle.state)
        assertFalse(idle.rxDeaf)
    }

    @Test
    fun `cannot start again during the release dead time`() {
        val k = keyer()
        k.step(0, true, true)
        k.step(400, true, true)
        k.step(500, false, true)
        k.step(900, false, true) // RELEASING
        assertEquals(Keyer.State.RELEASING, k.step(1000, wantTx = true, canKey = true).state)
    }

    @Test
    fun `time out cuts the transmission and needs the talker to stop`() {
        val k = keyer()
        k.step(0, true, true)
        k.step(400, true, true)
        val cut = k.step(10_000, wantTx = true, canKey = true)
        assertTrue(cut.timedOut)
        assertFalse(cut.speechOpen)
        // Even continued speech does not re-open it.
        assertFalse(k.step(10_100, true, true).speechOpen)
        k.step(10_600, true, true) // tail elapsed -> RELEASING
        k.step(11_100, true, true) // IDLE
        assertEquals(Keyer.State.IDLE, k.state)
        // Still talking: refused until the talker stops, then allowed.
        assertEquals(Keyer.State.IDLE, k.step(11_200, wantTx = true, canKey = true).state)
        assertEquals(Keyer.State.IDLE, k.step(11_300, wantTx = false, canKey = true).state)
        assertEquals(Keyer.State.PREROLL, k.step(11_400, wantTx = true, canKey = true).state)
    }

    @Test
    fun `reset drops everything`() {
        val k = keyer()
        k.step(0, true, true)
        k.reset()
        assertEquals(Keyer.State.IDLE, k.state)
        assertFalse(k.step(1, wantTx = false, canKey = true).rxDeaf)
    }

    @Test
    fun `time-out stays latched while the talker keeps talking with an empty queue`() {
        val k = Keyer(timeoutMs = 1_000)
        k.step(0, wantTx = true, canKey = true)
        k.step(400, wantTx = true, canKey = true)
        assertTrue(k.step(1_000, wantTx = true, canKey = true).timedOut)
        var now = 1_000L
        while (now < 6_000) {
            now += 20
            val out = k.step(now, wantTx = false, canKey = true, talking = true)
            assertTrue(out.timedOut)
            assertTrue(out.state != Keyer.State.PREROLL && out.state != Keyer.State.SPEAKING)
        }
        assertFalse(k.step(now + 20, wantTx = false, canKey = true, talking = false).timedOut)
    }

    @Test
    fun `time-out fires when the limit expires during the tail`() {
        val k = Keyer(timeoutMs = 1_000)
        k.step(0, wantTx = true, canKey = true)
        k.step(400, wantTx = true, canKey = true)
        assertTrue(k.step(900, wantTx = false, canKey = true).state == Keyer.State.TAIL)
        val out = k.step(1_050, wantTx = true, canKey = true)
        assertTrue(out.timedOut)
        assertTrue(out.state == Keyer.State.RELEASING)
    }
}
