package com.techgv.stash.core.designsystem.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.techgv.stash.core.designsystem.presentation.label
import com.techgv.stash.core.designsystem.theme.LocalStashColors
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.designsystem.theme.sepiaColors
import com.techgv.stash.core.model.ReaderBackground
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.reader_background
import com.techgv.stash.core.resources.reader_font
import com.techgv.stash.core.resources.reader_line_spacing
import com.techgv.stash.core.resources.reader_text_options
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Draws [content], a [ReaderModeView], in the page colours of [background]; everything around it keeps the theme. */
@Composable
fun ProvideReaderColors(background: ReaderBackground, content: @Composable () -> Unit) {
    val colors = if (background == ReaderBackground.Sepia) sepiaColors(Stash.colors.accent) else Stash.colors
    CompositionLocalProvider(
        LocalStashColors provides colors,
        // Material takes these from the theme, whose dark accents hardly show on the sepia page.
        LocalTextSelectionColors provides TextSelectionColors(colors.primary, colors.primary.copy(alpha = 0.4f)),
        content = content,
    )
}

/**
 * Reader mode's "Text options": font, line spacing and background, each applied at once to the page behind the sheet.
 * A choice reports only itself, so a second quick one cannot undo it. The caller handles system back ([BottomSheet]).
 */
@Composable
fun TextOptionsSheet(
    visible: Boolean,
    font: ReaderFont,
    onFont: (ReaderFont) -> Unit,
    lineSpacing: ReaderLineSpacing,
    onLineSpacing: (ReaderLineSpacing) -> Unit,
    background: ReaderBackground,
    onBackground: (ReaderBackground) -> Unit,
    onDismiss: () -> Unit,
) {
    val title = stringResource(Res.string.reader_text_options)
    BottomSheet(visible, onDismiss, paneTitle = title) {
        Txt(title, Stash.type.sheetTitle, Stash.colors.ink, Modifier.semantics { heading() })
        TextOption(Res.string.reader_font, ReaderFont.entries, font, { it.label }, onFont)
        TextOption(Res.string.reader_line_spacing, ReaderLineSpacing.entries, lineSpacing, { it.label }, onLineSpacing)
        TextOption(Res.string.reader_background, ReaderBackground.entries, background, { it.label }, onBackground)
    }
}

@Composable
private fun <T> TextOption(title: StringResource, options: List<T>, selected: T, label: (T) -> StringResource, onSelect: (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Txt(stringResource(title), Stash.type.bodySmallStrong, Stash.colors.inkFaded)
        SegmentedControl(options, selected, { stringResource(label(it)) }, onSelect, Modifier.fillMaxWidth(), fill = true)
    }
}
