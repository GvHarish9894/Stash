package com.techgv.stash.feature.streak

sealed interface StreakSheetIntent {
    /** The sheet opened or closed; [StreakSheetState.recap] is read each time it opens. */
    data class SheetVisible(val visible: Boolean) : StreakSheetIntent

    /** "Read something short": opens the shortest unread item. */
    data object ReadShort : StreakSheetIntent
    data object OpenReminders : StreakSheetIntent

    /** Shared's answer to [StreakSheetEffect.OpenInBrowser]: whether a browser showed the page. */
    data class BrowserOpened(val opened: Boolean) : StreakSheetIntent
}
