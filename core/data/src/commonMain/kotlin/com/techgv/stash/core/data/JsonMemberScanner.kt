package com.techgv.stash.core.data

import kotlinx.serialization.SerializationException

/**
 * Splits one JSON object into its members while its bytes arrive, so a file of any size is read with one value in
 * memory. [onMember] gets each member's name and JSON text; for the array member named [streamed] it gets each element
 * instead. The scanner only finds where values begin and end: whoever decodes a value checks its syntax. (The
 * streaming readers of kotlinx-serialization need another library and stream only a top-level array.)
 *
 * [feed] and [end] throw [SerializationException] when the text is not one JSON object. Brackets, quotes and commas are
 * ASCII and never part of a multi-byte UTF-8 character, so bytes are compared without decoding.
 */
internal class JsonMemberScanner(
    private val streamed: String,
    private val onMember: suspend (name: String, value: String) -> Unit,
) {
    private enum class Place { Start, Object, StreamedArray, End }

    private var place = Place.Start
    private var name: String? = null
    private var text = ByteArray(4 * 1024)
    private var length = 0

    /** Open brackets inside the current value. */
    private var depth = 0
    private var inString = false
    private var escaped = false

    suspend fun feed(bytes: ByteArray) {
        for (byte in bytes) {
            val char = byte.toInt().toChar()
            when {
                inString -> {
                    append(byte)
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                }
                // Kept as one space, so `1 2` stays two tokens for the decoder.
                char == ' ' || char == '\n' || char == '\r' || char == '\t' -> if (length > 0) append(' '.code.toByte())
                place == Place.Start -> if (char == '{') place = Place.Object else fail("not an object")
                place == Place.End -> fail("text after the object")
                depth > 0 -> {
                    when (char) {
                        '"' -> inString = true
                        '{', '[' -> depth++
                        '}', ']' -> depth--
                    }
                    append(byte)
                }
                char == ',' -> endValue()
                char == ':' && place == Place.Object && name == null -> name = StashExportFormat.decode<String>(take())
                char == '}' && place == Place.Object -> {
                    endValue()
                    place = Place.End
                }
                char == ']' && place == Place.StreamedArray -> {
                    endValue()
                    name = null
                    place = Place.Object
                }
                char == '[' && place == Place.Object && length == 0 && name == streamed -> place = Place.StreamedArray
                char == '}' || char == ']' -> fail("a bracket that closes nothing")
                else -> {
                    if (char == '"') inString = true
                    if (char == '{' || char == '[') depth++
                    append(byte)
                }
            }
        }
    }

    /** Call after the last byte: a file that stops early is an error, not a shorter export. */
    fun end() {
        if (place != Place.End) fail("the text ends inside the object")
    }

    /** At a comma or a closing bracket. Without a value it ends an empty object or array, or follows the streamed array. */
    private suspend fun endValue() {
        if (length == 0 && (name == null || place == Place.StreamedArray)) return
        val value = take()
        onMember(name ?: fail("a value without a name"), value)
        if (place == Place.Object) name = null
    }

    private fun take(): String {
        if (length == 0) fail("a missing value")
        return text.decodeToString(0, length).also { length = 0 }
    }

    private fun append(byte: Byte) {
        if (length == text.size) {
            if (length >= MAX_VALUE_BYTES) fail("a value over $MAX_VALUE_BYTES bytes")
            text = text.copyOf(length * 2)
        }
        text[length++] = byte
    }

    private fun fail(what: String): Nothing = throw SerializationException("Not an export: $what")

    private companion object {
        /** Far above any item or a lifetime of streak days; keeps some other app's huge JSON file out of memory. */
        const val MAX_VALUE_BYTES = 8 * 1024 * 1024
    }
}
