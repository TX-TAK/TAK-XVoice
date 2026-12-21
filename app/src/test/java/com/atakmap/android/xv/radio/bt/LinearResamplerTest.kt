package com.atakmap.android.xv.radio.bt

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinearResamplerTest {
    @Test
    fun `48 to 32 kHz gives two samples for every three over a stream`() {
        val r = LinearResampler(48_000, 32_000)
        var total = 0
        repeat(100) { total += r.process(ShortArray(480)).size }
        assertTrue("got $total", abs(total - 32_000) <= 2)
    }

    @Test
    fun `32 to 48 kHz gives three samples for every two over a stream`() {
        val r = LinearResampler(32_000, 48_000)
        var total = 0
        repeat(250) { total += r.process(ShortArray(128)).size }
        assertTrue("got $total", abs(total - 48_000) <= 2)
    }

    @Test
    fun `a steady level passes through unchanged`() {
        for ((a, b) in listOf(48_000 to 32_000, 32_000 to 48_000)) {
            val r = LinearResampler(a, b)
            r.process(ShortArray(64) { 5_000 })
            val out = r.process(ShortArray(64) { 5_000 })
            assertTrue(out.all { it.toInt() == 5_000 })
        }
    }

    @Test
    fun `a 1 kHz tone keeps its frequency and level`() {
        val r = LinearResampler(48_000, 32_000)
        val inp = ShortArray(4_800) { (10_000 * sin(2 * PI * 1_000 * it / 48_000)).toInt().toShort() }
        val out = r.process(inp).drop(64)
        // Count rising zero crossings: 1 kHz over the remaining samples at 32 kHz.
        val crossings = out.zipWithNext().count { (x, y) -> x < 0 && y >= 0 }
        assertEquals(out.size / 32, crossings, 1)
        assertTrue(out.maxOf { it.toInt() } in 9_000..10_000)
    }

    private fun assertEquals(
        expected: Int,
        actual: Int,
        slack: Int,
    ) = assertTrue("expected $expected, got $actual", abs(expected - actual) <= slack)
}
