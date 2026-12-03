package com.floating.lyrics.core

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.restriction.LocalJournalWriter
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class LocalAiRestrictionCliTest {
    @Test
    fun `publication never replaces an entry created while a complete journal file is staged`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        // Known SHA-256 of the operation ID under the published local format,
        // independent of the store's private filename implementation.
        val finalEntry = storage.journal.resolve("event-442b0f40520d5e1b0fbe10b819a44b8d7db90089583eb1230a3bc328befd27c6.json")
        val collision = "Synthetic pre-existing entry; must not be replaced.".toByteArray(Charsets.UTF_8)
        var staging: Path? = null
        val store = LocalAiRestrictionStore(storage.state, storage.journal, LocalJournalWriter { temporary, bytes ->
            staging = temporary
            FileChannel.open(temporary, CREATE_NEW, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            // Inject competing name creation before publication, not mutation
            // of an already-published immutable journal entry.
            Files.write(finalEntry, collision, CREATE_NEW, WRITE)
        })
        val attempted = store.disableAi("synthetic-publication-collision-1", "synthetic-rehearsal")
        assertFalse(attempted.confirmed)
        assertEquals(null, attempted.receiptSha256)
        assertArrayEquals(collision, Files.readAllBytes(finalEntry))
        assertFalse(Files.exists(checkNotNull(staging)))
        assertUnavailable(cli(storage, "status"))
        Files.delete(finalEntry) // exact injected competing entry only
        val retry = cli(storage, "disable-ai", "--operation-id", "synthetic-publication-collision-1", "--reason", "synthetic-rehearsal")
        assertEquals(0, retry.exit, retry.raw)
        assertEquals(attempted.recordedAt, retry.body.get("recordedAt").stringValue())
    }

    @Test
    fun `partial journal writes cannot strand same operation retry after an unconfirmed result`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        var failedDestination: Path? = null
        val store = LocalAiRestrictionStore(storage.state, storage.journal, LocalJournalWriter { target, bytes ->
            // This is a mid-write IO fault at the real writer seam, not
            // corruption forged after a completed journal publication.
            FileChannel.open(target, CREATE_NEW, WRITE).use { channel ->
                channel.write(ByteBuffer.wrap(bytes.copyOfRange(0, 24)))
                channel.force(true)
            }
            failedDestination = target
            throw IOException("Synthetic interrupted journal write")
        })
        val attempted = store.disableAi("synthetic-partial-write-1", "synthetic-rehearsal")
        assertFalse(attempted.confirmed)
        assertEquals(null, attempted.receiptSha256)
        val pending = cli(storage, "status")
        assertEquals(0, pending.exit, pending.raw)
        assertTrue(pending.body.get("restricted").booleanValue())
        assertEquals(1, pending.body.get("unconfirmedOperationCount").intValue())
        val retry = cli(storage, "disable-ai", "--operation-id", "synthetic-partial-write-1", "--reason", "synthetic-rehearsal")
        assertEquals(0, retry.exit, retry.raw)
        assertEquals("CONFIRMED_LOCAL", retry.body.get("outcome").stringValue())
        assertEquals(attempted.recordedAt, retry.body.get("recordedAt").stringValue())
        assertFalse(Files.exists(checkNotNull(failedDestination)), "caught partial staging writes must be cleaned up")
        val status = cli(storage, "status")
        assertTrue(status.body.get("restricted").booleanValue())
        assertEquals(1, status.body.get("confirmedOperationCount").intValue())
        assertEquals(0, status.body.get("unconfirmedOperationCount").intValue())
    }

    @Test
    fun `a stale snapshot cannot ignore the journal and pending or corrupt journal data remains restricted or unavailable until repaired`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val stateFile = storage.state.resolve("restriction-state.json")
        val initialState = Files.readAllBytes(stateFile)
        val first = cli(storage, "disable-ai", "--operation-id", "synthetic-journal-1", "--reason", "synthetic-rehearsal")
        assertEquals(0, first.exit, first.raw)
        val restrictedState = Files.readAllBytes(stateFile)
        Files.write(stateFile, initialState)
        assertUnavailable(cli(storage, "status"))
        Files.write(stateFile, restrictedState)
        assertTrue(cli(storage, "status").body.get("restricted").booleanValue())

        val eventFile = Files.list(storage.journal).use { entries ->
            entries.filter { it.fileName.toString().startsWith("event-") }.findFirst().orElseThrow()
        }
        val eventBytes = Files.readAllBytes(eventFile)
        Files.delete(eventFile)
        val pending = cli(storage, "status")
        assertEquals(0, pending.exit, pending.raw)
        assertTrue(pending.body.get("restricted").booleanValue())
        assertEquals(1, pending.body.get("unconfirmedOperationCount").intValue())
        val retry = cli(storage, "disable-ai", "--operation-id", "synthetic-journal-1", "--reason", "synthetic-rehearsal")
        assertEquals(first.body, retry.body)
        assertArrayEquals(eventBytes, Files.readAllBytes(eventFile))
        Files.write(eventFile, eventBytes + byteArrayOf(32))
        assertUnavailable(cli(storage, "status"))
        Files.write(eventFile, eventBytes)

        val markerFile = storage.journal.resolve("journal-store.json")
        val marker = Files.readAllBytes(markerFile)
        Files.writeString(markerFile, "{}")
        assertUnavailable(cli(storage, "status"))
        Files.write(markerFile, marker)
        // A synthetic crash-leftover filename remains unknown. The reader
        // must not silently adopt or auto-delete staging files.
        val unexpected = storage.journal.resolve("staged-journal-synthetic-crash.tmp")
        Files.writeString(unexpected, "{}")
        assertUnavailable(cli(storage, "status"))
        assertTrue(Files.exists(unexpected))
        Files.delete(unexpected)
        val recovered = cli(storage, "status")
        assertEquals(0, recovered.exit, recovered.raw)
        assertTrue(recovered.body.get("restricted").booleanValue())
        assertEquals(1, recovered.body.get("confirmedOperationCount").intValue())
        assertArrayEquals(restrictedState, Files.readAllBytes(stateFile))
    }

    @Test
    fun `concurrent operator processes can retry lock contention without losing or duplicating audit events`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val identifiers = (1..4).map { "synthetic-concurrent-$it" }
        val processes = identifiers.map { operationId ->
            startCli(storage, "disable-ai", "--operation-id", operationId, "--reason", "synthetic-rehearsal")
        }
        val results = try {
            processes.map(::awaitCli)
        } finally {
            processes.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
        }
        assertTrue(results.any { it.exit == 0 }, "at least one writer must acquire the store lock")
        results.forEach { assertTrue(it.exit == 0 || it.exit == 4, it.raw) }
        for (operationId in identifiers) {
            val retry = cli(storage, "disable-ai", "--operation-id", operationId, "--reason", "synthetic-rehearsal")
            assertEquals(0, retry.exit, retry.raw)
        }
        val status = cli(storage, "status")
        assertEquals(0, status.exit, status.raw)
        assertTrue(status.body.get("restricted").booleanValue())
        assertEquals(4, status.body.get("confirmedOperationCount").intValue())
        assertEquals(0, status.body.get("unconfirmedOperationCount").intValue())
    }

    @Test
    fun `missing malformed oversized or unknown state cannot establish an unrestricted status and exact repair recovers`() {
        val storage = freshStorage()
        val missing = cli(storage, "status")
        assertEquals(4, missing.exit, missing.raw)
        assertFalse(missing.body.has("restricted"))
        assertFalse(Files.exists(storage.state))
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val file = storage.state.resolve("restriction-state.json")
        val original = Files.readAllBytes(file)
        val valid = original.toString(Charsets.UTF_8)
        val event = """{"operationId":"synthetic-state-event","action":"DISABLE_AI","actor":"synthetic-local-operator","recordedAt":"2026-01-01T00:00:00Z","reasonCode":"synthetic-rehearsal"}"""
        val invalid = listOf(
            "{}".toByteArray(),
            (valid + "{}").toByteArray(),
            valid.replaceFirst("{", "{\"formatVersion\":2,").toByteArray(),
            valid.replace("\"formatVersion\":1", "\"formatVersion\":1.0").toByteArray(),
            valid.replace("\"synthetic\":true", "\"synthetic\":false").toByteArray(),
            valid.replace(Regex("\"storeId\":\"[^\"]+\""), "\"storeId\":\"invalid\"").toByteArray(),
            valid.replace("\"events\":[]", "\"events\":null").toByteArray(),
            valid.replace("\"events\":[]", "\"events\":[],\"ttl\":0").toByteArray(),
            valid.replace("\"events\":[]", "\"events\":[$event]").replace("synthetic-local-operator", "caller-owned-actor").toByteArray(),
            valid.replace("\"events\":[]", "\"events\":[$event]").replace("DISABLE_AI", "ENABLE_AI").toByteArray(),
            valid.replace("\"events\":[]", "\"events\":[$event]").replace("2026-01-01T00:00:00Z", "not-a-time").toByteArray(),
            byteArrayOf(0xc3.toByte(), 0x28),
            valid.toByteArray(Charsets.UTF_16),
            ByteArray(1_048_577) { 32 },
        )
        for ((index, candidate) in invalid.withIndex()) {
            Files.write(file, candidate)
            val rejected = cli(storage, "status")
            assertEquals(4, rejected.exit, "candidate $index: ${rejected.raw}")
            assertFalse(rejected.body.has("restricted"), "candidate $index")
            assertEquals(4, cli(storage, "initialize-synthetic").exit, "candidate $index cannot be reinitialized")
            assertArrayEquals(candidate, Files.readAllBytes(file))
            Files.write(file, original)
            val recovered = cli(storage, "status")
            assertEquals(0, recovered.exit, "candidate $index: ${recovered.raw}")
            assertFalse(recovered.body.get("restricted").booleanValue())
        }
    }

    @Test
    fun `unsupported enabling clearing quota identity and command edits are rejected without creating storage or echoing input`() {
        val storage = freshStorage()
        for (command in listOf("enable-ai", "clear", "clear-ai", "disable-model", "set-quota", "reset", "deploy")) {
            val rejected = cli(storage, command)
            assertEquals(64, rejected.exit, rejected.raw)
            assertEquals("INVALID_COMMAND", rejected.body.get("outcome").stringValue())
            assertFalse(rejected.body.has("restricted"))
        }
        val secretMarker = "SYNTHETIC-DO-NOT-ECHO"
        val invalidArguments = listOf(
            arrayOf("--operation-id", "", "--reason", "synthetic-rehearsal"),
            arrayOf("--operation-id", "../escape", "--reason", "synthetic-rehearsal"),
            arrayOf("--operation-id", "x".repeat(65), "--reason", "synthetic-rehearsal"),
            arrayOf("--operation-id", "synthetic", "--reason", "reason with spaces"),
            arrayOf("--operation-id", "synthetic", "--reason", "x".repeat(129)),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--actor", secretMarker),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--recorded-at", secretMarker),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--quota", "100"),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--ttl", "1"),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--production", "true"),
            arrayOf("--operation-id", "synthetic", "--reason", "synthetic", "--synthetic-local-only"),
        )
        for ((index, arguments) in invalidArguments.withIndex()) {
            val rejected = cli(storage, "disable-ai", *arguments)
            assertEquals(64, rejected.exit, "case $index: ${rejected.raw}")
            assertFalse(rejected.raw.contains(secretMarker))
            assertFalse(rejected.raw.contains(storage.state.toString()))
            assertFalse(rejected.body.has("restricted"))
        }
        val noOptIn = cli(storage, "status", synthetic = false)
        assertEquals(64, noOptIn.exit, noOptIn.raw)
        assertFalse(Files.exists(storage.state))
        assertFalse(Files.exists(storage.journal))
    }

    @Test
    fun `confirmed retries reuse their receipt and conflicting requests or initialization cannot erase audit state`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val first = cli(storage, "disable-ai", "--operation-id", "synthetic-idempotent-1", "--reason", "synthetic-rehearsal")
        assertEquals(0, first.exit, first.raw)
        val original = Files.readAllBytes(storage.state.resolve("restriction-state.json"))
        val repeated = cli(storage, "disable-ai", "--operation-id", "synthetic-idempotent-1", "--reason", "synthetic-rehearsal")
        assertEquals(first.body, repeated.body)
        val conflict = cli(storage, "disable-ai", "--operation-id", "synthetic-idempotent-1", "--reason", "different-synthetic-reason")
        assertEquals(3, conflict.exit, conflict.raw)
        assertEquals("OPERATION_CONFLICT", conflict.body.get("outcome").stringValue())
        assertFalse(conflict.raw.contains("different-synthetic-reason"))
        assertEquals(4, cli(storage, "initialize-synthetic").exit)
        assertArrayEquals(original, Files.readAllBytes(storage.state.resolve("restriction-state.json")))
        val status = cli(storage, "status")
        assertTrue(status.body.get("restricted").booleanValue())
        assertEquals(1, status.body.get("confirmedOperationCount").intValue())
    }

    @Test
    fun `journal write failure after state commit stays unconfirmed and a real operator retry confirms the original event`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        var blockedDestination: Path? = null
        var fileSystemRejection: String? = null
        val store = LocalAiRestrictionStore(storage.state, storage.journal, LocalJournalWriter { target, bytes ->
            // Deliberately inject a filesystem collision after the store has
            // committed its restrictive state. The actual CREATE_NEW write
            // below fails in the OS; this is not a cloud/permission test.
            Files.createDirectory(target)
            blockedDestination = target
            try {
                FileChannel.open(target, CREATE_NEW, WRITE).use { channel -> channel.write(ByteBuffer.wrap(bytes)) }
            } catch (exception: FileSystemException) {
                fileSystemRejection = exception.javaClass.simpleName
                throw exception
            }
        })
        val attempted = store.disableAi("synthetic-retry-1", "synthetic-journal-recovery")
        assertTrue(fileSystemRejection in setOf("FileAlreadyExistsException", "AccessDeniedException"),
            "the injected collision must reach the actual OS file write: $fileSystemRejection")
        println("Injected after-state filesystem collision: $fileSystemRejection")
        assertFalse(attempted.confirmed)
        assertEquals(null, attempted.receiptSha256)
        assertFalse(Files.exists(checkNotNull(blockedDestination)), "caught staging collision must be cleaned up")
        val pending = cli(storage, "status")
        assertEquals(0, pending.exit, pending.raw)
        assertTrue(pending.body.get("restricted").booleanValue())
        assertEquals(1, pending.body.get("unconfirmedOperationCount").intValue())
        val retried = cli(storage, "disable-ai", "--operation-id", "synthetic-retry-1", "--reason", "synthetic-journal-recovery")
        assertEquals(0, retried.exit, retried.raw)
        assertEquals(attempted.recordedAt, retried.body.get("recordedAt").stringValue())
        assertEquals("CONFIRMED_LOCAL", retried.body.get("outcome").stringValue())
        assertEquals(0, cli(storage, "status").body.get("unconfirmedOperationCount").intValue())
    }

    @Test
    fun `fresh storage can be initialized disabled and reopened from separate operator processes`() {
        val storage = freshStorage()
        val initialized = cli(storage, "initialize-synthetic")
        assertEquals(0, initialized.exit, initialized.raw)
        assertFalse(initialized.body.get("restricted").booleanValue())
        val unrestricted = cli(storage, "status")
        assertEquals(0, unrestricted.exit, unrestricted.raw)
        assertFalse(unrestricted.body.get("restricted").booleanValue())

        val disabled = cli(storage, "disable-ai", "--operation-id", "synthetic-disable-1", "--reason", "synthetic-rehearsal")
        assertEquals(0, disabled.exit, disabled.raw)
        assertEquals("CONFIRMED_LOCAL", disabled.body.get("outcome").stringValue())
        assertTrue(disabled.body.get("restricted").booleanValue())
        assertEquals("synthetic-disable-1", disabled.body.get("operationId").stringValue())
        assertTrue(disabled.body.get("journalReceipt").get("sha256").stringValue().matches(Regex("[0-9a-f]{64}")))
        assertFalse(disabled.raw.contains("synthetic-rehearsal"))
        assertFalse(disabled.raw.contains(storage.state.toString()))
        assertFalse(disabled.raw.contains(storage.journal.toString()))

        val reopened = cli(storage, "status")
        assertEquals(0, reopened.exit, reopened.raw)
        assertTrue(reopened.body.get("restricted").booleanValue())
        assertTrue(reopened.body.get("synthetic").booleanValue())
        assertFalse(reopened.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(reopened.body.get("paidWorkAuthorized").booleanValue())
    }

    private data class Storage(val state: Path, val journal: Path)

    private fun freshStorage(): Storage {
        val root = Files.createDirectories(Path.of("build", "local-restriction-cli-tests"))
        val cohort = Files.createTempDirectory(root, "cli-").toAbsolutePath()
        return Storage(cohort.resolve("state"), cohort.resolve("journal"))
    }

    private fun cli(storage: Storage, command: String, vararg extra: String, synthetic: Boolean = true): LocalOperatorResult =
        awaitCli(startCli(storage, command, *extra, synthetic = synthetic))

    private fun assertUnavailable(result: LocalOperatorResult) {
        assertEquals(4, result.exit, result.raw)
        assertEquals("RESTRICTION_UNAVAILABLE", result.body.get("outcome").stringValue())
        assertFalse(result.body.has("restricted"))
    }

    private fun startCli(storage: Storage, command: String, vararg extra: String, synthetic: Boolean = true): Process =
        LocalRestrictionOperatorProcess.start(storage.state, storage.journal, command, *extra, synthetic = synthetic)

    private fun awaitCli(process: Process): LocalOperatorResult = LocalRestrictionOperatorProcess.await(process)
}
