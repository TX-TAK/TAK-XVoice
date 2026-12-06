package com.atakmap.android.xv.plugin

import com.atakmap.android.xv.radio.RadioBridgeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondarySlotLockTest {
    private val on = RadioBridgeConfig(enabled = true, radioChannel = " Radio ")

    @Test
    fun `locked only when enabled with a channel`() {
        assertEquals("Radio", SecondarySlotLock.lockedChannel(on))
        assertNull(SecondarySlotLock.lockedChannel(on.copy(enabled = false)))
        assertNull(SecondarySlotLock.lockedChannel(on.copy(radioChannel = "  ")))
    }

    @Test
    fun `lock overrides the stored channel and the stored one returns when unlocked`() {
        assertEquals("Radio", SecondarySlotLock.effective("Ops", "Radio"))
        assertEquals("Radio", SecondarySlotLock.effective(null, "Radio"))
        assertEquals("Ops", SecondarySlotLock.effective("Ops", null))
        assertNull(SecondarySlotLock.effective(null, null))
    }

    @Test
    fun `changes and swaps are refused only while locked`() {
        assertFalse(SecondarySlotLock.mayChange("Radio"))
        assertTrue(SecondarySlotLock.mayChange(null))
        assertNotNull(SecondarySlotLock.swapRefusal("Radio"))
        assertNull(SecondarySlotLock.swapRefusal(null))
    }

    @Test
    fun `retarget needed when the effective channel changes`() {
        assertTrue(SecondarySlotLock.needsRetarget("Ops", "Radio"))
        assertTrue(SecondarySlotLock.needsRetarget("Radio", null))
        assertFalse(SecondarySlotLock.needsRetarget("Radio", "radio"))
        assertFalse(SecondarySlotLock.needsRetarget(null, null))
    }
}
