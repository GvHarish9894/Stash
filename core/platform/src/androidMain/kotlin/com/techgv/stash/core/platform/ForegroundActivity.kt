package com.techgv.stash.core.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import java.lang.ref.WeakReference

/**
 * The activity the user sees, for capabilities that need one (the permission prompt, starting the browser or the
 * share sheet in the app's task). Every activity registers through the application's lifecycle callbacks once
 * [install] ran. Held weakly and cleared when the activity pauses, so it never keeps an activity alive.
 */
object ForegroundActivity : Application.ActivityLifecycleCallbacks {
    private val resumed = MutableStateFlow<WeakReference<ComponentActivity>?>(null)

    val current: ComponentActivity? get() = resumed.value?.get()

    /** The next activity to resume after [previous], for a dialog's result that outlives a recreation. */
    suspend fun next(previous: ComponentActivity): ComponentActivity = resumed.mapNotNull { it?.get() }.first { it !== previous }

    /**
     * True from when the app opened another app's screen over its own (a Custom Tab, the share sheet, a file dialog,
     * notification settings, the permission prompt) until one of its activities resumes again: the app stopping
     * meanwhile is not the user leaving it.
     */
    @Volatile
    var openedOtherApp = false
        private set

    /** Call right after starting another app's activity. */
    fun startedOtherApp() {
        openedOtherApp = true
    }

    /** Call once from `Application.onCreate`; calling it again does not register twice. */
    fun install(application: Application) {
        application.unregisterActivityLifecycleCallbacks(this)
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        openedOtherApp = false
        resumed.value = (activity as? ComponentActivity)?.let(::WeakReference)
    }

    override fun onActivityPaused(activity: Activity) {
        if (current === activity) resumed.value = null
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (current === activity) resumed.value = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
