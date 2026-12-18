package com.atakmap.android.xv.plugin

import com.atakmap.android.xv.plugin.RadioChannelPin.Displaced
import com.atakmap.android.xv.plugin.RadioChannelPin.Slots
import com.atakmap.android.xv.radio.RadioBridgeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioChannelPinTest {
    @Test
    fun `pinned only when on with a channel`() {
        val on = RadioBridgeConfig(enabled = true, radioChannel = " Radio ")
        assertEquals("Radio", RadioChannelPin.pinned(on))
        assertNull(RadioChannelPin.pinned(on.copy(enabled = false)))
        assertNull(RadioChannelPin.pinned(on.copy(radioChannel = " ")))
    }

    @Test
    fun `the slot holding the radio channel cannot be changed, the other can`() {
        assertFalse(RadioChannelPin.mayChange("Radio", "radio"))
        assertTrue(RadioChannelPin.mayChange("Radio", "Ops"))
        assertTrue(RadioChannelPin.mayChange(null, "Radio"))
    }

    @Test
    fun `placed on channel 2 it displaces channel 2 and remembers it`() {
        val p = RadioChannelPin.place("Radio", 2, Slots("Ops", "Medical"), null, "Lobby")
        assertEquals(Slots("Ops", "Radio"), p.slots)
        assertEquals(Displaced(2, "Medical"), p.displaced)
    }

    @Test
    fun `placed on channel 1 it displaces channel 1`() {
        val p = RadioChannelPin.place("Radio", 1, Slots("Ops", null), null, "Lobby")
        assertEquals(Slots("Radio", null), p.slots)
        assertEquals(Displaced(1, "Ops"), p.displaced)
    }

    @Test
    fun `moving to the other slot exchanges when both are filled`() {
        val p = RadioChannelPin.place("Radio", 1, Slots("Ops", "Radio"), Displaced(2, "Medical"), "Lobby")
        assertEquals(Slots("Radio", "Ops"), p.slots)
        assertTrue(p.viaSwap)
        assertEquals(Displaced(2, "Medical"), p.displaced)
    }

    @Test
    fun `moving from channel 1 to an empty channel 2 never leaves channel 1 blank`() {
        val p = RadioChannelPin.place("Radio", 2, Slots("Radio", null), Displaced(1, "Ops"), "Lobby")
        assertEquals(Slots("Ops", "Radio"), p.slots)
        val q = RadioChannelPin.place("Radio", 2, Slots("Radio", null), null, "Lobby")
        assertEquals(Slots("Lobby", "Radio"), q.slots)
    }

    @Test
    fun `already in place changes nothing, also after a swap by the operator`() {
        val s = Slots("Radio", "Ops")
        assertEquals(s, RadioChannelPin.place("Radio", 1, s, null, "Lobby").slots)
        assertEquals(2, RadioChannelPin.slotOf("Radio", Slots("Ops", "Radio")))
    }

    @Test
    fun `release restores what was displaced into the radio's slot`() {
        assertEquals(Slots("Ops", "Medical"), RadioChannelPin.release("Radio", Slots("Ops", "Radio"), Displaced(2, "Medical")))
        assertEquals(Slots("Ops", null), RadioChannelPin.release("Radio", Slots("Ops", "Radio"), Displaced(2, "")))
        assertEquals(Slots("Ops", "Medical"), RadioChannelPin.release("Radio", Slots("Radio", "Medical"), Displaced(1, "Ops")))
    }
}
