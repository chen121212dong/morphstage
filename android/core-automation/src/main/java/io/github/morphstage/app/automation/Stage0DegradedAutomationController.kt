package io.github.morphstage.app.automation

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stage 0 implementation: every automation capability is unavailable/degraded, so the
 * module compiles, ships, and can be toggled independently. Enabling only flips the
 * status flag; actual accessibility/Shizuku work is reserved for Stage 3.
 */
class Stage0DegradedAutomationController(
    private val stage3ActivationHook: (() -> AutomationCapabilities)? = null,
) : DegradedAutomationController {
    override val moduleName: String = "core-automation"
    private val enabledFlag = AtomicBoolean(false)
    @Volatile private var available: Boolean = true
    @Volatile private var reason: String = "stage 0 shell: automation is reserved for stage 3"
    private val listeners = CopyOnWriteArrayList<(AutomationStatus) -> Unit>()

    override val isEnabled: Boolean get() = enabledFlag.get()
    override val isAvailable: Boolean get() = available

    override fun capabilities(): AutomationCapabilities {
        if (!enabledFlag.get() || !available) return AutomationCapabilities()
        return runCatching { stage3ActivationHook?.invoke() ?: AutomationCapabilities() }
            .getOrElse { AutomationCapabilities() }
    }

    override fun status(): AutomationStatus = AutomationStatus(
        moduleName = moduleName,
        enabled = enabledFlag.get(),
        available = available,
        degraded = true,
        reason = reason,
        capabilities = capabilities(),
    )

    override fun enable(): AutomationStatus {
        enabledFlag.set(true)
        reason = "stage 0 shell: enabled flag set; stage 3 capabilities remain inactive"
        return notifyListeners()
    }

    override fun disable(reason: String): AutomationStatus {
        enabledFlag.set(false)
        this.reason = reason
        return notifyListeners()
    }

    override fun markUnavailable(reason: String): AutomationStatus {
        available = false
        enabledFlag.set(false)
        this.reason = reason
        return notifyListeners()
    }

    override fun markAvailable(reason: String): AutomationStatus {
        available = true
        enabledFlag.set(false)
        this.reason = reason
        return notifyListeners()
    }

    fun addListener(listener: (AutomationStatus) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (AutomationStatus) -> Unit) { listeners.remove(listener) }

    private fun notifyListeners(): AutomationStatus {
        val s = status()
        listeners.forEach { runCatching { it(s) } }
        return s
    }
}
