package com.techgv.stash.core.data

import com.techgv.stash.core.domain.LinkCapturePolicy
import com.techgv.stash.core.domain.ReadProgress
import com.techgv.stash.core.model.ContentType
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.RecentSearch
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.time.Instant

/**
 * The Stash export file, version 1: one UTF-8 JSON object without extra whitespace. Google Drive backup is meant to
 * store the same document.
 *
 * ```
 * {"format":"stash-export",            always this text; anything else is not a Stash export
 *  "version":1,                        raised only when an older app could no longer read the file correctly
 *  "exportedAt":"2026-11-10T08:30:00Z",
 *  "appVersion":"1.1.0",               for people and bug reports; import ignores it
 *  "settings":{"theme":"Night",…},     by stored name; see UserPreferences.toExport for what is left out
 *  "streak":{"days":[{"date":"2026-11-09","firstReadAt":"…"},{"date":"2026-11-08"}],"unreadZeroSince":"…"},
 *  "recentSearches":[{"query":"kotlin","usedAt":"…"}],
 *  "items":[{"id":"…","url":"…","title":"…",…},…]}
 * ```
 *
 * - Instants are ISO-8601 in UTC, those of items and streak days with the milliseconds the database keeps; dates are
 *   local dates as stored. A member that is null is left out.
 * - `items` holds every item on the shelf and in the archive, and those deleted in the last 30 days (`deletedAt` set),
 *   so a merge can remove them elsewhere too; older ones stay out, since the file leaves the app. `normalizedUrl` is not
 *   written: it follows from `url`, and import derives it again. `readProgress` is how far the article was read, 0..1.
 * - A streak day without `firstReadAt` is a rest day. Rest days that `unreadZeroSince` implies up to the export are
 *   written out, so they survive a merge into a shelf with unread links; `unreadZeroSince` carries on from there when
 *   nothing is unread after the import (decision D13).
 * - Left out: cached article text and thumbnails (fetched again), the operation log, planned reminders and metadata
 *   attempts (they belong to the device).
 *
 * Writing is [head], any number of [items] and [TAIL], so an export needs one page of items in memory. Reading ([read])
 * takes the members in any order and ignores ones it does not know, so a member can be added without a new version.
 *
 * A file can be crafted, edited by hand or written by a phone with a wrong clock, so reading limits what an item can
 * carry ([decodeItem]) and the import what its times can say (ImportMerge.newItem).
 */
internal object StashExportFormat {
    const val FORMAT = "stash-export"
    const val VERSION = 1
    const val ITEMS = "items"
    const val TAIL = "]}"

    // Unknown enum constants read as the property's default, as the database reads them.
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** Everything before the first item, up to the bracket that opens `items`. */
    fun head(head: ExportHead): String = json.encodeToString(head).dropLast(1) + ",\"$ITEMS\":["

    /** [page] as array elements; [first] false puts the comma that continues the array in front. */
    fun items(page: List<SavedItem>, first: Boolean): String =
        page.joinToString(",", prefix = if (first) "" else ",") { json.encodeToString(it.toExport()) }

    /** Hands each member of [file] to [onMember] as its name and JSON text, and `items` one element at a time. */
    suspend fun read(file: PickedFile, onMember: suspend (name: String, value: String) -> Unit) {
        val scanner = JsonMemberScanner(streamed = ITEMS, onMember)
        file.read(scanner::feed)
        scanner.end()
    }

    inline fun <reified T> decode(value: String): T = json.decodeFromString<T>(value)

    /**
     * Throws [SerializationException] when [value] is not a complete item with an http(s) URL and an id the app could have
     * made. Text is cut to the length the save and metadata paths keep, never refused: a later version may allow more.
     */
    fun decodeItem(value: String): SavedItem = decode<ExportItem>(value).toItem()
}

@Serializable
internal class ExportHead(
    val format: String = StashExportFormat.FORMAT,
    val version: Int = StashExportFormat.VERSION,
    val exportedAt: Instant,
    val appVersion: String,
    val settings: JsonObject,
    val streak: ExportStreak,
    val recentSearches: List<ExportSearch>,
)

@Serializable
internal class ExportStreak(val days: List<ExportStreakDay>, val unreadZeroSince: Instant? = null)

@Serializable
internal class ExportStreakDay(val date: LocalDate, val firstReadAt: Instant? = null)

@Serializable
internal class ExportSearch(val query: String, val usedAt: Instant)

@Serializable
internal class ExportItem(
    val id: String,
    val url: String,
    val title: String,
    val description: String? = null,
    val imageUrl: String? = null,
    val faviconUrl: String? = null,
    val siteName: String,
    val domain: String,
    val sourceKey: String,
    val contentType: ContentType = ContentType.Article,
    val sourceApp: String? = null,
    val readingMinutes: Int? = null,
    val addedAt: Instant,
    val readAt: Instant? = null,
    val archivedAt: Instant? = null,
    val deletedAt: Instant? = null,
    val fetchStatus: FetchStatus = FetchStatus.Pending,
    val updatedAt: Instant,
    /** A number; read as any JSON, so nonsense here costs the progress and not the whole file. */
    val readProgress: JsonElement? = null,
)

internal fun StreakDay.toExport() = ExportStreakDay(date, firstReadAt)

internal fun ExportStreakDay.toModel() = StreakDay(date, firstReadAt)

internal fun RecentSearch.toExport() = ExportSearch(query, usedAt)

internal fun ExportSearch.toModel() = RecentSearch(query, usedAt)

private fun SavedItem.toExport() = ExportItem(
    id = id.value,
    url = url,
    title = title,
    description = description,
    imageUrl = imageUrl,
    faviconUrl = faviconUrl,
    siteName = siteName,
    domain = domain,
    sourceKey = sourceKey,
    contentType = contentType,
    sourceApp = sourceApp,
    readingMinutes = readingMinutes,
    addedAt = addedAt,
    readAt = readAt,
    archivedAt = archivedAt,
    deletedAt = deletedAt,
    fetchStatus = fetchStatus,
    updatedAt = updatedAt,
    readProgress = readProgress?.let(::JsonPrimitive),
)

// The limits of LinkCapturePolicy (title) and MetadataFetcher (title, description, image URLs).
private const val MAX_TITLE = 500
private const val MAX_DESCRIPTION = 300
private const val MAX_IMAGE_URL = 2_048

/** A host name has at most 253 characters, an Android package name 255. */
private const val MAX_NAME = 255

/** An id is a primary key, a `stash://reader/{id}` path segment and part of notification identifiers. */
private val itemId = Regex("[A-Za-z0-9_-]{1,64}")

private fun imageUrl(url: String?): String? = url?.takeIf { it.startsWith("https://") && it.length <= MAX_IMAGE_URL }

private fun ExportItem.toItem() = SavedItem(
    id = ItemId(id.takeIf(itemId::matches) ?: throw SerializationException("an item with an id the app does not make")),
    url = url,
    normalizedUrl = LinkCapturePolicy.normalize(url) ?: throw SerializationException("an item whose url is not http(s)"),
    title = title.take(MAX_TITLE),
    description = description?.take(MAX_DESCRIPTION),
    imageUrl = imageUrl(imageUrl),
    faviconUrl = imageUrl(faviconUrl),
    siteName = siteName.take(MAX_NAME),
    domain = domain.take(MAX_NAME),
    sourceKey = sourceKey.take(MAX_NAME),
    contentType = contentType,
    sourceApp = sourceApp?.take(MAX_NAME),
    readingMinutes = readingMinutes?.takeIf { it >= 0 },
    addedAt = addedAt,
    readAt = readAt,
    archivedAt = archivedAt,
    deletedAt = deletedAt,
    fetchStatus = fetchStatus,
    updatedAt = updatedAt,
    readProgress = (readProgress as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull?.let(ReadProgress::kept),
)

/** Setting values are a Boolean, an Int or an enum constant's name (UserPreferences.toExport). */
internal fun settingsToJson(values: Map<String, Any>) = JsonObject(
    values.mapValues { (_, value) ->
        when (value) {
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }
    },
)

internal fun settingsFromJson(settings: JsonObject): Map<String, Any> = buildMap {
    for ((name, element) in settings) {
        val value = element as? JsonPrimitive ?: continue
        (if (value.isString) value.content else value.booleanOrNull ?: value.intOrNull)?.let { put(name, it) }
    }
}
