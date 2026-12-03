package com.floating.lyrics.core

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.restriction.LocalBaselineIdentity
import com.floating.lyrics.core.restriction.LocalBaselineClearChange
import com.floating.lyrics.core.restriction.LocalJournalWriter
import com.floating.lyrics.core.restriction.LocalModelTarget
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

class LocalBaselineClearCliTest {
    @Test
    fun `reconciliation returns the exact reviewed state watermark for a validated baseline`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        assertEquals(0, cli(storage, "disable-ai", "--operation-id", "synthetic-global", "--reason", "synthetic-review").exit)
        val file = storage.state.resolve("restriction-state.json")
        val noncanonical = (" \n" + Files.readString(file) + "\n  ").toByteArray(Charsets.UTF_8)
        Files.write(file, noncanonical)
        val baseline = baseline(storage.root)
        val reconciled = cli(storage, "reconcile", *baseline.arguments())
        assertEquals(0, reconciled.exit, reconciled.raw)
        assertEquals("RECONCILED_LOCAL", reconciled.body.get("outcome").stringValue())
        assertEquals(sha256(Files.readAllBytes(storage.state.resolve("restriction-state.json"))),
            reconciled.body.get("stateSha256").stringValue())
        assertEquals(1, reconciled.body.get("confirmedOperationCount").intValue())
        assertEquals(0, reconciled.body.get("unconfirmedOperationCount").intValue())
        assertArrayEquals(noncanonical, Files.readAllBytes(file), "reconciliation must not normalize or rewrite reviewed bytes")
    }

    @Test
    fun `a confirmed clear releases one global disable only for its exact baseline and keeps original receipt`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val disabled = cli(storage, "disable-ai", "--operation-id", "synthetic-global", "--reason", "synthetic-review")
        assertEquals(0, disabled.exit, disabled.raw)
        val baseline = baseline(storage.root)
        val reconciled = cli(storage, "reconcile", *baseline.arguments())
        assertEquals(0, reconciled.exit, reconciled.raw)
        val arguments = baseline.arguments() + arrayOf("--operation-id", "synthetic-clear", "--reason", "synthetic-reviewed",
            "--proof", "synthetic-proof", "--disable-operation-id", "synthetic-global", "--expected-state-sha256",
            reconciled.body.get("stateSha256").stringValue())
        val cleared = cli(storage, "clear-for-baseline", *arguments)
        assertEquals(0, cleared.exit, cleared.raw)
        assertEquals("CLEAR_FOR_BASELINE", cleared.body.get("action").stringValue())
        assertFalse(cleared.body.has("restricted"))
        assertTrue(cleared.body.has("journalReceipt"))
        val effective = cli(storage, "reconcile", *baseline.arguments())
        assertEquals(0, effective.exit, effective.raw)
        assertFalse(effective.body.get("restricted").booleanValue())
        assertFalse(effective.body.get("globalAiRestricted").booleanValue())
        assertEquals(0, effective.body.get("modelRestrictionCount").intValue())
        assertEquals(2, effective.body.get("confirmedOperationCount").intValue())
        assertTrue(cli(storage, "status").body.get("globalAiRestricted").booleanValue())
        assertEquals(cleared.body, cli(storage, "clear-for-baseline", *arguments).body)
        assertEquals(disabled.body, cli(storage, "disable-ai", "--operation-id", "synthetic-global", "--reason", "synthetic-review").body)
    }

    @Test
    fun `clearing one of two model disables leaves the other and later global disables active`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-model-one")).exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-model-two")).exit)
        val baseline = baseline(storage.root)
        val other = baseline(storage.root, "other", "c".repeat(40))
        val firstArguments = clearArguments(storage, baseline, "synthetic-clear-one", "synthetic-model-one")
        val first = cli(storage, "clear-for-baseline", *firstArguments)
        assertEquals(0, first.exit, first.raw)
        val oneLeft = cli(storage, "reconcile", *baseline.arguments())
        assertTrue(oneLeft.body.get("restricted").booleanValue())
        assertFalse(oneLeft.body.get("globalAiRestricted").booleanValue())
        assertEquals(1, oneLeft.body.get("modelRestrictionCount").intValue())

        val second = cli(storage, "clear-for-baseline", *clearArguments(storage, baseline, "synthetic-clear-two", "synthetic-model-two"))
        assertEquals(0, second.exit, second.raw)
        assertFalse(cli(storage, "reconcile", *baseline.arguments()).body.get("restricted").booleanValue())
        val mismatched = cli(storage, "reconcile", *other.arguments())
        assertTrue(mismatched.body.get("restricted").booleanValue())
        assertEquals(1, mismatched.body.get("modelRestrictionCount").intValue())
        assertTrue(cli(storage, "status").body.get("restricted").booleanValue())

        assertEquals(0, cli(storage, "disable-ai", "--operation-id", "synthetic-later-global", "--reason", "synthetic-review").exit)
        val beforeRetry = storedBytes(storage)
        assertEquals(first.body, cli(storage, "clear-for-baseline", *firstArguments).body)
        assertSameFiles(beforeRetry, storage)
        val withLater = cli(storage, "reconcile", *baseline.arguments())
        assertTrue(withLater.body.get("restricted").booleanValue())
        assertTrue(withLater.body.get("globalAiRestricted").booleanValue())
        assertEquals(0, withLater.body.get("modelRestrictionCount").intValue())
        assertEquals(5, withLater.body.get("confirmedOperationCount").intValue())
    }

    @Test
    fun `a newer disable or even a byte-only state change invalidates a reviewed clear without mutation`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-original")).exit)
        val baseline = baseline(storage.root)
        val stale = clearArguments(storage, baseline, "synthetic-stale-clear", "synthetic-original")
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-newer", id = "synthetic-other-model")).exit)
        val beforeNewer = storedBytes(storage)
        assertEquals(3, cli(storage, "clear-for-baseline", *stale).exit)
        assertSameFiles(beforeNewer, storage)

        val reviewed = clearArguments(storage, baseline, "synthetic-byte-stale", "synthetic-original")
        val stateFile = storage.state.resolve("restriction-state.json")
        Files.writeString(stateFile, "\n" + Files.readString(stateFile))
        val beforeBytes = storedBytes(storage)
        assertEquals(3, cli(storage, "clear-for-baseline", *reviewed).exit)
        assertSameFiles(beforeBytes, storage)

        val absent = clearArguments(storage, baseline, "synthetic-absent-clear", "synthetic-absent-disable")
        assertEquals(3, cli(storage, "clear-for-baseline", *absent).exit)
        assertSameFiles(beforeBytes, storage)
        assertEquals(2, cli(storage, "reconcile", *baseline.arguments()).body.get("modelRestrictionCount").intValue())
    }

    @Test
    fun `a prepared clear is inert until its own journal confirms and a missing disable receipt reinstates restriction`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val disabled = cli(storage, "disable-model", *modelArguments("synthetic-pending-model"))
        assertEquals(0, disabled.exit, disabled.raw)
        val baseline = baseline(storage.root)
        val reviewed = cli(storage, "reconcile", *baseline.arguments()).body.get("stateSha256").stringValue()
        var staging: Path? = null
        val interrupted = LocalAiRestrictionStore(storage.state, storage.journal, LocalJournalWriter { temporary, bytes ->
            staging = temporary
            FileChannel.open(temporary, CREATE_NEW, WRITE).use { file ->
                file.write(ByteBuffer.wrap(bytes.copyOfRange(0, 24)))
                file.force(true)
            }
            throw IOException("Synthetic clear journal interruption")
        }).clearForBaseline("synthetic-pending-clear", "synthetic-reviewed", LocalBaselineClearChange(
            disableOperationId = "synthetic-pending-model", expectedStateSha256 = reviewed,
            baseline = baseline.identity(), proofCode = "synthetic-proof"))
        assertFalse(interrupted.confirmed)
        assertEquals(null, interrupted.receiptSha256)
        assertFalse(Files.exists(checkNotNull(staging)))
        val store = LocalAiRestrictionStore(storage.state, storage.journal)
        val pending = store.status(baseline.identity())
        assertTrue(pending.restricted)
        assertFalse(pending.globalAiRestricted)
        assertEquals(setOf(LocalModelTarget("cloud_function", "gemini", "synthetic-model")), pending.modelTargets)
        assertEquals(1, pending.confirmedOperationCount)
        assertEquals(1, pending.unconfirmedOperationCount)
        val pendingBytes = storedBytes(storage)
        assertEquals(4, cli(storage, "reconcile", *baseline.arguments()).exit)
        val refused = baseline.arguments() + clearOptions("synthetic-other-clear", "synthetic-pending-model",
            sha256(Files.readAllBytes(storage.state.resolve("restriction-state.json"))))
        assertEquals(4, cli(storage, "clear-for-baseline", *refused).exit)
        assertSameFiles(pendingBytes, storage)

        val retryArguments = baseline.arguments() + clearOptions("synthetic-pending-clear", "synthetic-pending-model", reviewed)
        val retried = cli(storage, "clear-for-baseline", *retryArguments)
        assertEquals(0, retried.exit, retried.raw)
        assertEquals(interrupted.recordedAt, retried.body.get("recordedAt").stringValue())
        assertFalse(store.status(baseline.identity()).restricted)
        val confirmedBytes = storedBytes(storage)
        assertEquals(retried.body, cli(storage, "clear-for-baseline", *retryArguments).body)
        assertSameFiles(confirmedBytes, storage)

        val originalReceipt = journalForReceipt(storage, disabled.body.get("journalReceipt").get("sha256").stringValue())
        val backup = storage.root.resolve("original-disable-receipt.backup")
        Files.move(originalReceipt, backup)
        assertTrue(store.status(baseline.identity()).restricted)
        assertEquals(1, store.status(baseline.identity()).unconfirmedOperationCount)
        assertEquals(4, cli(storage, "reconcile", *baseline.arguments()).exit)
        assertEquals(4, cli(storage, "clear-for-baseline", *retryArguments).exit)
        Files.move(backup, originalReceipt)
        assertFalse(store.status(baseline.identity()).restricted)
        assertEquals(retried.body, cli(storage, "clear-for-baseline", *retryArguments).body)
        assertSameFiles(confirmedBytes, storage)
    }

    @Test
    fun `other pending journal entries block reconcile and clear while a further disable stays available`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val baseline = baseline(storage.root)
        val target = LocalModelTarget("cloud_function", "gemini", "synthetic-model")
        val unconfirmed = LocalAiRestrictionStore(storage.state, storage.journal,
            LocalJournalWriter { _, _ -> throw IOException("Synthetic pending disable") })
            .disableModel("synthetic-unconfirmed-model", "synthetic-review", target)
        assertFalse(unconfirmed.confirmed)
        val before = storedBytes(storage)
        assertEquals(4, cli(storage, "reconcile", *baseline.arguments()).exit)
        val pendingClear = baseline.arguments() + clearOptions("synthetic-not-reconciled", "synthetic-unconfirmed-model",
            sha256(Files.readAllBytes(storage.state.resolve("restriction-state.json"))))
        assertEquals(4, cli(storage, "clear-for-baseline", *pendingClear).exit)
        assertSameFiles(before, storage)
        assertEquals(0, cli(storage, "disable-ai", "--operation-id", "synthetic-additional-global", "--reason", "synthetic-review").exit)
        val further = cli(storage, "status")
        assertTrue(further.body.get("globalAiRestricted").booleanValue())
        assertEquals(1, further.body.get("unconfirmedOperationCount").intValue())
        val recovered = cli(storage, "disable-model", *modelArguments("synthetic-unconfirmed-model"))
        assertEquals(0, recovered.exit, recovered.raw)
        assertEquals(unconfirmed.recordedAt, recovered.body.get("recordedAt").stringValue())
        assertEquals(0, cli(storage, "reconcile", *baseline.arguments()).exit)
    }

    @Test
    fun `clear retries reject changed immutable payload and malformed or unreadable input without mutation`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-disabled-one")).exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-disabled-two", "synthetic-second-model")).exit)
        val baseline = baseline(storage.root)
        val other = baseline(storage.root, "other", "c".repeat(40))
        val arguments = clearArguments(storage, baseline, "synthetic-exact-clear", "synthetic-disabled-one")
        val cleared = cli(storage, "clear-for-baseline", *arguments)
        assertEquals(0, cleared.exit, cleared.raw)
        assertFalse(cleared.raw.contains("synthetic-reviewed"))
        assertFalse(cleared.raw.contains("synthetic-proof"))
        val before = storedBytes(storage)
        val conflicts = listOf(
            replaceOption(arguments, "--reason", "synthetic-other-reason"),
            replaceOption(arguments, "--proof", "synthetic-other-proof"),
            replaceOption(arguments, "--disable-operation-id", "synthetic-disabled-two"),
            replaceOption(arguments, "--expected-state-sha256", sha256(Files.readAllBytes(storage.state.resolve("restriction-state.json")))),
            other.arguments() + arguments.drop(baseline.arguments().size).toTypedArray(),
            replaceOption(arguments, "--operation-id", "synthetic-disabled-one"),
        )
        for (request in conflicts) {
            val result = cli(storage, "clear-for-baseline", *request)
            assertEquals(3, result.exit, result.raw)
            assertSameFiles(before, storage)
        }
        assertEquals(3, cli(storage, "disable-ai", "--operation-id", "synthetic-exact-clear", "--reason", "synthetic-reviewed").exit)
        assertSameFiles(before, storage)
        val invalid = listOf(
            replaceOption(arguments, "--proof", ""),
            replaceOption(arguments, "--proof", "proof with spaces"),
            replaceOption(arguments, "--proof", "x".repeat(129)),
            replaceOption(arguments, "--disable-operation-id", "../synthetic"),
            replaceOption(arguments, "--expected-state-sha256", "A".repeat(64)),
            arguments + arrayOf("--actor", "SYNTHETIC-NO-ECHO"),
            arguments + arrayOf("--ttl", "1"),
            arguments + arrayOf("--enable", "true"),
        )
        for (request in invalid) {
            val rejected = cli(storage, "clear-for-baseline", *request)
            assertEquals(64, rejected.exit, rejected.raw)
            assertFalse(rejected.raw.contains("SYNTHETIC-NO-ECHO"))
            assertFalse(rejected.raw.contains(storage.state.toString()))
            assertSameFiles(before, storage)
        }
        val validArtifact = Files.readAllBytes(baseline.file)
        Files.writeString(baseline.file, "synthetic unreadable artifact")
        assertEquals(4, cli(storage, "clear-for-baseline", *arguments).exit)
        assertSameFiles(before, storage)
        Files.write(baseline.file, validArtifact)
        assertEquals(cleared.body, cli(storage, "clear-for-baseline", *arguments).body)
        assertSameFiles(before, storage)
    }

    @Test
    fun `malformed clear references versions and stale state fail closed without repair`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-reference-model")).exit)
        val beforeClear = Files.readAllBytes(storage.state.resolve("restriction-state.json"))
        val baseline = baseline(storage.root)
        assertEquals(0, cli(storage, "clear-for-baseline", *clearArguments(storage, baseline,
            "synthetic-reference-clear-one", "synthetic-reference-model")).exit)
        val second = cli(storage, "clear-for-baseline", *clearArguments(storage, baseline,
            "synthetic-reference-clear-two", "synthetic-reference-model"))
        assertEquals(0, second.exit, second.raw)
        val stateFile = storage.state.resolve("restriction-state.json")
        val validState = Files.readAllBytes(stateFile)
        val clearJournal = journalForReceipt(storage, second.body.get("journalReceipt").get("sha256").stringValue())
        val validJournal = Files.readAllBytes(clearJournal)
        val mutations: List<(ObjectNode) -> Unit> = listOf(
            { state -> state.put("formatVersion", 2) },
            { state -> lastEvent(state).put("disableOperationId", "synthetic-reference-clear-two") },
            { state -> lastEvent(state).put("disableOperationId", "synthetic-missing") },
            { state -> lastEvent(state).put("disableOperationId", "synthetic-reference-clear-one") },
            { state -> lastEvent(state).put("proofCode", "x".repeat(129)) },
            { state -> lastEvent(state).put("expectedStateSha256", "bad") },
            { state -> (lastEvent(state).get("baseline") as ObjectNode).put("artifactSha256", "A".repeat(64)) },
            { state -> lastEvent(state).put("unexpected", true) },
            { state ->
                val events = state.get("events") as ArrayNode
                lastEvent(state).put("disableOperationId", "synthetic-future-disable")
                events.add((events.get(0) as ObjectNode).deepCopy().put("operationId", "synthetic-future-disable"))
            },
        )
        for ((index, mutate) in mutations.withIndex()) {
            val node = JsonMapper.builder().build().readTree(validState) as ObjectNode
            mutate(node)
            Files.writeString(stateFile, node.toString() + "\n")
            val changedClear = (node.get("events") as ArrayNode).get(2)
            val envelope = JsonMapper.builder().build().createObjectNode().put("formatVersion", 3).put("synthetic", true)
                .put("storeId", node.get("storeId").stringValue())
            envelope.set("event", changedClear)
            // Matching tampered journal isolates structural validation from a
            // mere byte mismatch against an otherwise valid journal entry.
            Files.writeString(clearJournal, envelope.toString() + "\n")
            val malformed = storedBytes(storage)
            assertEquals(4, cli(storage, "status").exit, "malformed clear case $index")
            assertSameFiles(malformed, storage)
            Files.write(stateFile, validState)
            Files.write(clearJournal, validJournal)
            assertEquals(0, cli(storage, "status").exit)
        }
        Files.write(stateFile, beforeClear)
        val rolledBack = storedBytes(storage)
        assertEquals(4, cli(storage, "reconcile", *baseline.arguments()).exit)
        assertSameFiles(rolledBack, storage)
        Files.write(stateFile, validState)
        assertFalse(cli(storage, "reconcile", *baseline.arguments()).body.get("restricted").booleanValue())
    }

    @Test
    fun `genuine format one receipts and mixed model receipts remain immutable after a format three clear`() {
        val storage = freshStorage()
        val source = Path.of(checkNotNull(javaClass.getResource("/restriction/v1/global")).toURI())
        Files.walk(source).use { files -> files.forEach { path ->
            val target = storage.root.resolve(source.relativize(path).toString())
            if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
        } }
        val baseline = baseline(storage.root)
        val original = storedBytes(storage)
        val globalArguments = arrayOf("--operation-id", "synthetic-legacy-global-001", "--reason", "synthetic-upgrade-fixture")
        val global = cli(storage, "disable-ai", *globalArguments)
        assertEquals(0, global.exit, global.raw)
        assertSameFiles(original, storage)
        val model = cli(storage, "disable-model", *modelArguments("synthetic-legacy-model"))
        assertEquals(0, model.exit, model.raw)
        val mixedJournal = storedBytes(storage).filterKeys { it.startsWith("journal/") }
        assertEquals(2, JsonMapper.builder().build().readTree(Files.readAllBytes(storage.state.resolve("restriction-state.json")))
            .get("formatVersion").intValue())
        assertEquals(0, cli(storage, "clear-for-baseline", *clearArguments(storage, baseline,
            "synthetic-legacy-global-clear", "synthetic-legacy-global-001")).exit)
        val clearModel = cli(storage, "clear-for-baseline", *clearArguments(storage, baseline,
            "synthetic-legacy-model-clear", "synthetic-legacy-model"))
        assertEquals(0, clearModel.exit, clearModel.raw)
        val current = storedBytes(storage)
        mixedJournal.forEach { (path, bytes) -> assertArrayEquals(bytes, current.getValue(path), path) }
        assertEquals(3, JsonMapper.builder().build().readTree(Files.readAllBytes(storage.state.resolve("restriction-state.json")))
            .get("formatVersion").intValue())
        assertEquals(1, JsonMapper.builder().build().readTree(Files.readAllBytes(storage.journal.resolve("journal-store.json")))
            .get("formatVersion").intValue())
        assertEquals(global.body, cli(storage, "disable-ai", *globalArguments).body)
        assertEquals(model.body, cli(storage, "disable-model", *modelArguments("synthetic-legacy-model")).body)
        assertSameFiles(current, storage)
        assertFalse(cli(storage, "reconcile", *baseline.arguments()).body.get("restricted").booleanValue())
    }

    private data class Storage(val root: Path, val state: Path, val journal: Path)
    private data class Baseline(val file: Path, val artifactSha256: String, val schemaSha256: String, val commit: String) {
        fun arguments(): Array<String> = arrayOf("--baseline-artifact", file.toString(),
            "--baseline-artifact-sha256", artifactSha256, "--baseline-schema-sha256", schemaSha256,
            "--baseline-source-commit", commit)
        fun identity(): LocalBaselineIdentity = LocalBaselineIdentity(artifactSha256, schemaSha256, commit)
    }

    private fun freshStorage(): Storage {
        val root = Files.createTempDirectory(Files.createDirectories(Path.of("build", "local-baseline-clear-tests")), "cohort-")
            .toAbsolutePath()
        return Storage(root, root.resolve("state"), root.resolve("journal"))
    }

    private fun baseline(root: Path, name: String = "baseline", commit: String = "a".repeat(40)): Baseline {
        val configuration = """{"schemaVersion":1,"revision":"synthetic-clear-$name","featureFlag":{"isAiTranslatorEnabled":true,"aiTranslatorProviders":[]},"pollAfterSeconds":60}"""
            .toByteArray(Charsets.UTF_8)
        val schemaDigest = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        val envelope = """{"formatVersion":1,"source":{"commit":"$commit","path":"config/synthetic.json","sha256":"${sha256(configuration)}"},"schema":{"commit":"${"b".repeat(40)}","path":"dtos/runtime_config.yaml","definition":"RuntimeConfigResponseDTO","sha256":"$schemaDigest"},"configurationBase64":"${Base64.getEncoder().encodeToString(configuration)}"}"""
            .toByteArray(Charsets.UTF_8)
        val file = root.resolve("$name.json")
        Files.write(file, envelope)
        return Baseline(file, sha256(envelope), schemaDigest, commit)
    }

    private fun modelArguments(operationId: String, id: String = "synthetic-model"): Array<String> =
        arrayOf("--operation-id", operationId, "--reason", "synthetic-review", "--provider", "cloud_function",
            "--family", "gemini", "--model-id", id)

    private fun clearOptions(operationId: String, disabledId: String, stateSha256: String): Array<String> =
        arrayOf("--operation-id", operationId, "--reason", "synthetic-reviewed", "--proof", "synthetic-proof",
            "--disable-operation-id", disabledId, "--expected-state-sha256", stateSha256)

    private fun clearArguments(storage: Storage, baseline: Baseline, operationId: String, disabledId: String): Array<String> {
        val reconciled = cli(storage, "reconcile", *baseline.arguments())
        assertEquals(0, reconciled.exit, reconciled.raw)
        return baseline.arguments() + clearOptions(operationId, disabledId, reconciled.body.get("stateSha256").stringValue())
    }

    private fun replaceOption(arguments: Array<String>, option: String, value: String): Array<String> =
        arguments.copyOf().also { it[it.indexOf(option) + 1] = value }

    private fun lastEvent(state: ObjectNode): ObjectNode {
        val events = state.get("events")
        return events.get(events.size() - 1) as ObjectNode
    }

    private fun journalForReceipt(storage: Storage, receipt: String): Path = Files.list(storage.journal).use { files ->
        files.filter { Files.isRegularFile(it) && sha256(Files.readAllBytes(it)) == receipt }.findFirst().orElseThrow()
    }

    private fun storedBytes(storage: Storage): Map<String, ByteArray> = listOf(storage.state, storage.journal).flatMap { directory ->
        Files.walk(directory).use { files -> files.filter { Files.isRegularFile(it) }.toList() }
    }.associate { storage.root.relativize(it).toString().replace('\\', '/') to Files.readAllBytes(it) }

    private fun assertSameFiles(expected: Map<String, ByteArray>, storage: Storage) {
        val actual = storedBytes(storage)
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (name, raw) -> assertArrayEquals(raw, actual.getValue(name), name) }
    }

    private fun cli(storage: Storage, command: String, vararg arguments: String): LocalOperatorResult {
        val result = LocalRestrictionOperatorProcess.await(
            LocalRestrictionOperatorProcess.start(storage.state, storage.journal, command, *arguments))
        println("operator command=$command arguments=${arguments.toList()} exit=${result.exit} output=${result.raw}")
        assertTrue(result.body.get("synthetic").booleanValue())
        assertFalse(result.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(result.body.get("paidWorkAuthorized").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        return result
    }

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
