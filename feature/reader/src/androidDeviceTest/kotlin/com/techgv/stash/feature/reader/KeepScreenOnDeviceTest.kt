package com.techgv.stash.feature.reader

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.Test
import kotlin.test.assertEquals

class KeepScreenOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var on by mutableStateOf(false)

    /** The window manager holds this lock for a window that wants the screen on. */
    private fun screenIsKeptOn(): Boolean {
        Thread.sleep(1_500) // the way home and back, and a frame that hands the wish to the window
        val power = instrumentation.uiAutomation.executeShellCommand("dumpsys power")
        return AutoCloseInputStream(power).bufferedReader().useLines { lines -> lines.any { "SCREEN_BRIGHT_WAKE_LOCK" in it && "WindowManager" in it } }
    }

    @Test
    fun theScreenMayGoDarkAgainAfterAWayHomeAndBackWhileReading() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { if (on) KeepScreenOn() } }
            assertEquals(false, screenIsKeptOn(), "nothing is read")
            scenario.onActivity { on = true }
            assertEquals(true, screenIsKeptOn(), "reading")
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            assertEquals(false, screenIsKeptOn(), "away")
            // Like a tap on the app's icon: only a new start makes Android hand the window its attributes again.
            val context = instrumentation.targetContext
            context.startActivity(Intent(context, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            assertEquals(true, screenIsKeptOn(), "back; the reader's state follows only now")
            scenario.onActivity { on = false }
            assertEquals(false, screenIsKeptOn(), "paused")
        }
    }
}
