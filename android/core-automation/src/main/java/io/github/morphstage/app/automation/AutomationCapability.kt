package io.github.morphstage.app.automation

/** Capability flags exposed by the Stage 0 automation module. */
data class AutomationCapabilities(
    val accessibility: Boolean = false,
    val shizukuOrAdb: Boolean = false,
    val foregroundService: Boolean = false,
    val sensitiveHandoff: Boolean = false,
) {
    val anyEnabled: Boolean get() = accessibility || shizukuOrAdb || foregroundService || sensitiveHandoff
}

/** Stage 0 automation shell. It stays disabled by default and is never a startup precondition. */
interface AutomationCapability {
    val moduleName: String
    val isEnabled: Boolean
    val isAvailable: Boolean
    fun capabilities(): AutomationCapabilities
    fun status(): AutomationStatus
}

data class AutomationStatus(
    val moduleName: String,
    val enabled: Boolean,
    val available: Boolean,
    val degraded: Boolean,
    val reason: String,
    val capabilities: AutomationCapabilities,
)

/** Explicit, independently disableable controller. Disabling it has no effect on the stage/chat. */
interface DegradedAutomationController : AutomationCapability {
    fun enable(): AutomationStatus
    fun disable(reason: String = "disabled by user"): AutomationStatus
    fun markUnavailable(reason: String): AutomationStatus
    fun markAvailable(reason: String = "automation available"): AutomationStatus = disable(reason)
}
