package com.atakmap.android.xv.transport

import org.junit.Assert.assertEquals
import org.junit.Test

class SlotSharingTest {
    private val links =
        ChannelLinkGraph().apply { apply(5, listOf(6), emptyList(), emptyList()) }

    @Test
    fun `one channel is SAME_CHANNEL`() {
        assertEquals(SlotSharing.SAME_CHANNEL, SlotSharing.of(5, 5, links))
    }

    @Test
    fun `linked channels are LINKED`() {
        assertEquals(SlotSharing.LINKED, SlotSharing.of(5, 6, links))
    }

    @Test
    fun `separate channels are NONE`() {
        assertEquals(SlotSharing.NONE, SlotSharing.of(5, 7, links))
    }

    @Test
    fun `channel 2 not joined is NONE unless saved onto channel 1`() {
        assertEquals(SlotSharing.NONE, SlotSharing.of(5, -1, links))
        assertEquals(SlotSharing.SAME_CHANNEL, SlotSharing.of(5, -1, links, savedCollision = true))
    }

    @Test
    fun `neither joined is NONE`() {
        assertEquals(SlotSharing.NONE, SlotSharing.of(-1, -1, links))
    }
}
