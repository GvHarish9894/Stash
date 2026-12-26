package com.techgv.stash.core.model

/** A file the user picked in the system file picker. Usable until the app's process or screen ends; it is never written. */
interface PickedFile {
    /** The name the picker showed, such as `stash-2026-11-12.json`; null when the provider gives none. */
    val name: String?

    /**
     * Reads the file from its start and hands the pieces to [onBytes] in order, in the caller's coroutine context, so a
     * file of any size is read with one piece in memory. Each call reads the file again. Throws when the file cannot be
     * read; an exception from [onBytes] ends the read and is rethrown.
     */
    suspend fun read(onBytes: suspend (ByteArray) -> Unit)
}
