package com.techgv.stash

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.techgv.stash.core.platform.FilePicker
import kotlinx.coroutines.runBlocking
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The file dialogs over the real activity; an activity monitor answers in place of the system's dialog. */
class FilePickerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val picker = GlobalContext.get().get<FilePicker>()
    private val file = File(instrumentation.targetContext.cacheDir, "picked.json")

    @AfterTest
    fun deleteFile() {
        file.delete()
    }

    /** Runs [block] with the app on screen while every [action] dialog answers [result]. */
    private fun withDialog(action: String, result: ActivityResult, block: suspend () -> Unit) {
        val filter = IntentFilter(action).apply {
            addDataType("application/json")
            addDataType("*/*")
        }
        val monitor = ActivityMonitor(filter, result, true)
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { runBlocking { block() } }
            assertEquals(1, monitor.hits, "the dialog was asked for once")
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private val picked get() = ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
    private val cancelled = ActivityResult(Activity.RESULT_CANCELED, null)

    @Test
    fun aSavedFileHoldsExactlyWhatWasWritten() {
        file.writeText("an older and much longer file that was there before")
        withDialog(Intent.ACTION_CREATE_DOCUMENT, picked) {
            assertTrue(picker.save("stash.json", "application/json") { sink -> repeat(3) { sink("part $it;".encodeToByteArray()) } })
        }
        assertEquals("part 0;part 1;part 2;", file.readText())
    }

    @Test
    fun aPickedFileIsReadInPiecesAsOftenAsAsked() {
        val content = ByteArray(200_000) { (it % 251).toByte() }
        file.writeBytes(content)
        withDialog(Intent.ACTION_OPEN_DOCUMENT, picked) {
            val opened = assertNotNull(picker.open(listOf("application/json")))
            repeat(2) {
                val pieces = mutableListOf<ByteArray>()
                opened.read { pieces += it }
                assertTrue(pieces.size > 1)
                assertContentEquals(content, pieces.fold(ByteArray(0), ByteArray::plus))
            }
        }
    }

    @Test
    fun closingADialogPicksNothing() {
        withDialog(Intent.ACTION_OPEN_DOCUMENT, cancelled) { assertNull(picker.open(listOf("application/json"))) }
        withDialog(Intent.ACTION_CREATE_DOCUMENT, cancelled) {
            assertFalse(picker.save("stash.json", "application/json") { error("nothing to write to") })
        }
    }

    @Test
    fun aFailedWriteIsReported() = withDialog(Intent.ACTION_CREATE_DOCUMENT, picked) {
        assertFailsWith<IOException> { picker.save("stash.json", "application/json") { throw IOException("the shelf could not be read") } }
    }
}
