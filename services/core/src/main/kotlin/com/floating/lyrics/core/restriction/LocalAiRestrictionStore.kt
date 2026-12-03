package com.floating.lyrics.core.restriction

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID

/** Write only the supplied staging file; publication belongs to the store. */
internal fun interface LocalJournalWriter {
    fun create(path: Path, bytes: ByteArray)
}

/**
 * Monotonic synthetic local disable. Not IAM, cloud storage, paid admission,
 * disaster recovery, or a transaction across the two storage directories.
 */
internal class LocalAiRestrictionStore(
    stateDirectory: Path,
    journalDirectory: Path,
    private val journalWriter: LocalJournalWriter = LocalJournalWriter(::writeImmutableLocalFile),
) {
    private val state = stateDirectory.toAbsolutePath().normalize()
    private val journal = journalDirectory.toAbsolutePath().normalize()
    private val stateFile = state.resolve("restriction-state.json")
    private val lockFile = state.resolve("restriction.lock")
    private val journalMarker = journal.resolve("journal-store.json")

    fun initializeSynthetic(): LocalRestrictionStatus = available {
        validatePaths()
        if (Files.exists(state, NOFOLLOW_LINKS) || Files.exists(journal, NOFOLLOW_LINKS)) unavailable()
        // Creation is deliberately non-recovering: a partial initialization is
        // not reset, adopted, overwritten or mistaken for a fresh empty store.
        Files.createDirectory(state)
        Files.createDirectory(journal)
        FileChannel.open(lockFile, CREATE_NEW, WRITE).use { channel ->
            channel.lock().use {
                val snapshot = LocalSnapshot(UUID.randomUUID().toString(), emptyList())
                writeImmutableLocalFile(journalMarker, LocalRestrictionFormat.journalMarkerBytes(snapshot.storeId))
                writeState(snapshot)
            }
        }
        status()
    }

    fun status(): LocalRestrictionStatus = locked {
        val loaded = load()
        val events = loaded.snapshot.events
        LocalRestrictionStatus(events.isNotEmpty(), loaded.confirmed, loaded.pending,
            events.any { it.target == null }, events.mapNotNull { it.target }.toSet())
    }

    fun disableAi(operationId: String, reason: String): LocalDisableResult = disable(operationId, reason, null)

    fun disableModel(operationId: String, reason: String, target: LocalModelTarget): LocalDisableResult =
        disable(operationId, reason, target)

    private fun disable(operationId: String, reason: String, model: LocalModelTarget?): LocalDisableResult {
        LocalRestrictionFormat.validateCommand(operationId, reason)
        return locked {
            val loaded = load()
            val snapshot = loaded.snapshot
            val existing = snapshot.events.find { it.operationId == operationId }
            if (existing != null && (existing.reasonCode != reason || existing.target != model)) throw LocalRestrictionConflictException()
            val event = existing ?: LocalAuditEvent(operationId, Instant.now().toString(), reason, model)
            if (existing == null) {
                if (snapshot.events.size >= LocalRestrictionFormat.maxEvents) unavailable()
                writeState(snapshot.copy(events = snapshot.events + event))
            }
            val bytes = LocalRestrictionFormat.journalBytes(snapshot.storeId, event)
            val target = journal.resolve(LocalRestrictionFormat.journalFileName(event))
            try {
                if (!Files.exists(target, NOFOLLOW_LINKS)) publishJournal(target, bytes)
                verifyBytes(target, bytes)
                LocalDisableResult(operationId, event.recordedAt, true, LocalRestrictionFormat.sha256(bytes))
            } catch (exception: Exception) {
                // The restrictive snapshot/audit commit already succeeded.
                // Never acknowledge a journal receipt that was not read back.
                LocalDisableResult(operationId, event.recordedAt, false, null)
            }
        }
    }

    private data class Loaded(val snapshot: LocalSnapshot, val confirmed: Int, val pending: Int)

    private fun load(): Loaded {
        if (!Files.isDirectory(state, NOFOLLOW_LINKS) || !Files.isDirectory(journal, NOFOLLOW_LINKS)) unavailable()
        val stateEntries = entries(state, 3)
        if (stateEntries.map { it.fileName.toString() }.toSet() != setOf("restriction.lock", "restriction-state.json")) unavailable()
        val snapshot = LocalRestrictionFormat.snapshot(LocalRestrictionFormat.read(stateFile))
        LocalRestrictionFormat.validateJournalMarker(LocalRestrictionFormat.read(journalMarker, 4_096), snapshot.storeId)
        val expected = snapshot.events.associateBy { LocalRestrictionFormat.journalFileName(it) }
        val files = entries(journal, LocalRestrictionFormat.maxEvents + 2)
        var confirmed = 0
        for (file in files) {
            if (file.fileName.toString() == "journal-store.json") continue
            // A journal event absent from the state is an old/unknown snapshot,
            // never evidence of an unrestricted state after rollback.
            val event = expected[file.fileName.toString()] ?: unavailable()
            verifyBytes(file, LocalRestrictionFormat.journalBytes(snapshot.storeId, event))
            confirmed++
        }
        return Loaded(snapshot, confirmed, snapshot.events.size - confirmed)
    }

    private fun entries(directory: Path, limit: Int): List<Path> = Files.list(directory).use { stream ->
        val entries = stream.limit(limit.toLong()).toList()
        if (entries.size >= limit) unavailable()
        entries
    }

    private fun writeState(snapshot: LocalSnapshot) {
        val temporary = state.resolve("pending-${UUID.randomUUID()}.json")
        try {
            writeImmutableLocalFile(temporary, LocalRestrictionFormat.snapshotBytes(snapshot))
            Files.move(temporary, stateFile, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun publishJournal(target: Path, bytes: ByteArray) {
        val temporary = journal.resolve("staged-journal-${UUID.randomUUID()}.tmp")
        try {
            journalWriter.create(temporary, bytes)
            verifyBytes(temporary, bytes)
            // A same-directory hard link publishes the complete inode with
            // exclusive name creation. ATOMIC_MOVE alone may replace an
            // existing target on some filesystems even without REPLACE_EXISTING.
            // Unsupported hard links remain explicitly unconfirmed, not a
            // weaker overwrite/copy fallback. This is local-only storage.
            Files.createLink(target, temporary)
        } finally {
            // Caught write errors can retry without adopting a partial final
            // entry. An orphan after process death is still unknown to load(),
            // so crash leftovers fail closed rather than being auto-erased.
            Files.deleteIfExists(temporary)
        }
    }

    private fun verifyBytes(target: Path, expected: ByteArray) {
        if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) unavailable()
        val actual = Files.newInputStream(target).use { it.readNBytes(expected.size + 1) }
        if (!actual.contentEquals(expected)) unavailable()
    }

    private fun validatePaths() {
        if (state.startsWith(journal) || journal.startsWith(state)) unavailable()
        for (path in listOf(state, journal)) {
            var current: Path? = path
            while (current != null) {
                if (Files.isSymbolicLink(current)) unavailable()
                current = current.parent
            }
        }
        if (Files.exists(state) && Files.exists(journal)) {
            val actualState = state.toRealPath()
            val actualJournal = journal.toRealPath()
            if (actualState.startsWith(actualJournal) || actualJournal.startsWith(actualState)) unavailable()
        }
    }

    private fun <T> locked(action: () -> T): T = available {
        validatePaths()
        if (!Files.isRegularFile(lockFile, NOFOLLOW_LINKS)) unavailable()
        FileChannel.open(lockFile, WRITE).use { channel ->
            val lock = channel.tryLock() ?: unavailable()
            lock.use { action() }
        }
    }

    private fun <T> available(action: () -> T): T = try {
        action()
    } catch (exception: LocalRestrictionConflictException) {
        throw exception
    } catch (exception: Exception) {
        throw LocalRestrictionUnavailableException()
    }

    private fun unavailable(): Nothing = throw LocalRestrictionUnavailableException()
}

private fun writeImmutableLocalFile(target: Path, bytes: ByteArray) {
    FileChannel.open(target, CREATE_NEW, WRITE).use { channel ->
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
        channel.force(true)
    }
}
