package com.techgv.stash.core.network

import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StoredBackup
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * Backups as files in the app's own hidden folder of the user's Google Drive (Drive API v3, scope `drive.appdata`). A
 * backup's facts are the file's `appProperties`, so one listing tells everything without a manifest.
 *
 * Every function throws [BackupException] and nothing else. [token] gives the access token for a request; `rejected` is
 * one that Google just refused, so the next must be another. Null: the user has to agree again. A request refused with
 * 401 is repeated once with a new token.
 */
class DriveFiles(private val client: HttpClient, private val token: suspend (rejected: String?) -> String?) {
    /** The e-mail of the account the token belongs to. */
    suspend fun email(): String = call(HttpMethod.Get, "$API/about", { parameter("fields", "user(emailAddress)") }) { response ->
        (response.json()["user"] as? JsonObject)?.text("emailAddress") ?: throw BackupException(BackupProblem.Other)
    }

    /**
     * Every backup, the last uploaded first by Drive's own clock. Sorted here: old backups are deleted by this order. Files
     * that do not carry a backup's facts are left out.
     */
    suspend fun list(): List<StoredBackup> {
        val found = mutableListOf<Pair<Instant, StoredBackup>>()
        var page: String? = null
        do {
            page = call(HttpMethod.Get, FILES, {
                parameter("spaces", APP_FOLDER)
                parameter("pageSize", PAGE_SIZE)
                parameter("fields", "nextPageToken,files(id,createdTime,appProperties)")
                page?.let { parameter("pageToken", it) }
            }) { response ->
                val answer = response.json()
                (answer["files"] as? JsonArray)?.forEach { file ->
                    val uploadedAt = (file as? JsonObject)?.text("createdTime")?.let(Instant::parseOrNull) ?: return@forEach
                    file.toStoredBackup()?.let { found += uploadedAt to it }
                }
                answer.text("nextPageToken").orEmpty()
            }.ifEmpty { null }
        } while (page != null)
        return found.sortedByDescending { (uploadedAt, _) -> uploadedAt }.map { (_, backup) -> backup }
    }

    /**
     * Stores the [size] bytes of [content]. A resumable upload whatever the size: Drive shows the file only once all of it
     * has arrived, so one that breaks off leaves nothing behind.
     *
     * shortcut: it is sent in one piece and starts over on the next run when it breaks off; ask Drive how far it got and
     * go on from there if backups get much larger than a few MB.
     */
    suspend fun upload(facts: BackupFacts, content: PickedFile, size: Long) {
        val session = call(HttpMethod.Post, UPLOAD, {
            parameter("uploadType", "resumable")
            parameter("fields", "id")
            header("X-Upload-Content-Type", ContentType.Application.GZip.toString())
            header("X-Upload-Content-Length", size)
            setBody(TextContent(facts.toMetadata().toString(), ContentType.Application.Json))
        }) { response ->
            // The request to it carries the token.
            response.headers[HttpHeaders.Location]?.takeIf { it.startsWith("https://") } ?: throw BackupException(BackupProblem.Other)
        }
        call(HttpMethod.Put, session, {
            transferTimeout()
            setBody(FileContent(content, size))
        }) {}
    }

    /** Hands the file's bytes to [write] in order, piece by piece. */
    suspend fun download(id: String, write: suspend (ByteArray) -> Unit) = call(HttpMethod.Get, file(id), {
        transferTimeout()
        parameter("alt", "media")
    }, missing = BackupProblem.Missing) { response ->
        val body = response.bodyAsChannel()
        val buffer = ByteArray(PIECE)
        while (true) {
            val count = body.readAvailable(buffer)
            if (count < 0) break
            if (count > 0) write(buffer.copyOf(count))
        }
        // A connection that breaks off reads as the end of the file; only the cause tells them apart.
        val broken = body.closedCause
        if (broken != null) throw broken
    }

    /** A file that is not there any more counts as deleted. */
    suspend fun delete(id: String) {
        try {
            call(HttpMethod.Delete, file(id), missing = BackupProblem.Missing) {}
        } catch (e: BackupException) {
            if (e.problem != BackupProblem.Missing) throw e
        }
    }

    private suspend fun <T : Any> call(
        method: HttpMethod,
        url: String,
        configure: HttpRequestBuilder.() -> Unit = {},
        /** What a 404 means for this request. */
        missing: BackupProblem = BackupProblem.Other,
        read: suspend (HttpResponse) -> T,
    ): T = failuresAsProblems {
        val first = token(null) ?: throw BackupException(BackupProblem.AccessLost)
        send(method, url, configure, first, missing, read) ?: run {
            val second = token(first) ?: throw BackupException(BackupProblem.AccessLost)
            send(method, url, configure, second, missing, read) ?: throw BackupException(BackupProblem.AccessLost)
        }
    }

    /** Null when Google refuses the [token]. */
    private suspend fun <T : Any> send(
        method: HttpMethod,
        url: String,
        configure: HttpRequestBuilder.() -> Unit,
        token: String,
        missing: BackupProblem,
        read: suspend (HttpResponse) -> T,
    ): T? = client.prepareRequest(url) {
        this.method = method
        bearerAuth(token)
        configure()
    }.execute { response ->
        when {
            response.status.isSuccess() -> read(response)
            response.status == HttpStatusCode.Unauthorized -> null
            response.status == HttpStatusCode.NotFound -> throw BackupException(missing)
            response.status == HttpStatusCode.Forbidden -> throw BackupException(whyForbidden(response.bodyAsText()))
            else -> throw BackupException(BackupProblem.Other)
        }
    }

    private suspend fun <T> failuresAsProblems(block: suspend () -> T): T = try {
        block()
    } catch (e: BackupException) {
        throw e
    } catch (e: Exception) {
        // A cancelled caller must see cancellation, however the engine reports it; one of the engine's own is a failure.
        currentCoroutineContext().ensureActive()
        // Timeouts are IOExceptions too.
        throw BackupException(if (e is IOException || e is CancellationException) BackupProblem.Offline else BackupProblem.Other, e)
    }

    private class FileContent(private val file: PickedFile, override val contentLength: Long) : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.Application.GZip

        override suspend fun writeTo(channel: ByteWriteChannel) = file.read { channel.writeFully(it) }
    }

    private companion object {
        const val API = "https://www.googleapis.com/drive/v3"
        const val FILES = "$API/files"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        const val APP_FOLDER = "appDataFolder"
        const val PAGE_SIZE = 100
        const val PIECE = 64 * 1024

        /** A transfer may take minutes on a slow connection; one that stands still may not. */
        const val STALLED_MILLIS = 30_000L

        const val INSTALLATION = "installation"
        const val DEVICE = "device"
        const val LINKS = "links"
        const val EXPORTED_AT = "exportedAt"
        const val VERSION = "version"

        /** Drive refuses a property whose name and value together are longer. */
        const val MAX_PROPERTY_BYTES = 124

        fun file(id: String) = "$FILES/${id.encodeURLPathPart()}"

        fun HttpRequestBuilder.transferTimeout() = timeout {
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = STALLED_MILLIS
        }

        fun BackupFacts.toMetadata() = buildJsonObject {
            put("name", "stash-$exportedAt.json.gz")
            putJsonArray("parents") { add(APP_FOLDER) }
            putJsonObject("appProperties") {
                put(INSTALLATION, installationId)
                put(DEVICE, deviceName.fittingBeside(DEVICE))
                put(LINKS, links.toString())
                put(EXPORTED_AT, exportedAt.toString())
                put(VERSION, formatVersion.toString())
            }
        }

        fun JsonObject.toStoredBackup(): StoredBackup? {
            val facts = this["appProperties"] as? JsonObject ?: return null
            return StoredBackup(
                id = text("id") ?: return null,
                facts = BackupFacts(
                    installationId = facts.text(INSTALLATION) ?: return null,
                    deviceName = facts.text(DEVICE) ?: return null,
                    links = facts.text(LINKS)?.toIntOrNull() ?: return null,
                    exportedAt = facts.text(EXPORTED_AT)?.let(Instant::parseOrNull) ?: return null,
                    formatVersion = facts.text(VERSION)?.toIntOrNull() ?: return null,
                ),
            )
        }

        fun String.fittingBeside(name: String): String {
            var text = this
            while (name.length + text.encodeToByteArray().size > MAX_PROPERTY_BYTES) {
                text = text.dropLast(if (text.last().isLowSurrogate()) 2 else 1)
            }
            return text
        }

        /** A 403 is a full Drive, a missing permission, or a limit that passes; only the reasons in its body tell which. */
        fun whyForbidden(body: String): BackupProblem {
            val error = runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject }.getOrNull()
            val reasons = listOf("errors", "details").flatMap { (error?.get(it) as? JsonArray).orEmpty() }.mapNotNull { (it as? JsonObject)?.text("reason") }
            return when {
                "storageQuotaExceeded" in reasons -> BackupProblem.StorageFull
                "insufficientPermissions" in reasons || "ACCESS_TOKEN_SCOPE_INSUFFICIENT" in reasons -> BackupProblem.AccessLost
                else -> BackupProblem.Other
            }
        }

        suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
