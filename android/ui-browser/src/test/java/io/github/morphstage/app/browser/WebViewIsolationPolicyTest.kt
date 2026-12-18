package io.github.morphstage.app.browser

import io.github.morphstage.app.runtime.DiagnosticsLogger
import io.github.morphstage.app.runtime.StartupMetricsTracker
import io.github.morphstage.app.runtime.StartupPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebViewIsolationPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isolatedBrowserPhysicallyForbidsAllHostBridges() {
        val isolated = IsolatedBrowserBridgeBoundary()

        for (forbidden in ForbiddenIsolatedBridges.names) {
            assertFalse("Isolated browser must reject $forbidden", isolated.registerBridge(forbidden, Any()))
            assertFalse(isolated.allowsBridge(forbidden))
            assertTrue(isolated.isForbidden(forbidden))
            assertNull(isolated.bridge(forbidden))
        }
        assertFalse(isolated.registerBridge("CustomHostBridge", Any()))
        assertTrue(isolated.registeredBridgeNames().isEmpty())
        assertFalse(isolated.hasHostBridges())

        assertFalse(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.PROOT_KERNEL))
        assertFalse(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.MCP_HUB))
        assertFalse(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.PHONE_AUTOMATION))
        assertFalse(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.HARDWARE_SENSORS))

        assertTrue(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.DOM_AUTOMATION))
        assertTrue(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.USERSCRIPT_GM))
        assertTrue(WebViewBridgePolicy.isCapabilityAllowed(StageKind.ISOLATED_BROWSER, BridgeCapability.LOCAL_DEVTOOLS))

        try {
            WebViewBridgePolicy.assertInterfaceAllowed(StageKind.ISOLATED_BROWSER, MorphStageBridge.JS_NAME)
            fail("Expected SecurityException when attaching MorphStageBridge to isolated browser")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun mainStageBoundaryAllowsOnlyControlledMorphStageBridgeAndLoopbackOrigins() {
        val mainBoundary = MainStageBridgeBoundary()
        val dummyBridge = Any()

        assertTrue(mainBoundary.registerBridge(MorphStageBridge.JS_NAME, dummyBridge))
        assertTrue(mainBoundary.allowsBridge(MorphStageBridge.JS_NAME))
        assertTrue(mainBoundary.hasHostBridges())
        assertFalse(mainBoundary.registerBridge("ArbitraryUnapprovedBridge", Any()))
        assertEquals(setOf(MorphStageBridge.JS_NAME), mainBoundary.registeredBridgeNames())

        assertTrue(WebViewBridgePolicy.isAllowedMainStageOrigin("http://127.0.0.1:18765/stage/"))
        assertTrue(WebViewBridgePolicy.isAllowedMainStageOrigin("http://localhost:18765/stage/index.html"))
        assertTrue(WebViewBridgePolicy.isAllowedMainStageOrigin("about:blank"))

        assertFalse(WebViewBridgePolicy.isAllowedMainStageOrigin("https://evil.example.com/"))
        assertFalse(WebViewBridgePolicy.isAllowedMainStageOrigin("http://192.168.1.5:18765/stage/"))
        assertFalse(WebViewBridgePolicy.isAllowedMainStageOrigin("file:///etc/passwd"))
        assertFalse(WebViewBridgePolicy.isAllowedMainStageOrigin("javascript:alert(1)"))
    }

    @Test
    fun morphStageBridgeMatchesDefaultStageJsContractAndRecordsMetrics() {
        val logger = DiagnosticsLogger(tempFolder.newFolder("diag"))
        val metrics = StartupMetricsTracker(logger)
        var statusBarDark: Boolean? = null
        var reloadTriggered = false

        val bridge = MorphStageBridge(
            kernelClientProvider = { null },
            logger = logger,
            metrics = metrics,
            onStageReload = { reloadTriggered = true },
            onStatusBarStyleChanged = { statusBarDark = it },
        )

        val pingJson = bridge.ping()
        assertTrue(pingJson.contains("\"pong\":true") || pingJson.contains("MorphStageBridge"))

        bridge.setStatusBarStyle(true)
        assertEquals(true, statusBarDark)

        bridge.reportStageReady(128L)
        assertEquals(128L, metrics.latest(StartupPhase.WEBVIEW_LOAD)?.durationMs)

        bridge.reportHotReload(37L)
        assertEquals(37L, metrics.latest(StartupPhase.WEBVIEW_HOT_RELOAD)?.durationMs)

        bridge.requestStageReload()
        assertTrue(reloadTriggered)
    }

    @Test
    fun selectsHighestRefreshRateMatchingCurrentResolution() {
        val modes = listOf(
            DisplayModeCandidate(modeId = 1, physicalWidth = 1260, physicalHeight = 2800, refreshRateHz = 60f),
            DisplayModeCandidate(modeId = 2, physicalWidth = 1260, physicalHeight = 2800, refreshRateHz = 120f),
            DisplayModeCandidate(modeId = 3, physicalWidth = 1260, physicalHeight = 2800, refreshRateHz = 144f),
            DisplayModeCandidate(modeId = 4, physicalWidth = 1080, physicalHeight = 2400, refreshRateHz = 165f),
        )

        val selected = EdgeToEdgeDisplayController.selectHighestRefreshRateModeId(
            modes = modes,
            currentWidth = 1260,
            currentHeight = 2800,
        )
        assertEquals(3, selected)
    }
}
