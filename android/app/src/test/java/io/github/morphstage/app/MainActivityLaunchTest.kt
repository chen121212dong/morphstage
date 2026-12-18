package io.github.morphstage.app

import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityLaunchTest {
    @Test fun mainActivityLaunchesAndCreatesRuntimeWithoutCrash() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity)
        val app = activity.application as MorphStageApplication
        assertNotNull(app.runtime)
        assertNotNull(app.automation)
        assertNotNull(app.kernelClient)
        assertNotNull(app.runtime.kernelToken)
        org.junit.Assert.assertEquals(app.runtime.kernelToken, app.kernelClient.token)
        assertFalse(app.automation.isEnabled)
        controller.pause().stop().destroy()
    }

    private fun assertFalse(value: Boolean) = org.junit.Assert.assertFalse(value)
}
