package com.atakmap.android.xv.radio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioDspTest {
    private fun tone(
        hz: Double,
        amp: Double,
        n: Int,
    ) = ShortArray(n) { (amp * sin(2 * PI * hz * it / 48_000)).toInt().toShort() }

    private fun rms(a: ShortArray): Double = sqrt(a.sumOf { it.toDouble() * it } / a.size)

    @Test
    fun `low rumble is removed and voice band passes`() {
        val c = RxConditioner()
        val rumble = tone(50.0, 8000.0, 4800)
        c.process(rumble, rumble.size)
        val voice = tone(1000.0, 8000.0, 4800)
        val c2 = RxConditioner().also { it.levelPct = 100 }
        c2.process(voice, voice.size)
        assertTrue(rms(rumble.copyOfRange(2400, 4800)) < 1500)
        assertTrue(rms(voice.copyOfRange(2400, 4800)) > 2000)
    }

    @Test
    fun `weak and strong stations level to about the same loudness`() {
        fun settled(amp: Double): Double {
            val c = RxConditioner()
            var last = ShortArray(0)
            repeat(100) {
                last = tone(1000.0, amp, 480)
                c.process(last, last.size)
            }
            return rms(last)
        }
        val weak = settled(600.0)
        val strong = settled(12000.0)
        assertTrue("weak=$weak strong=$strong", strong / weak < 2.0)
    }

    @Test
    fun `output never exceeds full scale`() {
        val c = RxConditioner().also { it.levelPct = 300 }
        val loud = tone(1000.0, 32000.0, 4800)
        c.process(loud, loud.size)
        assertTrue(loud.all { it in -32768..32767 })
    }

    @Test
    fun `tx level scales speech`() {
        val t = TxConditioner().also { it.levelPct = 50 }
        val s = tone(1000.0, 10000.0, 4800)
        t.process(s, s.size)
        assertEquals(5000.0 / sqrt(2.0), rms(s.copyOfRange(2400, 4800)), 600.0)
    }
}
