package com.techgv.stash.feature.reader

import androidx.compose.runtime.Composable

/** The screen does not go dark by itself while this is in the composition. */
@Composable
internal expect fun KeepScreenOn()
