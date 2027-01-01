package com.typefree.ime.network

import com.typefree.ime.ime.PilotDeck
import com.typefree.ime.ime.PilotFailure
import com.typefree.ime.ime.PilotReport
import com.typefree.ime.ime.PilotStop
import com.typefree.ime.ime.guardPilot
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// Never open a second descriptor for this lock in the same process: closing it
// could release that process's kernel file lock on some platforms.
private val processLease = AtomicBoolean()

/** No backups, credentials, settings, utterances or generated final text in this ledger. */
internal class PilotBatchStore(private val directory: File) {
    private val root get() = File(directory, "synthetic-batches-v1")
    private val gate get() = File(root, "active.lock")

    // Old markers are presence-only. Never read contents, migrate, remove, or offer replay.
    fun legacySpent(): List<Int> = listOfNotNull(
        195.takeIf { File(directory, "synthetic-semantic-10-v1.used").exists() },
        196.takeIf { File(directory, "synthetic-semantic-10-196.used").exists() }
    )
    fun newTicket() = PilotTicket(this, UUID.randomUUID().toString())

    internal fun batchDirectory(id: String): File {
        guardPilot(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false), PilotStop.STORE)
        return File(root, id)
    }

    internal fun claim(id: String): PilotBatchLease {
        val batch = batchDirectory(id)
        return stored {
            guardPilot((root.isDirectory || root.mkdirs() || root.isDirectory) && !Files.isSymbolicLink(root.toPath()), PilotStop.STORE)
            guardPilot(processLease.compareAndSet(false, true), PilotStop.BUSY)
            var file: RandomAccessFile? = null
            var leased = false
            try {
                val handle = RandomAccessFile(gate, "rw").also { file = it }
                val lock = try { handle.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    ?: throw PilotFailure(PilotStop.BUSY)
                // A directory is the permanent claim. If a process dies after this line,
                // never reopen it for execution, even if the outcome file wasn't written.
                if (!batch.mkdir()) throw PilotFailure(if (batch.exists()) PilotStop.USED else PilotStop.STORE)
                PilotBatchLease(batch, handle, lock).also { leased = true }
            } finally {
                if (!leased) try { file?.close() } finally { processLease.set(false) }
            }
        }
    }

    fun recent(): List<PilotBatchHistory> {
        val ids = PilotDeck.cases().map { it.id }.toSet()
        return root.listFiles().orEmpty().asSequence()
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) &&
                runCatching { UUID.fromString(it.name).toString() == it.name }.getOrDefault(false) }
            .sortedByDescending { it.lastModified() }.take(8).map { batch ->
                val summary = File(batch, "result-v1")
                val outcome = runCatching {
                    if (!summary.isFile || summary.length() !in 1..4096) return@runCatching null
                    val lines = summary.readLines()
                    val reason = lines.first()
                    if (reason != "END") PilotStop.valueOf(reason)
                    require(lines.size <= ids.size + 1)
                    val seen = HashSet<String>()
                    val rows = lines.drop(1).map { line ->
                        val v = line.split('\t')
                        require(v.size == 8 && v[0] in ids && seen.add(v[0]))
                        require(v[1] == "—" || v[1].matches(Regex("[a-z?]+/[a-z?]+/[a-z?]+")))
                        require(v[2] in listOf("0", "1") && v[3] in listOf("0", "1") && v[4] in listOf("0", "1") &&
                            v[5] in listOf("0", "1") && v[6] in listOf("0", "1"))
                        val calls = v[7].toInt(); require(calls in 0..2)
                        PilotBatchRow(v[0], v[1], v[2] == "1", v[3] == "1", v[4] == "1", v[5] == "1", v[6] == "1", calls)
                    }
                    reason to rows
                }.getOrNull()
                val binding = runCatching {
                    val record = File(batch, "approval-v1")
                    if (record.length() != 12L || Files.isSymbolicLink(record.toPath())) null
                    else record.readText().takeIf { it.matches(bindingPattern) }
                }.getOrNull()
                PilotBatchHistory(batch.name.take(12), batch.lastModified(), binding, countDispatches(batch),
                    outcome?.first, outcome?.second.orEmpty())
            }.toList()
    }
}

internal class PilotTicket(private val store: PilotBatchStore, val id: String) {
    val displayId get() = id.take(12)
    fun spent() = store.batchDirectory(id).exists()
    internal fun claim() = store.claim(id)
}

internal data class PilotBatchRow(val id: String, val first: String, val modelOk: Boolean, val clientOk: Boolean,
                                  val localRefusal: Boolean, val wrote: Boolean, val undo: Boolean, val attempts: Int)
internal data class PilotBatchHistory(val displayId: String, val observedAt: Long, val binding: String?, val registered: Int,
                                      val outcome: String?, val rows: List<PilotBatchRow>)

private val bindingPattern = Regex("[0-9a-f]{8}-[0-9a-f]{3}")
private fun countDispatches(batch: File) = (1..PilotDeck.LIMIT).count { File(batch, "dispatch-$it").isFile }
private inline fun <T> stored(action: () -> T): T = try { action() }
    catch (e: PilotFailure) { throw e }
    catch (_: Exception) { throw PilotFailure(PilotStop.STORE) }

internal class PilotBatchLease(private val batch: File, private val file: RandomAccessFile,
                               private val lock: FileLock) : Closeable {
    private var registered = 0
    private val closed = AtomicBoolean()
    private var confirmed = false

    /** Keep only the opaque binding label shown at confirmation, not a credential fingerprint. */
    fun noteApproval(binding: String) = stored {
        guardPilot(lock.isValid && !confirmed && binding.matches(bindingPattern), PilotStop.STORE)
        val entry = File(batch, "approval-v1")
        guardPilot(entry.createNewFile(), PilotStop.STORE)
        FileOutputStream(entry).use { it.write(binding.toByteArray(Charsets.US_ASCII)); it.fd.sync() }
        confirmed = true
    }

    /** Before any I/O: may overcount a crash-at-send, never assume it was billed. */
    fun noteDispatch(count: Int) = stored {
        guardPilot(lock.isValid && confirmed && count == registered + 1 && count <= PilotDeck.LIMIT, PilotStop.STORE)
        val entry = File(batch, "dispatch-$count")
        guardPilot(entry.createNewFile(), PilotStop.STORE)
        FileOutputStream(entry).use { it.fd.sync() }
        registered = count
    }

    fun finish(report: PilotReport) = stored {
        guardPilot(lock.isValid && report.requests == registered && report.rows.size <= PilotDeck.cases().size, PilotStop.STORE)
        fun bit(ok: Boolean) = if (ok) "1" else "0"
        val summary = buildString {
            appendLine(report.stop?.name ?: "END")
            for (row in report.rows) appendLine(listOf(row.id, row.first, bit(row.modelOk), bit(row.clientOk),
                bit(row.failure != null), bit(row.writes > 0), bit(row.undo), row.calls.toString()).joinToString("\t"))
        }
        val temp = File(batch, "result-v1.tmp")
        val target = File(batch, "result-v1")
        guardPilot(!target.exists() && temp.createNewFile(), PilotStop.STORE)
        FileOutputStream(temp).use { it.write(summary.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Unit
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try { lock.release() } finally {
                try { file.close() } finally { processLease.set(false) }
            }
        }
    }
}
