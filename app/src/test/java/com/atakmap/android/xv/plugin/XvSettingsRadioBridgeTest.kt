package com.atakmap.android.xv.plugin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.atakmap.android.xv.radio.RadioBridgeConfig
import com.atakmap.android.xv.radio.RadioClass
import com.atakmap.android.xv.radio.RadioService
import com.atakmap.android.xv.radio.ToneSpec
import com.atakmap.android.xv.radio.TxMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class XvSettingsRadioBridgeTest {
    private lateinit var settings: XvSettings

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences(XvSettings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        settings = XvSettings { ctx.getSharedPreferences(XvSettings.PREFS_NAME, Context.MODE_PRIVATE) }
    }

    @Test
    fun `defaults are off and ham`() {
        val c = settings.persistedRadioBridge()
        assertFalse(c.enabled)
        assertEquals("B1", c.bridgeId)
        assertEquals(RadioService.P97, c.service)
        assertEquals("", c.stationId)
        assertEquals(60, c.txTimeoutSec)
        assertEquals(60_000L, c.txTimeoutMs())
    }

    @Test
    fun `everything round trips`() {
        val cfg = RadioBridgeConfig(
            enabled = true,
            bridgeId = "B2",
            service = RadioService.P90,
            radioClass = RadioClass.PUBLIC_SAFETY,
            stationId = "UNIT-7",
            channelLabel = "151.625",
            tone = ToneSpec.Ctcss(110.9),
            txMode = TxMode.CONTROL_OPERATOR,
            radioChannel = "Support-Radio",
            netName = "Example Club Net",
            txTimeoutSec = 90,
        )
        settings.persistRadioBridge(cfg)
        assertEquals(cfg, settings.persistedRadioBridge())
    }

    @Test
    fun `a classifier that does not belong to the service is reset on read`() {
        settings.persistRadioBridge(RadioBridgeConfig(service = RadioService.P97, radioClass = RadioClass.MARINE))
        assertEquals(RadioClass.AMATEUR, settings.persistedRadioBridge().radioClass)
    }

    @Test
    fun `timeout is clamped to the supported range on read and use`() {
        settings.persistRadioBridge(RadioBridgeConfig(txTimeoutSec = 5))
        assertEquals(30, settings.persistedRadioBridge().txTimeoutSec)
        assertEquals(180_000L, RadioBridgeConfig(txTimeoutSec = 9999).txTimeoutMs())
    }

    @Test
    fun `blocker explains what is missing`() {
        val base = RadioBridgeConfig(service = RadioService.P97, radioChannel = "Radio")
        assertEquals("Enter your call sign", base.blocker())
        assertNull(base.copy(stationId = "AA0AA").blocker())
        assertNotNull(base.copy(radioChannel = "", stationId = "AA0AA").blocker())
        assertNull(RadioBridgeConfig(service = RadioService.P95B, radioChannel = "Radio").blocker())
    }
}
