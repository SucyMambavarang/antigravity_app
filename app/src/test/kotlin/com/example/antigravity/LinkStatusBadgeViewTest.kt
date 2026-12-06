package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkStatusBadgeViewTest {

    @Test
    fun `T5-BADGE-01 clampDragTranslation keeps badge strictly inside parent container bounds`() {
        // Badge positioned at top-right: left=900, top=100, size=140x48 inside 1080x2400 parent
        val (leftClampedX, topClampedY) = LinkStatusBadgeView.clampDragTranslation(
            targetTransX = -2000f,
            targetTransY = -500f,
            viewLeft = 900,
            viewTop = 100,
            viewWidth = 140,
            viewHeight = 48,
            parentWidth = 1080,
            parentHeight = 2400
        )
        assertEquals(-900f, leftClampedX, 0.01f)
        assertEquals(-100f, topClampedY, 0.01f)

        val (rightClampedX, bottomClampedY) = LinkStatusBadgeView.clampDragTranslation(
            targetTransX = 500f,
            targetTransY = 5000f,
            viewLeft = 900,
            viewTop = 100,
            viewWidth = 140,
            viewHeight = 48,
            parentWidth = 1080,
            parentHeight = 2400
        )
        assertEquals(40f, rightClampedX, 0.01f)
        assertEquals(2252f, bottomClampedY, 0.01f)

        // Unmeasured parent falls back cleanly without distortion
        val (passX, passY) = LinkStatusBadgeView.clampDragTranslation(
            targetTransX = 12f,
            targetTransY = -8f,
            viewLeft = 0,
            viewTop = 0,
            viewWidth = 0,
            viewHeight = 0,
            parentWidth = 0,
            parentHeight = 0
        )
        assertEquals(12f, passX, 0.01f)
        assertEquals(-8f, passY, 0.01f)
    }

    @Test
    fun `formatCompactTraffic handles zero, activeTunnels boundary at 2047 vs 2048 Bps, and MBps`() {
        val base = LinkSnapshot(
            kind = LinkKind.WIRED,
            endpointHost = "127.0.0.1",
            rttMs = 3L,
            activeTunnels = 0,
            speedBps = 0L,
            bridgePort = 8765,
            timestampMs = 0L
        )
        assertEquals("", LinkStatusBadgeView.formatCompactTraffic(base))
        assertEquals(" · 2路", LinkStatusBadgeView.formatCompactTraffic(base.copy(speedBps = 2047L, activeTunnels = 2)))
        assertEquals("", LinkStatusBadgeView.formatCompactTraffic(base.copy(speedBps = 2047L, activeTunnels = 0)))
        assertEquals(" · 2KB/s", LinkStatusBadgeView.formatCompactTraffic(base.copy(speedBps = 2048L, activeTunnels = 2)))
        assertEquals(" · 1.5MB/s", LinkStatusBadgeView.formatCompactTraffic(base.copy(speedBps = (1.5 * 1024 * 1024).toLong())))
    }

    @Test
    fun `formatBadgeState renders distinct icons and stroke colors for all LinkKind values`() {
        val wired = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.WIRED, "127.0.0.1", rttMs = 2L, activeTunnels = 1, speedBps = 4096L, bridgePort = 8765)
        )
        assertTrue(wired.text.contains("有线") && wired.text.contains("2ms") && wired.text.contains("4KB/s"))
        assertEquals("#22C55E", wired.strokeHex)

        val wireless = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.WIRELESS, "192.168.8.101", rttMs = 6L, bridgePort = 8765)
        )
        assertTrue(wireless.text.contains("无线") && wireless.text.contains("6ms"))
        assertEquals("#22C55E", wireless.strokeHex)

        val remote = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.REMOTE_LAN, "10.8.0.5", rttMs = 15L, bridgePort = 8765)
        )
        assertTrue(remote.text.contains("组网"))
        assertEquals("#10B981", remote.strokeHex)

        val cloud = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.CLOUD, "", rttMs = null, bridgePort = 8765)
        )
        assertTrue(cloud.text.contains("云端直连"))
        assertEquals("#38BDF8", cloud.strokeHex)

        val offline = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.OFFLINE, "", rttMs = null, bridgePort = 8765)
        )
        assertEquals("🔴 网络断开", offline.text)
        assertEquals("#EF4444", offline.strokeHex)
        assertFalse(offline.text.contains("ms"))
    }
}
