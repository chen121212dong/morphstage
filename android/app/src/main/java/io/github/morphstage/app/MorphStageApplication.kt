package io.github.morphstage.app

import android.app.Application
import io.github.morphstage.app.automation.DegradedAutomationController
import io.github.morphstage.app.automation.Stage0DegradedAutomationController
import io.github.morphstage.app.runtime.RuntimeServices
import java.io.File

/** Application-scoped wiring. Automation is optional and disabled by default. */
class MorphStageApplication : Application() {
    lateinit var runtime: RuntimeServices
        private set
    lateinit var automation: DegradedAutomationController
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = RuntimeServices.create(File(filesDir, "morphstage"))
        automation = Stage0DegradedAutomationController()
        runtime.logger.info("app", "Application created", mapOf(
            "androidSdk" to android.os.Build.VERSION.SDK_INT,
            "device" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
        ))
    }
}
