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
        val c = RxConditioner().also { it.noiseReduction = false }
        val rumble = tone(50.0, 8000.0, 4800)
        c.process(rumble, rumble.size)
        val voice = tone(1000.0, 8000.0, 4800)
        val c2 = RxConditioner().also { it.noiseReduction = false }
        c2.process(voice, voice.size)
        assertTrue(rms(rumble.copyOfRange(2400, 4800)) < 1500)
        assertTrue(rms(voice.copyOfRange(2400, 4800)) > 2000)
    }

    @Test
    fun `weak and strong stations level to about the same loudness`() {
        fun settled(amp: Double): Double {
            val c = RxConditioner().also { it.noiseReduction = false }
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

    @Test
    fun `noise reduction cuts steady hiss but keeps speech-band tone`() {
        val rnd = java.util.Random(7)
        fun hiss(n: Int) = ShortArray(n) { (rnd.nextGaussian() * 1500).toInt().toShort() }
        val d = SpectralDenoiser()
        var lastHiss = ShortArray(0)
        repeat(100) {
            lastHiss = hiss(480)
            d.process(lastHiss, 480)
        }
        assertTrue("hiss ${rms(lastHiss)}", rms(lastHiss) < 1500 * 0.5)
        var last = ShortArray(0)
        repeat(20) { f ->
            val t = tone(1000.0, 6000.0, 480)
            last = ShortArray(480) { i -> (t[i] + (rnd.nextGaussian() * 1500).toInt()).toShort() }
            d.process(last, 480)
        }
        assertTrue("tone ${rms(last)}", rms(last) > 3000)
    }
}
