package com.techgv.stash.core.data

import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StoredBackup

/** One user's storage, in memory. As in the real one, a backup shows only once all of it has arrived. */
internal class FakeBackupBackend : BackupBackend {
    class Stored(val backup: StoredBackup, var content: ByteArray)

    /** Newest first. */
    val stored = mutableListOf<Stored>()
    val ids: List<String> get() = stored.map { it.backup.id }
    private var uploads = 0

    /** Who agrees when asked; null: the user declines. */
    var account: String? = "reader@example.com"

    /** The account each connect asked for; null: a free choice. */
    val askedFor = mutableListOf<String?>()

    /** The name of every call, in order. */
    val calls = mutableListOf<String>()

    /** Run before and after a call has its effect; throw to make it fail, suspend to hold it up. */
    var before: suspend (call: String) -> Unit = {}
    var after: suspend (call: String) -> Unit = {}

    /** The connection breaks once this many bytes of a file have passed. */
    var breaksAfter = Int.MAX_VALUE

    /** The most that was ever handed over at once, in either direction. */
    var largestPiece = 0

    fun failOn(call: String, problem: BackupProblem) {
        before = { if (it == call) throw BackupException(problem) }
    }

    private suspend fun <T> call(name: String, effect: suspend () -> T): T {
        calls += name
        before(name)
        return effect().also { after(name) }
    }

    override suspend fun availability() = BackupAvailability.Available

    override suspend fun connect(account: String?): String? = call("connect") {
        askedFor += account
        this.account
    }

    override suspend fun list(): List<StoredBackup> = call("list") { stored.map { it.backup } }

    override suspend fun upload(facts: BackupFacts, content: PickedFile, size: Long) = call("upload") {
        val arrived = mutableListOf<ByteArray>()
        content.read { piece ->
            passes(piece)
            arrived += piece
            if (arrived.sumOf { it.size } > breaksAfter) throw BackupException(BackupProblem.Offline)
        }
        val whole = ByteArray(arrived.sumOf { it.size })
        arrived.fold(0) { at, piece -> piece.copyInto(whole, at).let { at + piece.size } }
        check(whole.size.toLong() == size) { "announced $size bytes, sent ${whole.size}" }
        stored.add(0, Stored(StoredBackup("backup-${++uploads}", facts), whole))
    }

    override suspend fun download(id: String, write: suspend (ByteArray) -> Unit) = call("download") {
        val content = stored.find { it.backup.id == id }?.content ?: throw BackupException(BackupProblem.Missing)
        for (start in content.indices step PIECE) {
            if (start > breaksAfter) throw BackupException(BackupProblem.Offline)
            content.copyOfRange(start, minOf(start + PIECE, content.size)).also(::passes).let { write(it) }
        }
    }

    override suspend fun delete(id: String) = call("delete") {
        stored.removeAll { it.backup.id == id }
        Unit
    }

    private fun passes(piece: ByteArray) {
        largestPiece = maxOf(largestPiece, piece.size)
    }

    private companion object {
        const val PIECE = 1_000
    }
}
