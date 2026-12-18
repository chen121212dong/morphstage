package io.github.morphstage.app.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DegradedAutomationControllerTest {

    @Test
    fun stage0DefaultsToDisabledAndDegradedWithZeroCapabilities() {
        val controller = Stage0DegradedAutomationController()
        val status = controller.status()

        assertEquals("core-automation", controller.moduleName)
        assertFalse(controller.isEnabled)
        assertTrue(controller.isAvailable)
        assertTrue(status.degraded)
        assertFalse(status.enabled)
        assertFalse(status.capabilities.anyEnabled)
    }

    @Test
    fun togglingEnableDisableAndUnavailableNotifiesListenersWithoutBlocking() {
        val observed = mutableListOf<AutomationStatus>()
        val controller = Stage0DegradedAutomationController()
        controller.addListener { observed.add(it) }

        val enabledStatus = controller.enable()
        assertTrue(enabledStatus.enabled)
        assertTrue(enabledStatus.degraded)
        assertFalse(enabledStatus.capabilities.anyEnabled)

        val disabledStatus = controller.disable("user disabled automation")
        assertFalse(disabledStatus.enabled)
        assertEquals("user disabled automation", disabledStatus.reason)

        val unavailableStatus = controller.markUnavailable("accessibility service revoked")
        assertFalse(unavailableStatus.available)
        assertFalse(unavailableStatus.enabled)
        assertEquals("accessibility service revoked", unavailableStatus.reason)
        assertEquals(3, observed.size)
    }

    @Test
    fun stage3HookRemainsInactiveWhenDisabledOrUnavailable() {
        val controller = Stage0DegradedAutomationController(
            stage3ActivationHook = { AutomationCapabilities(accessibility = true, sensitiveHandoff = true) },
        )

        assertFalse(controller.capabilities().anyEnabled)
        controller.enable()
        assertTrue(controller.capabilities().accessibility)
        assertTrue(controller.capabilities().sensitiveHandoff)

        controller.markUnavailable("originos killed accessibility")
        assertFalse(controller.capabilities().anyEnabled)
    }
}
