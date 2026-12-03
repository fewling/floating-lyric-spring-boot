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
 * Synthetic local restriction history. Not IAM, cloud storage, paid admission,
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

    fun status(baseline: LocalBaselineIdentity? = null): LocalRestrictionStatus = locked { status(load(), baseline) }

    private fun status(loaded: Loaded, baseline: LocalBaselineIdentity?): LocalRestrictionStatus {
        val events = loaded.snapshot.events
        val clearedIds = if (baseline == null) emptySet() else events.mapNotNull { event ->
            val change = event.change as? LocalBaselineClearChange
            if (change != null && change.baseline == baseline && event.operationId in loaded.confirmedIds &&
                change.disableOperationId in loaded.confirmedIds) change.disableOperationId else null
        }.toSet()
        val active = events.filter { it.change is LocalDisableChange && it.operationId !in clearedIds }
        val changes = active.map { it.change as LocalDisableChange }
        return LocalRestrictionStatus(active.isNotEmpty(), loaded.confirmed, loaded.pending,
            changes.any { it.target == null }, changes.mapNotNull { it.target }.toSet())
    }

    fun reconcile(baseline: LocalBaselineIdentity): LocalReconciliationResult = locked {
        val loaded = load()
        if (loaded.pending != 0) unavailable()
        LocalReconciliationResult(status(loaded, baseline), loaded.stateSha256)
    }

    fun clearForBaseline(operationId: String, reason: String, proof: String, disableOperationId: String,
        expectedStateSha256: String, baseline: LocalBaselineIdentity): LocalRestrictionOperationResult {
        LocalRestrictionFormat.validateCommand(operationId, reason)
        LocalRestrictionFormat.validateClearCommand(disableOperationId, proof, expectedStateSha256)
        val change = LocalBaselineClearChange(disableOperationId, expectedStateSha256, baseline, proof)
        return locked {
            val loaded = load()
            val snapshot = loaded.snapshot
            val existing = snapshot.events.find { it.operationId == operationId }
            if (existing != null && (existing.reasonCode != reason || existing.change != change)) {
                throw LocalRestrictionConflictException()
            }
            // A retry can complete its own prepared journal, not reconcile any
            // other incomplete operation or adopt a new state watermark.
            if (snapshot.events.any { it.operationId !in loaded.confirmedIds && it.operationId != existing?.operationId }) unavailable()
            if (existing == null) {
                if (loaded.stateSha256 != expectedStateSha256) throw LocalRestrictionConflictException()
                val disabled = snapshot.events.find { it.operationId == disableOperationId }
                if (disabled?.change !is LocalDisableChange) throw LocalRestrictionConflictException()
            }
            val event = existing ?: LocalAuditEvent(operationId, Instant.now().toString(), reason, change)
            if (existing == null) append(snapshot, event)
            // Prepared clears remain inert until this independent journal's
            // exact bytes are read back. No cross-directory transaction.
            confirm(snapshot.storeId, event)
        }
    }

    fun disableAi(operationId: String, reason: String): LocalRestrictionOperationResult = disable(operationId, reason, null)

    fun disableModel(operationId: String, reason: String, target: LocalModelTarget): LocalRestrictionOperationResult =
        disable(operationId, reason, target)

    private fun disable(operationId: String, reason: String, model: LocalModelTarget?): LocalRestrictionOperationResult {
        LocalRestrictionFormat.validateCommand(operationId, reason)
        val change = LocalDisableChange(model)
        return locked {
            val loaded = load()
            val snapshot = loaded.snapshot
            val existing = snapshot.events.find { it.operationId == operationId }
            if (existing != null && (existing.reasonCode != reason || existing.change != change)) throw LocalRestrictionConflictException()
            val event = existing ?: LocalAuditEvent(operationId, Instant.now().toString(), reason, change)
            if (existing == null) append(snapshot, event)
            confirm(snapshot.storeId, event)
        }
    }

    private fun append(snapshot: LocalSnapshot, event: LocalAuditEvent) {
        if (snapshot.events.size >= LocalRestrictionFormat.maxEvents) unavailable()
        writeState(snapshot.copy(events = snapshot.events + event))
    }

    private fun confirm(storeId: String, event: LocalAuditEvent): LocalRestrictionOperationResult {
        val bytes = LocalRestrictionFormat.journalBytes(storeId, event)
        val target = journal.resolve(LocalRestrictionFormat.journalFileName(event))
        return try {
            if (!Files.exists(target, NOFOLLOW_LINKS)) publishJournal(target, bytes)
            verifyBytes(target, bytes)
            LocalRestrictionOperationResult(event.operationId, event.recordedAt, true, LocalRestrictionFormat.sha256(bytes))
        } catch (exception: Exception) {
            // A disable stays restrictive; a clear stays inert. Never return
            // a receipt that was not verified from the independent journal.
            LocalRestrictionOperationResult(event.operationId, event.recordedAt, false, null)
        }
    }

    private data class Loaded(val snapshot: LocalSnapshot, val stateSha256: String, val confirmedIds: Set<String>) {
        val confirmed: Int get() = confirmedIds.size
        val pending: Int get() = snapshot.events.size - confirmed
    }

    private fun load(): Loaded {
        if (!Files.isDirectory(state, NOFOLLOW_LINKS) || !Files.isDirectory(journal, NOFOLLOW_LINKS)) unavailable()
        val stateEntries = entries(state, 3)
        if (stateEntries.map { it.fileName.toString() }.toSet() != setOf("restriction.lock", "restriction-state.json")) unavailable()
        val document = LocalRestrictionFormat.readDocument(stateFile)
        val snapshot = LocalRestrictionFormat.snapshot(document.value)
        LocalRestrictionFormat.validateJournalMarker(LocalRestrictionFormat.read(journalMarker, 4_096), snapshot.storeId)
        val expected = snapshot.events.associateBy { LocalRestrictionFormat.journalFileName(it) }
        val files = entries(journal, LocalRestrictionFormat.maxEvents + 2)
        val confirmedIds = mutableSetOf<String>()
        for (file in files) {
            if (file.fileName.toString() == "journal-store.json") continue
            // A journal event absent from the state is an old/unknown snapshot,
            // never evidence of an unrestricted state after rollback.
            val event = expected[file.fileName.toString()] ?: unavailable()
            verifyBytes(file, LocalRestrictionFormat.journalBytes(snapshot.storeId, event))
            confirmedIds.add(event.operationId)
        }
        return Loaded(snapshot, document.sha256, confirmedIds)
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
