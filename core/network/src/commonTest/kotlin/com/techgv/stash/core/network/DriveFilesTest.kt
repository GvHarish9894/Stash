package com.techgv.stash.core.network

import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StoredBackup
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class DriveFilesTest {
    private val requests = mutableListOf<HttpRequestData>()

    /** What each request asked the token source for: null, or the token that was refused. */
    private val asked = mutableListOf<String?>()

    /** Tokens `token-1`, `token-2`, … */
    private fun drive(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) = DriveFiles(
        mockClient { request ->
            requests += request
            handler(request)
        },
    ) { rejected ->
        asked += rejected
        "token-${asked.size}"
    }

    private fun MockRequestHandleScope.json(text: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(text, status, headersOf(HttpHeaders.ContentType, "application/json; charset=UTF-8"))

    /** Drive's error body for a 403. */
    private fun MockRequestHandleScope.forbidden(reason: String) = json(
        """{"error":{"code":403,"message":"No.","errors":[{"message":"No.","domain":"usageLimits","reason":"$reason"}]}}""",
        HttpStatusCode.Forbidden,
    )

    private suspend fun problemOf(block: suspend () -> Unit): BackupProblem = assertFailsWith<BackupException> { block() }.problem

    private val HttpRequestData.bearer get() = headers[HttpHeaders.Authorization]

    private val facts = BackupFacts("install-1", "Pixel 9", links = 1_240, Instant.parse("2026-11-10T08:30:00Z"), formatVersion = 1)

    private fun fileJson(id: String, properties: String, uploadedOn: String = "2026-11-10") =
        """{"id":"$id","createdTime":"${uploadedOn}T08:31:00.123Z","appProperties":{$properties}}"""

    private fun backupJson(id: String, uploadedOn: String = "2026-11-10") = fileJson(
        id, """"installation":"install-1","device":"Pixel 9","links":"1240","exportedAt":"2026-11-10T08:30:00Z","version":"1"""", uploadedOn,
    )

    private class Bytes(private val content: ByteArray, private val piece: Int = 8 * 1024) : PickedFile {
        override val name = null
        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
            for (start in content.indices step piece) onBytes(content.copyOfRange(start, minOf(start + piece, content.size)))
        }
    }

    // ---- listing -------------------------------------------------------------------------------------------------

    @Test
    fun aListingFollowsEveryPageAndPutsTheLastUploadedFirst() = runTest {
        // All with the same date of their own, as from a phone whose clock stands still: only Drive's clock counts.
        val drive = drive { request ->
            when (request.url.parameters["pageToken"]) {
                null -> json("""{"nextPageToken":"p 2","files":[${backupJson("middle", "2026-11-05")},${backupJson("oldest", "2025-12-31")}]}""")
                "p 2" -> json("""{"nextPageToken":"p3","files":[]}""")
                else -> json("""{"files":[${backupJson("newest", "2026-11-09")}]}""")
            }
        }

        assertEquals(listOf("newest", "middle", "oldest").map { StoredBackup(it, facts) }, drive.list())

        assertEquals(listOf(null, "p 2", "p3"), requests.map { it.url.parameters["pageToken"] })
        for (request in requests) {
            assertEquals("/drive/v3/files", request.url.encodedPath)
            assertEquals("appDataFolder", request.url.parameters["spaces"], "never the user's own files")
        }
    }

    @Test
    fun filesThatAreNoBackupsAreLeftOut() = runTest {
        val good = """"installation":"install-1","device":"Pixel 9","links":"1240","exportedAt":"2026-11-10T08:30:00Z","version":"1""""
        val foreign = listOf(
            """{"id":"no-properties","createdTime":"2026-11-10T08:31:00Z"}""",
            """{"id":"no-upload-time","appProperties":{$good}}""",
            fileJson("no-id", good).replace("\"id\":\"no-id\",", ""),
            fileJson("empty", ""),
            fileJson("other-app", """"kind":"settings""""),
            fileJson("words", good.replace("\"1240\"", "\"many\"")),
            fileJson("no-date", good.replace("2026-11-10T08:30:00Z", "yesterday")),
            fileJson("no-version", good.substringBefore(",\"version\"")),
            fileJson("no-installation", good.substringAfter(",")),
            "7",
        )
        val drive = drive { json("""{"files":[${foreign.joinToString(",")},${backupJson("mine")}]}""") }

        assertEquals(listOf("mine"), drive.list().map { it.id })
    }

    @Test
    fun anEmptyFolderHasNoBackups() = runTest {
        assertEquals(emptyList(), drive { json("""{"files":[]}""") }.list())
        assertEquals(emptyList(), drive { json("{}") }.list())
    }

    @Test
    fun anAnswerThatIsNoListingIsAProblemNotAnEmptyList() = runTest {
        assertEquals(BackupProblem.Other, problemOf { drive { json("<html>captive portal</html>") }.list() })
    }

    @Test
    fun theAccountsEmailComesFromAbout() = runTest {
        val drive = drive { json("""{"user":{"emailAddress":"reader@example.com"}}""") }
        assertEquals("reader@example.com", drive.email())
        assertEquals("/drive/v3/about", requests.single().url.encodedPath)
        assertEquals(BackupProblem.Other, problemOf { drive { json("""{"user":{}}""") }.email() })
    }

    // ---- upload --------------------------------------------------------------------------------------------------

    private val session = "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=xyz"

    /** Opens a session for a POST and answers the PUT with [put]. */
    private fun uploading(put: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { json("""{"id":"new"}""") }) = drive { request ->
        if (request.method == HttpMethod.Post) respond("", HttpStatusCode.OK, headersOf(HttpHeaders.Location, session)) else put(request)
    }

    @Test
    fun anUploadSaysWhatItIsAndThenSendsTheFile() = runTest {
        val content = "a small backup".encodeToByteArray()
        uploading().upload(facts, Bytes(content), content.size.toLong())

        val (opened, sent) = requests
        assertEquals("/upload/drive/v3/files", opened.url.encodedPath)
        assertEquals("resumable", opened.url.parameters["uploadType"])
        assertEquals("application/gzip", opened.headers["X-Upload-Content-Type"])
        assertEquals("${content.size}", opened.headers["X-Upload-Content-Length"])
        assertEquals(
            Json.parseToJsonElement(
                """{"name":"stash-2026-11-10T08:30:00Z.json.gz","parents":["appDataFolder"],"appProperties":{"installation":"install-1",""" +
                    """"device":"Pixel 9","links":"1240","exportedAt":"2026-11-10T08:30:00Z","version":"1"}}""",
            ),
            Json.parseToJsonElement((opened.body as TextContent).text),
        )
        assertEquals(session, sent.url.toString())
        assertEquals(HttpMethod.Put, sent.method)
        assertEquals(content.size.toLong(), sent.body.contentLength)
        assertContentEquals(content, sent.body.toByteArray())
    }

    @Test
    fun aLargeFileArrivesWhole() = runTest {
        val content = Random(7).nextBytes(12 * 1024 * 1024 + 17)
        var arrived = ByteArray(0)
        uploading { request ->
            arrived = request.body.toByteArray()
            json("""{"id":"new"}""")
        }.upload(facts, Bytes(content, piece = 64 * 1024), content.size.toLong())
        assertContentEquals(content, arrived)
    }

    @Test
    fun whatIsListedIsWhatWasUploaded() = runTest {
        val name = "ஹரிஷின் கைபேசி 📚".repeat(12)
        uploading().upload(facts.copy(deviceName = name), Bytes(ByteArray(1)), 1)
        val metadata = Json.parseToJsonElement((requests.first().body as TextContent).text).jsonObject

        // Drive refuses a property of more than 124 bytes, name and value together.
        val stored = drive { json("""{"files":[{"id":"x","createdTime":"2026-11-10T08:31:00Z","appProperties":${metadata["appProperties"]}}]}""") }.list().single()
        assertTrue(name.startsWith(stored.facts.deviceName) && stored.facts.deviceName.length > 20, stored.facts.deviceName)
        assertTrue("device".length + stored.facts.deviceName.encodeToByteArray().size in 118..124)
        assertEquals(facts, stored.facts.copy(deviceName = facts.deviceName))
    }

    @Test
    fun anUploadThatBreaksOffFails() = runTest {
        assertEquals(BackupProblem.Offline, problemOf { uploading { throw IOException("connection reset") }.upload(facts, Bytes(ByteArray(9)), 9) })
        assertEquals(BackupProblem.Other, problemOf { uploading { json("", HttpStatusCode.ServiceUnavailable) }.upload(facts, Bytes(ByteArray(9)), 9) })
        // "Resume Incomplete": Drive got less than was announced.
        assertEquals(BackupProblem.Other, problemOf { uploading { json("", HttpStatusCode(308, "Resume Incomplete")) }.upload(facts, Bytes(ByteArray(9)), 9) })
    }

    @Test
    fun theTokenGoesOnlyToASecureSession() = runTest {
        for (location in listOf("http://www.googleapis.com/upload", "")) {
            requests.clear()
            val drive = drive { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.Location, location)) }
            assertEquals(BackupProblem.Other, problemOf { drive.upload(facts, Bytes(ByteArray(1)), 1) })
            assertEquals(1, requests.size, location)
        }
        assertEquals(BackupProblem.Other, problemOf { drive { respond("") }.upload(facts, Bytes(ByteArray(1)), 1) })
    }

    // ---- download and delete -------------------------------------------------------------------------------------

    @Test
    fun aDownloadHandsOverTheFilePieceByPiece() = runTest {
        val content = Random(3).nextBytes(1024 * 1024 + 5)
        val pieces = mutableListOf<ByteArray>()
        drive { respond(content) }.download("a/b") { pieces += it }

        assertContentEquals(content, pieces.fold(ByteArray(0), ByteArray::plus))
        assertTrue(pieces.all { it.size in 1..64 * 1024 })
        assertEquals("media", requests.single().url.parameters["alt"])
        assertEquals("/drive/v3/files/a%2Fb", requests.single().url.encodedPath)
    }

    @Test
    fun aDownloadThatBreaksOffFails() = runTest {
        val broken = ByteChannel()
        val drive = drive { respond(broken) }
        val sender = launch {
            broken.writeFully(ByteArray(100))
            broken.flush()
            broken.cancel(IOException("connection reset"))
        }
        assertEquals(BackupProblem.Offline, problemOf { drive.download("a") {} })
        sender.join()
    }

    @Test
    fun aBackupThatIsGoneIsMissingToADownloadAndDoneForADelete() = runTest {
        val gone = drive { json("""{"error":{"code":404,"errors":[{"reason":"notFound"}]}}""", HttpStatusCode.NotFound) }
        assertEquals(BackupProblem.Missing, problemOf { gone.download("a") {} })
        gone.delete("a")
        assertEquals(listOf(HttpMethod.Get, HttpMethod.Delete), requests.map { it.method })
        assertEquals(BackupProblem.Other, problemOf { gone.list() })
    }

    @Test
    fun aDeleteIsOneRequestForThatFile() = runTest {
        drive { respond("", HttpStatusCode.NoContent) }.delete("old")
        assertEquals("/drive/v3/files/old", requests.single().url.encodedPath)
    }

    // ---- the token -----------------------------------------------------------------------------------------------

    @Test
    fun everyRequestCarriesTheTokenInItsHeaderOnly() = runTest {
        uploading().upload(facts, Bytes(ByteArray(1)), 1)
        assertEquals(listOf<String?>("Bearer token-1", "Bearer token-2"), requests.map { it.bearer })
        assertTrue(requests.none { "token-" in it.url.toString() })
    }

    @Test
    fun aRefusedTokenIsReplacedOnce() = runTest {
        val drive = drive { if (it.bearer == "Bearer token-1") json("{}", HttpStatusCode.Unauthorized) else json("""{"files":[${backupJson("a")}]}""") }
        assertEquals(listOf("a"), drive.list().map { it.id })
        assertEquals(listOf(null, "token-1"), asked, "the refused one is named, so the next is another")
        assertEquals(2, requests.size)
    }

    @Test
    fun anUploadWhoseTokenIsRefusedMidwaySendsTheWholeFileAgain() = runTest {
        val content = Random(1).nextBytes(100_000)
        val sent = mutableListOf<ByteArray>()
        uploading { request ->
            sent += request.body.toByteArray()
            if (sent.size == 1) json("{}", HttpStatusCode.Unauthorized) else json("""{"id":"new"}""")
        }.upload(facts, Bytes(content), content.size.toLong())
        assertEquals(2, sent.size)
        assertContentEquals(content, sent.last())
    }

    @Test
    fun aSecondRefusalMeansTheAccessIsLost() = runTest {
        assertEquals(BackupProblem.AccessLost, problemOf { drive { json("{}", HttpStatusCode.Unauthorized) }.list() })
        assertEquals(2, requests.size, "not a third time")
    }

    @Test
    fun withoutATokenNothingIsSent() = runTest {
        val none = DriveFiles(mockClient { error("sent") }) { null }
        assertEquals(BackupProblem.AccessLost, problemOf { none.list() })
        // The first token is refused and Google wants the user to agree again.
        val once = DriveFiles(mockClient { json("{}", HttpStatusCode.Unauthorized) }) { rejected -> "old".takeIf { rejected == null } }
        assertEquals(BackupProblem.AccessLost, problemOf { once.list() })
    }

    // ---- what can go wrong ---------------------------------------------------------------------------------------

    @Test
    fun aForbiddenRequestSaysWhy() = runTest {
        val problems = mapOf(
            "storageQuotaExceeded" to BackupProblem.StorageFull,
            "insufficientPermissions" to BackupProblem.AccessLost,
            "userRateLimitExceeded" to BackupProblem.Other,
            "rateLimitExceeded" to BackupProblem.Other,
            "accessNotConfigured" to BackupProblem.Other,
        )
        for ((reason, problem) in problems) {
            requests.clear()
            assertEquals(problem, problemOf { drive { forbidden(reason) }.upload(facts, Bytes(ByteArray(1)), 1) }, reason)
            assertEquals(1, requests.size, "$reason is not repeated at once")
        }
        val scope = """{"error":{"code":403,"status":"PERMISSION_DENIED","details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}"""
        assertEquals(BackupProblem.AccessLost, problemOf { drive { json(scope, HttpStatusCode.Forbidden) }.list() })
        for (body in listOf("", "<html>", "[]", """{"error":"no"}""")) {
            assertEquals(BackupProblem.Other, problemOf { drive { json(body, HttpStatusCode.Forbidden) }.list() }, body)
        }
    }

    @Test
    fun aFullDriveCanAlsoShowAtTheEndOfAnUpload() = runTest {
        assertEquals(BackupProblem.StorageFull, problemOf { uploading { forbidden("storageQuotaExceeded") }.upload(facts, Bytes(ByteArray(1)), 1) })
    }

    @Test
    fun aBusyOrBrokenServiceIsAnotherProblem() = runTest {
        for (status in listOf(400, 429, 500, 502, 503, 504)) {
            assertEquals(BackupProblem.Other, problemOf { drive { json("{}", HttpStatusCode.fromValue(status)) }.list() }, "$status")
        }
        assertEquals(BackupProblem.Other, problemOf { drive { error("engine bug") }.list() })
    }

    @Test
    fun noNetworkAndTimeoutsAreOffline() = runTest {
        val failures = listOf(
            IOException("no route to host"), SocketTimeoutException("stalled"), HttpRequestTimeoutException("https://www.googleapis.com", 15_000),
        )
        for (failure in failures) {
            assertEquals(BackupProblem.Offline, problemOf { drive { throw failure }.list() }, "$failure")
            assertEquals(BackupProblem.Offline, problemOf { drive { throw failure }.delete("a") }, "$failure")
        }
    }

    @Test
    fun aCancelledCallIsCancelledNotAProblem() = runTest {
        val started = CompletableDeferred<Unit>()
        var problem: BackupException? = null
        val job = launch {
            try {
                drive {
                    started.complete(Unit)
                    awaitCancellation()
                }.list()
            } catch (e: BackupException) {
                problem = e
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(null, problem)
        assertTrue(job.isCancelled)
    }
}
