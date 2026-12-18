package io.github.morphstage.app.browser

import java.net.URI

/**
 * Physical isolation boundary between the Morphable Main Stage WebView and the
 * Isolated Built-in Browser WebView (docs/02-架构/04-接口与鉴权.md §5 & AC-2-01).
 */
enum class StageKind {
    MAIN_STAGE,
    ISOLATED_BROWSER,
}

enum class BridgeCapability {
    PROOT_KERNEL,
    MCP_HUB,
    PHONE_AUTOMATION,
    HARDWARE_SENSORS,
    STATUS_BAR,
    STAGE_METRICS,
    DOM_AUTOMATION,
    USERSCRIPT_GM,
    LOCAL_DEVTOOLS,
}

object WebViewBridgePolicy {
    private val mainStageCapabilities: Set<BridgeCapability> = setOf(
        BridgeCapability.PROOT_KERNEL,
        BridgeCapability.MCP_HUB,
        BridgeCapability.PHONE_AUTOMATION,
        BridgeCapability.HARDWARE_SENSORS,
        BridgeCapability.STATUS_BAR,
        BridgeCapability.STAGE_METRICS,
    )

    private val isolatedBrowserCapabilities: Set<BridgeCapability> = setOf(
        BridgeCapability.DOM_AUTOMATION,
        BridgeCapability.USERSCRIPT_GM,
        BridgeCapability.LOCAL_DEVTOOLS,
    )

    private val allowedLoopbackHosts: Set<String> = setOf("127.0.0.1", "localhost", "::1")

    fun isCapabilityAllowed(stage: StageKind, capability: BridgeCapability): Boolean =
        when (stage) {
            StageKind.MAIN_STAGE -> capability in mainStageCapabilities
            StageKind.ISOLATED_BROWSER -> capability in isolatedBrowserCapabilities
        }

    fun allowedJavascriptInterfaceNames(stage: StageKind): Set<String> =
        when (stage) {
            StageKind.MAIN_STAGE -> setOf(MorphStageBridge.JS_NAME)
            // Isolated browser physically registers ZERO host/PRoot/automation JS bridges.
            StageKind.ISOLATED_BROWSER -> emptySet()
        }

    fun assertInterfaceAllowed(stage: StageKind, interfaceName: String) {
        if (interfaceName !in allowedJavascriptInterfaceNames(stage)) {
            throw SecurityException(
                "Bridge '$interfaceName' is physically forbidden on stage $stage",
            )
        }
    }

    /**
     * Ensures the Main Stage WebView only loads local loopback kernel origins (or about:blank),
     * preventing untrusted remote web pages from accessing MorphStageBridge.
     */
    fun isAllowedMainStageOrigin(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed == "about:blank") return true
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase()?.trim('[', ']') ?: return false
        return host in allowedLoopbackHosts
    }
}
