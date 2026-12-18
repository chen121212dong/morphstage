package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StartupMetricsTrackerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun recordsMeasuredPhasesAndDeviceBaselineWithoutAssumedThresholds() {
        var now = 1000L
        val tracker = StartupMetricsTracker(clock = { now })
        tracker.record(StartupPhase.PROOT_START, 250, "test-clock")
        now += 100
        val start = tracker.start()
        now += 400
        tracker.end(StartupPhase.NODE_READY, start)
        tracker.record(StartupPhase.WEBVIEW_LOAD, 700)
        tracker.record(StartupPhase.WEBVIEW_HOT_RELOAD, 120)

        assertEquals(250L, tracker.latest(StartupPhase.PROOT_START)!!.durationMs)
        assertEquals(400L, tracker.latest(StartupPhase.NODE_READY)!!.durationMs)
        assertEquals(650L, tracker.coldStartTotalMs())
        tracker.setDeviceBaseline(DeviceBaseline("vivo", "V2309A", "15", 35, "OriginOS 5", 120f, "0.1.0-stage0"))

        val json = tracker.toJson()
        assertTrue(json.contains("\"phase\":\"proot_start\""))
        assertTrue(json.contains("\"phase\":\"node_ready\""))
        assertTrue(json.contains("\"phase\":\"webview_load\""))
        assertTrue(json.contains("\"phase\":\"webview_hot_reload\""))
        assertTrue(json.contains("\"refreshRateHz\":120.0"))
        assertTrue(json.contains("\"thresholdAssumed\":false"))
        assertNull(tracker.latest(StartupPhase.NODE_READY)?.takeIf { it.durationMs < 0 })
    }

    @Test fun negativeDurationsAreClampedAndMissingColdStartIsNull() {
        val tracker = StartupMetricsTracker(clock = { 100L })
        tracker.record(StartupPhase.WEBVIEW_LOAD, -50)
        assertEquals(0L, tracker.latest(StartupPhase.WEBVIEW_LOAD)!!.durationMs)
        assertNull(tracker.coldStartTotalMs())
        assertTrue(tracker.toJson().contains("\"coldStartTotalMs\":null"))
    }
}
