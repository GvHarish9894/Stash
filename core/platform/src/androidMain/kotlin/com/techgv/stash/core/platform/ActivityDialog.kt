package com.techgv.stash.core.platform

import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shows [contract]'s dialog over [ForegroundActivity] and returns its result, null when the user cancels. The dialog is
 * another activity on top, so a rotation recreates ours underneath: the registry then keeps the result under [key] until
 * it is asked again. Throws when there is no activity on screen or no app on this device shows the dialog.
 */
internal suspend fun <I, O> showActivityDialog(key: String, contract: ActivityResultContract<I, O>, input: I): O? = withContext(Dispatchers.Main) {
    var activity = checkNotNull(ForegroundActivity.current) { "no activity on screen" }
    // Drops the result of an earlier dialog that came back after its caller was gone.
    activity.activityResultRegistry.register(key, contract) {}.unregister()
    var answer = await(key, activity, contract) {
        it.launch(input)
        ForegroundActivity.startedOtherApp()
    }
    while (answer is Answer.Recreated) {
        activity = ForegroundActivity.next(activity)
        answer = await(key, activity, contract) {}
    }
    (answer as Answer.Picked).value
}

private sealed interface Answer<out O> {
    class Picked<O>(val value: O?) : Answer<O>

    /** A rotation destroyed the activity; the next one gets the dialog's result. */
    data object Recreated : Answer<Nothing>
}

private suspend fun <I, O> await(
    key: String,
    activity: ComponentActivity,
    contract: ActivityResultContract<I, O>,
    start: (ActivityResultLauncher<I>) -> Unit,
): Answer<O> = suspendCancellableCoroutine { continuation ->
    var launcher: ActivityResultLauncher<I>? = null
    lateinit var onDestroy: LifecycleEventObserver
    fun stop() {
        activity.lifecycle.removeObserver(onDestroy)
        launcher?.unregister()
    }
    fun answer(answer: Answer<O>) {
        stop()
        if (continuation.isActive) continuation.resume(answer)
    }
    onDestroy = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) answer(if (activity.isChangingConfigurations) Answer.Recreated else Answer.Picked(null))
    }
    activity.lifecycle.addObserver(onDestroy)
    // Calls back at once when a recreated activity already holds the result.
    launcher = activity.activityResultRegistry.register(key, contract) { answer(Answer.Picked(it)) }
    if (continuation.isCompleted) return@suspendCancellableCoroutine launcher.unregister()
    continuation.invokeOnCancellation { activity.runOnUiThread(::stop) }
    try {
        start(launcher)
    } catch (e: RuntimeException) {
        // No app on this device shows the dialog.
        stop()
        continuation.resumeWithException(e)
    }
}
