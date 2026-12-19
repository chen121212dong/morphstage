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
    private val forbiddenIsolatedSchemes: Set<String> = setOf("file", "content", "javascript", "data")
    private val forbiddenIsolatedHosts: Set<String> = setOf(
        "localhost", "localhost.localdomain", "ip6-localhost", "ip6-loopback",
        "0.0.0.0", "::1", "::", "::ffff:127.0.0.1",
    )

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

    /**
     * Checks a URL against the exact kernel origin (scheme + host + port) of the currently
     * configured kernel client. This blocks other services bound to 127.0.0.1 and keeps the
     * main stage safe when the kernel origin changes (e.g. a future remote kernel on L4).
     */
    fun isAllowedMainStageUrl(rawUrl: String, kernelStageUrl: String?): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed == "about:blank") return true
        val kernel = normalizeOrigin(kernelStageUrl) ?: return false
        val candidate = normalizeOrigin(trimmed) ?: return false
        return candidate == kernel
    }

    /**
     * True when an URL is forbidden inside the isolated browser: loopback/local kernel hosts,
     * wildcard bind hosts, and local schemes that could read host files or execute script.
     */
    fun isForbiddenIsolatedUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.equals("about:blank", ignoreCase = true)) return false
        // Tolerate scheme-relative or malformed strings conservatively: block them.
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return true
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme in forbiddenIsolatedSchemes) return true
        if (scheme != "http" && scheme != "https") return true
        val host = (uri.host ?: return true).lowercase().trimStart('[').trimEnd(']').trimEnd('.')
        if (host.isEmpty()) return true
        if (host in forbiddenIsolatedHosts) return true
        if (host.endsWith(".localhost") || host.endsWith(".localhost.localdomain")) return true
        if (host.startsWith("127.") || host == "0.0.0.0") return true
        return false
    }

    /** Extracts "scheme://host:port" with a normalized default port. */
    fun normalizeOrigin(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = (uri.host ?: return null).lowercase().trimStart('[').trimEnd(']')
        val cleanHost = host.trimEnd('.').ifEmpty { return null }
        val port = if (uri.port > 0) uri.port else when (scheme) {
            "http", "ws" -> 80
            "https", "wss" -> 443
            else -> -1
        }
        if (port <= 0) return null
        return "$scheme://$cleanHost:$port"
    }
}
