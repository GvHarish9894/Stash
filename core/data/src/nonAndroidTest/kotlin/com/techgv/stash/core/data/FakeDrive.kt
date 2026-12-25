package com.techgv.stash.core.data

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** As much of the Drive API as `DriveFiles` uses, in memory, for one account. [refused] tokens get a 401. */
internal class FakeDrive(private val email: String = "reader@example.com") {
    class File(val properties: JsonObject, val createdAt: Instant, val content: ByteArray)

    val files = LinkedHashMap<String, File>()
    val refused = mutableSetOf<String>()
    private val sessions = HashMap<String, JsonObject>()
    private var ids = 0
    private var clock = Instant.parse("2026-11-01T00:00:00Z")

    val engine = MockEngine { request -> answer(request) }

    private suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
        if (token == null || token in refused) return json("{}", HttpStatusCode.Unauthorized)
        val path = request.url.encodedPath
        val id = path.substringAfterLast('/')
        return when {
            path == "/drive/v3/about" -> json("""{"user":{"emailAddress":"$email"}}""")
            path == "/upload/drive/v3/files" && request.method == HttpMethod.Post -> {
                val session = "session-${++ids}"
                sessions[session] = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                respond("", HttpStatusCode.OK, headersOf(HttpHeaders.Location, "https://www.googleapis.com/upload/$session"))
            }
            path.startsWith("/upload/") -> {
                clock += 1.seconds
                files["file-${++ids}"] = File(sessions.getValue(id)["appProperties"]!!.jsonObject, clock, request.body.toByteArray())
                json("""{"id":"file-$ids"}""")
            }
            path == "/drive/v3/files" -> json(listing())
            id !in files -> json("{}", HttpStatusCode.NotFound)
            request.method == HttpMethod.Delete -> {
                files.remove(id)
                respond("", HttpStatusCode.NoContent)
            }
            else -> respond(files.getValue(id).content)
        }
    }

    private fun listing(): String {
        val listed = files.map { (id, file) ->
            JsonObject(mapOf("id" to JsonPrimitive(id), "createdTime" to JsonPrimitive(file.createdAt.toString()), "appProperties" to file.properties))
        }
        return JsonObject(mapOf("files" to JsonArray(listed))).toString()
    }

    private fun MockRequestHandleScope.json(text: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
}
