package com.techgv.stash.core.designsystem.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Takes the sheet of a screen that is one pane of the window, so that it covers every pane like any other sheet. The screen
 * that lays out the panes gives them the host as [LocalPaneSheetHost], covers them while it is [open]
 * (`Modifier.coveredByModal`) and draws [Sheet] over them. The pane uses [WindowSheet].
 */
@Stable
class PaneSheetHost {
    var open by mutableStateOf(false)
        internal set

    // shortcut: one [WindowSheet] per pane; keep a list once a pane needs a second one.
    internal var sheet by mutableStateOf<(@Composable (open: Boolean) -> Unit)?>(null)

    /** Pass [open] from the composition that covers the panes: focus then leaves them for the sheet and finds its way back. */
    @Composable
    fun Sheet(open: Boolean) {
        sheet?.invoke(open)
    }
}

/** Null for a screen that has the window to itself. */
val LocalPaneSheetHost = staticCompositionLocalOf<PaneSheetHost?> { null }

/**
 * Draws [sheet] over the whole window: in place, or through the [LocalPaneSheetHost] when this screen is only a pane.
 * [sheet] is told whether it is open. Everything that has to work above the panes goes in with it, such as its back handler.
 */
@Composable
fun WindowSheet(open: Boolean, sheet: @Composable (open: Boolean) -> Unit) {
    val host = LocalPaneSheetHost.current ?: return sheet(open)
    val current by rememberUpdatedState(sheet)
    DisposableEffect(host) {
        host.sheet = { current(it) }
        onDispose {
            host.sheet = null
            host.open = false
        }
    }
    SideEffect { host.open = open }
}
