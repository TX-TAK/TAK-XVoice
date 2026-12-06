package com.atakmap.android.xv.transport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelLinkGraphTest {
    @Test
    fun `same channel shares audio, unjoined never does`() {
        val g = ChannelLinkGraph()
        assertTrue(g.shareAudio(5, 5))
        assertFalse(g.shareAudio(-1, -1))
        assertFalse(g.shareAudio(-1, 5))
        assertFalse(g.shareAudio(5, 6))
    }

    @Test
    fun `full link list links both directions`() {
        val g = ChannelLinkGraph()
        g.apply(channelId = 5, links = listOf(6), linksAdd = emptyList(), linksRemove = emptyList())
        assertTrue(g.shareAudio(5, 6))
        assertTrue(g.shareAudio(6, 5))
    }

    @Test
    fun `links are transitive like the server`() {
        val g = ChannelLinkGraph()
        g.apply(5, listOf(6), emptyList(), emptyList())
        g.apply(6, listOf(5, 7), emptyList(), emptyList())
        assertTrue(g.shareAudio(5, 7))
    }

    @Test
    fun `deltas add and remove links`() {
        val g = ChannelLinkGraph()
        g.apply(5, emptyList(), linksAdd = listOf(6), linksRemove = emptyList())
        assertTrue(g.shareAudio(5, 6))
        g.apply(6, emptyList(), linksAdd = emptyList(), linksRemove = listOf(5))
        assertFalse(g.shareAudio(5, 6))
    }

    @Test
    fun `full list replaces earlier links`() {
        val g = ChannelLinkGraph()
        g.apply(5, listOf(6), emptyList(), emptyList())
        g.apply(5, listOf(7), emptyList(), emptyList())
        assertFalse(g.shareAudio(5, 6))
        assertTrue(g.shareAudio(5, 7))
    }

    @Test
    fun `update with no link fields leaves links alone`() {
        val g = ChannelLinkGraph()
        g.apply(5, listOf(6), emptyList(), emptyList())
        g.apply(5, emptyList(), emptyList(), emptyList()) // rename / permission update
        assertTrue(g.shareAudio(5, 6))
    }

    @Test
    fun `removed channel and clear drop links`() {
        val g = ChannelLinkGraph()
        g.apply(5, listOf(6, 7), emptyList(), emptyList())
        g.remove(6)
        assertFalse(g.shareAudio(5, 6))
        assertTrue(g.shareAudio(5, 7))
        g.clear()
        assertFalse(g.shareAudio(5, 7))
    }
}
