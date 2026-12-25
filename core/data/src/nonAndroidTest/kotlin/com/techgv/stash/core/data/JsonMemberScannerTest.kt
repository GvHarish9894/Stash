package com.techgv.stash.core.data

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JsonMemberScannerTest {
    /** The members of [json], fed in pieces of [piece] bytes. */
    private suspend fun scan(json: String, piece: Int = 1): List<Pair<String, String>> {
        val members = mutableListOf<Pair<String, String>>()
        val scanner = JsonMemberScanner(streamed = "items") { name, value -> members += name to value }
        json.encodeToByteArray().toList().chunked(piece).forEach { scanner.feed(it.toByteArray()) }
        scanner.end()
        return members
    }

    @Test
    fun membersArriveWholeAndTheStreamedArrayOneElementAtATime() = runTest {
        val json = """{"format":"x","n":-1.5e3,"on":true,"none":null,"o":{"items":[1,{"a":"}"}]},"items":[{"t":"a,]}\"\\"},2,"s",[3,4]],"last":[]}"""
        val expected = listOf(
            "format" to "\"x\"", "n" to "-1.5e3", "on" to "true", "none" to "null", "o" to """{"items":[1,{"a":"}"}]}""",
            "items" to """{"t":"a,]}\"\\"}""", "items" to "2", "items" to "\"s\"", "items" to "[3,4]", "last" to "[]",
        )
        for (piece in listOf(1, 2, 7, 1_000)) assertEquals(expected, scan(json, piece), "pieces of $piece")
    }

    @Test
    fun whitespaceBetweenTokensIsIgnored() = runTest {
        assertEquals(listOf("a" to "1 ", "items" to "2 ", "items" to "{ } "), scan("\n{ \"a\" : 1 ,\r\n\t\"items\" : [ 2 , { } ] }\n"))
        assertEquals(emptyList(), scan(" { } "))
        assertEquals(emptyList(), scan("""{"items":[]}"""))
    }

    @Test
    fun textOutsideAsciiSurvivesBeingSplitBetweenPieces() = runTest {
        val title = "हिंदी தமிழ் “quotes” 📚 é"
        assertEquals(listOf("t" to "\"$title\"", "items" to "\"$title\""), scan("""{"t":"$title","items":["$title"]}"""))
    }

    @Test
    fun aValueLargerThanTheFirstBufferIsKept() = runTest {
        val long = "x".repeat(100_000)
        assertEquals(listOf("t" to "\"$long\""), scan("""{"t":"$long"}""", piece = 64 * 1024))
    }

    @Test
    fun whatIsNotOneWholeObjectIsRefused() = runTest {
        val broken = listOf(
            "", "   ", "[1]", "\"text\"", "<html>", "url,title", "{", """{"a":1""", """{"items":[1,2""", """{"items":[{"a":1}""",
            """{"a":1}}""", """{"a":1} {"b":2}""", """{"a"}""", """{"a":}""", """{"a":,"b":1}""", """{1}""", """{"a":1]""", """{"items":[1}""",
        )
        for (json in broken) assertFailsWith<SerializationException>(json) { scan(json) }
    }

    @Test
    fun anotherAppsHugeValueIsRefusedInsteadOfKept() = runTest {
        val scanner = JsonMemberScanner(streamed = "items") { _, _ -> }
        scanner.feed("{\"data\":[".encodeToByteArray())
        val megabyte = ByteArray(1024 * 1024) { '1'.code.toByte() }
        assertFailsWith<SerializationException> { repeat(9) { scanner.feed(megabyte) } }
    }
}
