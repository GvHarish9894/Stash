package com.techgv.stash.feature.reader

import android.app.Activity
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/**
 * Not with `Modifier.keepScreenOn()`, which asks through the view: when the user leaves the app meanwhile and comes back by its
 * icon, Android takes the view's wish for the window's own, and the screen then stays on whatever the view says later.
 */
@Composable
internal actual fun KeepScreenOn() {
    val window = (LocalView.current.context as? Activity)?.window ?: return
    DisposableEffect(window) {
        window.addFlags(FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(FLAG_KEEP_SCREEN_ON) }
    }
}
