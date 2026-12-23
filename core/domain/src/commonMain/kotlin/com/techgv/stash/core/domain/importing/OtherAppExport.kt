package com.techgv.stash.core.domain.importing

import kotlin.time.Instant

/** What an export file was recognised as, by its content. */
enum class ExportSource {
    Pocket,
    Instapaper,

    /** A browser's or bookmark manager's Netscape bookmark file. */
    Bookmarks,
    Omnivore,

    /** Any other text with links in it. */
    Text,
}

/**
 * One link from another app's export. [url] is an http(s) URL as the file has it, not yet cleaned or normalized (from
 * [ExportSource.Text] it is already clean). [title] is null when the file has none or only repeats the URL. [archived]
 * means read and archived; otherwise the link is unread.
 */
data class OtherAppLink(val url: String, val title: String?, val addedAt: Instant?, val archived: Boolean)

/** Result of reading a file with [OtherAppExportParser]. */
sealed interface OtherAppExport {
    /**
     * [links] are in file order; only [ExportSource.Text] has duplicates removed. [skipped] counts entries without a
     * usable http(s) URL. [droppedLabels] counts the distinct tag and folder names in the file, which Stash does not keep.
     */
    data class Links(
        val source: ExportSource,
        val links: List<OtherAppLink>,
        val skipped: Int,
        val droppedLabels: Int,
    ) : OtherAppExport

    /** A zip archive: the user has to unzip it and pick the file inside. */
    data object Zip : OtherAppExport

    /** No link found, not a text file, or Stash's own export, which is read elsewhere. */
    data object Unrecognized : OtherAppExport
}
