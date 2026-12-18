package io.github.morphstage.app.browser

/** Which WebView is allowed to see a JavaScript bridge. */
enum class BrowserBoundary {
    MAIN_STAGE,
    ISOLATED_BROWSER,
}

/** Names of native bridges that must never be registered in the isolated browser. */
object ForbiddenIsolatedBridges {
    val names: Set<String> = setOf(
        "MorphStageBridge", "MorphStageNative", "MorphStageAutomation",
        "MorphStageProot", "MorphStageRuntime", "Android", "PhoneControl",
    )
}

/**
 * Physical capability boundary for the isolated browser: it has no bridge registrar and
 * rejects every bridge registration attempt.
 */
class IsolatedBrowserBridgeBoundary {
    private val registered = LinkedHashMap<String, Any>()

    fun registerBridge(name: String, bridge: Any): Boolean {
        require(name.isNotBlank()) { "Bridge name must not be blank" }
        return false
    }

    fun allowsBridge(name: String): Boolean = false
    fun registeredBridgeNames(): Set<String> = emptySet()
    fun hasHostBridges(): Boolean = false
    fun isForbidden(name: String): Boolean = true
    fun canAccess(boundary: BrowserBoundary): Boolean = boundary == BrowserBoundary.ISOLATED_BROWSER && false
    fun bridge(name: String): Any? = null

    companion object {
        const val BRIDGE_COUNT = 0
    }
}

/** Main-stage bridge registry: the only place controlled host bridges can be registered. */
class MainStageBridgeBoundary {
    private val registered = LinkedHashMap<String, Any>()

    fun registerBridge(name: String, bridge: Any): Boolean {
        require(name.isNotBlank()) { "Bridge name must not be blank" }
        if (name !in AllowedMainStageBridges.names) return false
        registered[name] = bridge
        return true
    }

    fun allowsBridge(name: String): Boolean = registered.containsKey(name)
    fun registeredBridgeNames(): Set<String> = registered.keys.toSet()
    fun hasHostBridges(): Boolean = registered.isNotEmpty()
    fun bridge(name: String): Any? = registered[name]
}

object AllowedMainStageBridges {
    val names: Set<String> = setOf(MorphStageBridge.JS_NAME)
}
