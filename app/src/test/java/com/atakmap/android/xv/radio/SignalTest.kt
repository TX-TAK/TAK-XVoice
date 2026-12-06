package com.atakmap.android.xv.radio

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalTest {
    @Test
    fun `level of silence and a half scale square wave`() {
        assertEquals(-120.0, levelDb(ShortArray(100)), 0.001)
        val half = ShortArray(100) { if (it % 2 == 0) 16384 else -16384 }
        assertEquals(-6.02, levelDb(half), 0.05)
    }

    @Test
    fun `keep alive tone is at the configured level and frequency`() {
        val tone = KeepAliveTone(sampleRate = 48_000, hz = 18_000.0, level = 0.06)
        val pcm = ShortArray(4800)
        tone.fill(pcm)
        val peak = pcm.maxOf { abs(it.toInt()) }
        assertEquals(0.06 * Short.MAX_VALUE, peak.toDouble(), 40.0)
        var crossings = 0
        for (i in 1 until pcm.size) if ((pcm[i - 1] < 0) != (pcm[i] < 0)) crossings++
        // 18 kHz over 0.1 s -> about 3600 crossings.
        assertEquals(3600.0, crossings.toDouble(), 60.0)
    }

    @Test
    fun `keep alive tone is phase continuous across frames and clips safely`() {
        val a = KeepAliveTone()
        val whole = ShortArray(960)
        a.fill(whole)
        val b = KeepAliveTone()
        val p1 = ShortArray(480)
        val p2 = ShortArray(480)
        b.fill(p1)
        b.fill(p2)
        for (i in 0 until 480) assertEquals(whole[480 + i].toInt(), p2[i].toInt())
        val loud = ShortArray(100) { Short.MAX_VALUE }
        KeepAliveTone(level = 0.5).mixInto(loud)
        assertTrue(loud.all { it <= Short.MAX_VALUE })
    }

    @Test
    fun `squelch opens on traffic and closes after the hang`() {
        val sq = Squelch()
        for (t in 0 until 10) assertFalse(sq.update(-68.0, t * 20L))
        assertTrue(sq.update(-35.0, 200))
        assertTrue(sq.update(-68.0, 400)) // inside hang
        assertTrue(sq.update(-68.0, 600)) // 400 ms exactly: still open
        assertFalse(sq.update(-68.0, 601))
    }

    @Test
    fun `squelch ignores a level below the absolute minimum even on a very quiet floor`() {
        val sq = Squelch()
        sq.update(-110.0, 0)
        assertFalse(sq.update(-70.0, 20))
    }

    @Test
    fun `squelch learns a higher noise floor`() {
        val sq = Squelch()
        sq.update(-68.0, 0)
        val start = sq.floorDb
        // A steady -52 dBFS hiss is below the open threshold (-51) so it never opens the squelch,
        // and the tracked floor creeps up toward it.
        var t = 0L
        repeat(1000) {
            t += 20
            assertFalse(sq.update(-52.0, t))
        }
        assertTrue(sq.floorDb > start + 10.0)
        assertTrue(sq.floorDb <= -52.0)
        // Traffic well above the learned floor still opens it.
        assertTrue(sq.update(-30.0, t + 20))
    }

    @Test
    fun `station id timer`() {
        val none = StationIdTimer(null)
        none.onTransmit(0)
        assertFalse(none.idDue(10_000_000))
        assertFalse(none.endIdDue())

        val t = StationIdTimer(600_000)
        assertFalse(t.idDue(0))
        t.onTransmit(1_000)
        assertFalse(t.idDue(500_000))
        assertTrue(t.idDue(601_000))
        assertTrue(t.endIdDue())
        t.markIdSent(601_000)
        assertFalse(t.idDue(700_000))
        assertFalse(t.endIdDue())
        t.onTransmit(800_000)
        assertTrue(t.endIdDue())
    }
}
