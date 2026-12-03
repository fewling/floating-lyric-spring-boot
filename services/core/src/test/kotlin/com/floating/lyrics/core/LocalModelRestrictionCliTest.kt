package com.floating.lyrics.core

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.restriction.LocalModelTarget
import com.floating.lyrics.core.restriction.LocalRestrictionCommandException
import com.floating.lyrics.core.restriction.LocalJournalWriter
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

class LocalModelRestrictionCliTest {
    @Test
    fun `concurrent global and model writers retain every audit event across the format upgrade`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val requests = listOf(
            "disable-ai" to arrayOf("--operation-id", "synthetic-mixed-global-1", "--reason", "synthetic-rehearsal"),
            "disable-model" to modelArguments("synthetic-mixed-model-1", provider = "cloud_function", id = "synthetic-same-id"),
            "disable-ai" to arrayOf("--operation-id", "synthetic-mixed-global-2", "--reason", "synthetic-rehearsal"),
            "disable-model" to modelArguments("synthetic-mixed-model-2", provider = "ai_logic", id = "synthetic-same-id"),
        )
        val processes = requests.map { (command, arguments) ->
            LocalRestrictionOperatorProcess.start(storage.state, storage.journal, command, *arguments)
        }
        val results = try {
            processes.map(LocalRestrictionOperatorProcess::await)
        } finally {
            processes.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
        }
        assertTrue(results.any { it.exit == 0 }, "one mixed writer must obtain the store lock")
        results.forEach { assertTrue(it.exit == 0 || it.exit == 4, it.raw) }
        for ((command, arguments) in requests) {
            val retried = cli(storage, command, *arguments)
            assertEquals(0, retried.exit, retried.raw)
            assertEquals(retried.body, cli(storage, command, *arguments).body)
        }
        val status = cli(storage, "status")
        assertEquals(4, status.body.get("confirmedOperationCount").intValue())
        assertEquals(0, status.body.get("unconfirmedOperationCount").intValue())
        assertTrue(status.body.get("globalAiRestricted").booleanValue())
        assertEquals(2, status.body.get("modelRestrictionCount").intValue())
        assertEquals(setOf(LocalModelTarget("cloud_function", "gemini", "synthetic-same-id"),
            LocalModelTarget("ai_logic", "gemini", "synthetic-same-id")),
            LocalAiRestrictionStore(storage.state, storage.journal).status().modelTargets)
    }

    @Test
    fun `a model journal write interruption remains restricted and confirms the original event on retry`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val target = LocalModelTarget("ai_logic", "gemini", "synthetic/模型")
        var staging: Path? = null
        val store = LocalAiRestrictionStore(storage.state, storage.journal, LocalJournalWriter { temporary, bytes ->
            staging = temporary
            FileChannel.open(temporary, CREATE_NEW, WRITE).use { file ->
                file.write(ByteBuffer.wrap(bytes.copyOfRange(0, 24)))
                file.force(true)
            }
            throw IOException("Synthetic model journal interruption")
        })
        val unconfirmed = store.disableModel("synthetic-model-interruption", "synthetic-rehearsal", target)
        assertFalse(unconfirmed.confirmed)
        assertEquals(null, unconfirmed.receiptSha256)
        assertFalse(Files.exists(checkNotNull(staging)))
        val pending = LocalAiRestrictionStore(storage.state, storage.journal).status()
        assertTrue(pending.restricted)
        assertFalse(pending.globalAiRestricted)
        assertEquals(setOf(target), pending.modelTargets)
        assertEquals(1, pending.unconfirmedOperationCount)
        val observed = cli(storage, "status")
        assertEquals(0, observed.exit, observed.raw)
        assertEquals(1, observed.body.get("unconfirmedOperationCount").intValue())
        val retry = cli(storage, "disable-model", *modelArguments("synthetic-model-interruption", target.provider, target.family, target.id))
        assertEquals(0, retry.exit, retry.raw)
        assertEquals(unconfirmed.recordedAt, retry.body.get("recordedAt").stringValue())
        assertEquals("CONFIRMED_LOCAL", retry.body.get("outcome").stringValue())
        assertEquals(retry.body, cli(storage, "disable-model", *modelArguments("synthetic-model-interruption", target.provider, target.family, target.id)).body)
        assertEquals(0, cli(storage, "status").body.get("unconfirmedOperationCount").intValue())
    }

    @Test
    fun `malformed mixed state versions or targets fail closed without repair until original bytes return`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val request = modelArguments("synthetic-state-model", id = "synthetic-state-target")
        val original = cli(storage, "disable-model", *request)
        assertEquals(0, original.exit, original.raw)
        val stateFile = storage.state.resolve("restriction-state.json")
        val valid = Files.readAllBytes(stateFile)
        fun altered(change: (ObjectNode) -> Unit): ByteArray {
            val node = JsonMapper.builder().build().readTree(valid) as ObjectNode
            change(node)
            return (node.toString() + "\n").toByteArray(Charsets.UTF_8)
        }
        fun target(node: ObjectNode): ObjectNode = node.get("events").get(0).get("target") as ObjectNode
        val malformed = listOf(
            altered { it.put("formatVersion", 1) },
            altered { it.put("formatVersion", 3) },
            altered { target(it).put("provider", "unknown") },
            altered { target(it).put("family", "GEMINI") },
            altered { target(it).put("id", "") },
            altered { target(it).put("unknown", true) },
            altered { (it.get("events").get(0) as ObjectNode).put("action", "DISABLE_AI") },
            valid.toString(Charsets.UTF_8).replace("\"id\":\"synthetic-state-target\"", "\"id\":\"\\ud800\"").toByteArray(Charsets.UTF_8),
        )
        for (bad in malformed) {
            Files.write(stateFile, bad)
            val unavailable = cli(storage, "status")
            assertEquals(4, unavailable.exit, unavailable.raw)
            assertFalse(unavailable.body.has("restricted"))
            assertArrayEquals(bad, Files.readAllBytes(stateFile))
            Files.write(stateFile, valid)
            assertEquals(original.body, cli(storage, "disable-model", *request).body)
        }
        val markerFile = storage.journal.resolve("journal-store.json")
        val marker = Files.readAllBytes(markerFile)
        Files.writeString(markerFile, marker.toString(Charsets.UTF_8).replace("\"formatVersion\":1", "\"formatVersion\":2"))
        assertEquals(4, cli(storage, "status").exit)
        Files.write(markerFile, marker)
        assertEquals(original.body, cli(storage, "disable-model", *request).body)

        val globalOnly = legacyStorage("global")
        val oldFile = globalOnly.state.resolve("restriction-state.json")
        val oldBytes = Files.readAllBytes(oldFile)
        Files.writeString(oldFile, oldBytes.toString(Charsets.UTF_8).replace("\"formatVersion\":1", "\"formatVersion\":2"))
        assertEquals(4, cli(globalOnly, "status").exit)
        Files.write(oldFile, oldBytes)
        assertTrue(cli(globalOnly, "status").body.get("globalAiRestricted").booleanValue())
        println("Malformed mixed-state candidates checked=${malformed.size}; immutable marker/global-only version cases checked=2")
    }

    @Test
    fun `malformed encoded identities and unsupported model controls reject before mutation while valid Unicode remains exact`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val before = storedBytes(storage)
        fun encodedRequest(encoded: String): Array<String> = arrayOf("--operation-id", "synthetic-rejected-model",
            "--reason", "synthetic-rehearsal", "--provider", "cloud_function", "--family", "gemini", "--model-id-base64", encoded)
        fun utf8(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        val invalid = listOf(
            modelArguments("synthetic-rejected-model", provider = "CLOUD_FUNCTION"),
            modelArguments("synthetic-rejected-model", family = "unknown"),
            modelArguments("synthetic-rejected-model", id = ""),
            modelArguments("synthetic-rejected-model", id = "a".repeat(513)),
            modelArguments("synthetic-rejected-model", id = "漢".repeat(342)),
            modelArguments("synthetic-rejected-model") + arrayOf("--model-id-base64", "YQ=="),
            modelArguments("synthetic-rejected-model") + arrayOf("--provider", "ai_logic"),
            modelArguments("synthetic-rejected-model") + arrayOf("--quota", "999"),
            encodedRequest("%"), encodedRequest("YQ"), encodedRequest("YR=="),
            encodedRequest("/w=="), encodedRequest("7aCA"), encodedRequest(""),
            encodedRequest(utf8("\u0000")), encodedRequest(utf8("\n")), encodedRequest(utf8("\u0085")),
            encodedRequest("YQ==".repeat(400)), encodedRequest(utf8("a".repeat(1_025))),
        )
        for (request in invalid) {
            val rejected = cli(storage, "disable-model", *request)
            assertEquals(64, rejected.exit, rejected.raw)
            assertEquals("INVALID_COMMAND", rejected.body.get("outcome").stringValue())
            assertFalse(rejected.body.has("restricted"))
            assertSameFiles(before, storage)
        }
        println("Model request denials checked=${invalid.size}")
        for (id in listOf("\uD800", "\uDC00")) {
            assertThrows(LocalRestrictionCommandException::class.java) { LocalModelTarget("cloud_function", "gemini", id) }
            assertSameFiles(before, storage)
        }
        val accepted = listOf(" ", "é", "e\u0301", "模型/🚀")
        for ((index, id) in accepted.withIndex()) {
            val result = cli(storage, "disable-model", *modelArguments("synthetic-unicode-$index", id = id))
            assertEquals(0, result.exit, result.raw)
        }
        assertEquals(accepted.map { LocalModelTarget("cloud_function", "gemini", it) }.toSet(),
            LocalAiRestrictionStore(storage.state, storage.journal).status().modelTargets)
        val retryAsEncoded = cli(storage, "disable-model", *encodedRequest(utf8(" ")).also { it[1] = "synthetic-unicode-0" })
        assertEquals(0, retryAsEncoded.exit, retryAsEncoded.raw)
        assertEquals(4, cli(storage, "status").body.get("modelRestrictionCount").intValue())
    }

    @Test
    fun `an encoded UTF8 model identity arrives without launcher substitution`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val id = " 模型/🚀 "
        val encoded = Base64.getEncoder().encodeToString(id.toByteArray(Charsets.UTF_8))
        val disabled = cli(storage, "disable-model", "--operation-id", "synthetic-encoded-model", "--reason", "synthetic-rehearsal",
            "--provider", "cloud_function", "--family", "gemini", "--model-id-base64", encoded)
        assertEquals(0, disabled.exit, disabled.raw)
        assertEquals(setOf(LocalModelTarget("cloud_function", "gemini", id)),
            LocalAiRestrictionStore(storage.state, storage.journal).status().modelTargets)
        assertFalse(disabled.raw.contains(encoded))
        assertFalse(disabled.raw.contains(id))
    }

    @Test
    fun `exact targets share operation identity rules without collapsing colliding IDs or global actions`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val id = " literal:模型/a "
        val firstArgs = modelArguments("synthetic-identity-1", id = id)
        val first = cli(storage, "disable-model", *firstArgs)
        assertEquals(0, first.exit, first.raw)
        assertFalse(first.raw.contains(id))
        val before = storedBytes(storage)
        assertEquals(first.body, cli(storage, "disable-model", *firstArgs).body)
        val conflicts = listOf(
            modelArguments("synthetic-identity-1", id = id, provider = "ai_logic"),
            modelArguments("synthetic-identity-1", id = id, family = "gpt"),
            modelArguments("synthetic-identity-1", id = "literal:模型/a"),
            firstArgs.dropLast(1).toTypedArray() + "different-synthetic-reason",
        )
        for (request in conflicts) {
            val conflict = cli(storage, "disable-model", *request)
            assertEquals(3, conflict.exit, conflict.raw)
            assertEquals("OPERATION_CONFLICT", conflict.body.get("outcome").stringValue())
            assertSameFiles(before, storage)
        }
        assertEquals(3, cli(storage, "disable-ai", "--operation-id", "synthetic-identity-1", "--reason", "synthetic-rehearsal").exit)
        assertSameFiles(before, storage)

        val distinct = listOf(
            LocalModelTarget("cloud_function", "gemini", id),
            LocalModelTarget("ai_logic", "gemini", id),
            LocalModelTarget("cloud_function", "gpt", id),
            LocalModelTarget("cloud_function", "gemini", "literal:模型/a"),
        )
        for ((index, target) in distinct.drop(1).withIndex()) {
            assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-distinct-$index", target.provider, target.family, target.id)).exit)
        }
        assertEquals(0, cli(storage, "disable-model", *modelArguments("synthetic-same-target-new-operation", id = id)).exit)
        val typed = LocalAiRestrictionStore(storage.state, storage.journal).status()
        assertEquals(distinct.toSet(), typed.modelTargets)
        assertFalse(typed.globalAiRestricted)
        val status = cli(storage, "status")
        assertEquals(4, status.body.get("modelRestrictionCount").intValue())
        assertEquals(5, status.body.get("confirmedOperationCount").intValue())
        val global = cli(storage, "disable-ai", "--operation-id", "synthetic-global-identity", "--reason", "synthetic-rehearsal")
        assertEquals(0, global.exit, global.raw)
        val mixedBefore = storedBytes(storage)
        assertEquals(3, cli(storage, "disable-model", *modelArguments("synthetic-global-identity", id = id)).exit)
        assertSameFiles(mixedBefore, storage)
        assertTrue(LocalAiRestrictionStore(storage.state, storage.journal).status().globalAiRestricted)
        assertEquals(distinct.toSet(), LocalAiRestrictionStore(storage.state, storage.journal).status().modelTargets)
    }

    @Test
    fun `capacity rejection keeps the previous readable audit snapshot and permits an existing receipt retry`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val largeId = "é".repeat(512) // 512 UTF-16 units, 1,024 UTF-8 bytes
        val original = cli(storage, "disable-model", "--operation-id", "synthetic-capacity-original", "--reason", "synthetic-rehearsal",
            "--provider", "cloud_function", "--family", "gemini", "--model-id", largeId)
        assertEquals(0, original.exit, original.raw)
        val stateFile = storage.state.resolve("restriction-state.json")
        val expanded = JsonMapper.builder().build().readTree(Files.readAllBytes(stateFile))
        val events = expanded.get("events") as ArrayNode
        val firstEvent = events.get(0) as ObjectNode
        var lastReadable = (expanded.toString() + "\n").toByteArray(Charsets.UTF_8)
        var overflowSize = 0
        while (events.size() < 1_024) {
            val next = firstEvent.deepCopy().put("operationId", "synthetic-capacity-${events.size()}")
            events.add(next)
            val candidate = (expanded.toString() + "\n").toByteArray(Charsets.UTF_8)
            if (candidate.size > 1_048_576) {
                overflowSize = candidate.size
                break
            }
            lastReadable = candidate
        }
        assertTrue(overflowSize > 1_048_576, "the fixture must reach bytes before the event-count bound")
        // A documented-format pending-state fixture avoids thousands of
        // fsync/CLI calls merely to construct the byte-limit boundary.
        Files.write(stateFile, lastReadable)
        val before = storedBytes(storage)
        val status = cli(storage, "status")
        assertEquals(0, status.exit, status.raw)
        assertTrue(status.body.get("restricted").booleanValue())
        val appended = cli(storage, "disable-model", "--operation-id", "x".repeat(64), "--reason", "synthetic-rehearsal",
            "--provider", "cloud_function", "--family", "gemini", "--model-id", largeId)
        println("Synthetic capacity fixture bytes=${lastReadable.size}; overflow candidate=$overflowSize; after append=${Files.size(stateFile)}")
        assertEquals(4, appended.exit, appended.raw)
        assertSameFiles(before, storage)
        val retry = cli(storage, "disable-model", "--operation-id", "synthetic-capacity-original", "--reason", "synthetic-rehearsal",
            "--provider", "cloud_function", "--family", "gemini", "--model-id", largeId)
        assertEquals(original.body, retry.body)
        assertEquals(0, cli(storage, "status").exit)
        assertSameFiles(before, storage)
    }

    @Test
    fun `actual format one fixtures stay unchanged on read and keep old journal receipts after a mixed append`() {
        for (fixture in listOf("empty", "global")) {
            val storage = legacyStorage(fixture)
            val beforeRead = storedBytes(storage)
            val status = cli(storage, "status")
            assertEquals(0, status.exit, status.raw)
            assertEquals(fixture == "global", status.body.get("globalAiRestricted").booleanValue())
            assertEquals(0, status.body.get("modelRestrictionCount").intValue())
            assertSameFiles(beforeRead, storage)
            val oldJournal = beforeRead.filterKeys { it.startsWith("journal/") }
            val oldReceipt = if (fixture == "global")
                cli(storage, "disable-ai", "--operation-id", "synthetic-legacy-global-001", "--reason", "synthetic-upgrade-fixture") else null
            assertSameFiles(beforeRead, storage)

            val model = cli(storage, "disable-model", "--operation-id", "synthetic-upgrade-model-1", "--reason", "synthetic-rehearsal",
                "--provider", "cloud_function", "--family", "gemini", "--model-id", "synthetic-upgrade-model")
            assertEquals(0, model.exit, model.raw)
            val state = JsonMapper.builder().build().readTree(Files.readAllBytes(storage.state.resolve("restriction-state.json")))
            assertEquals(2, state.get("formatVersion").intValue())
            oldJournal.forEach { (name, raw) -> assertArrayEquals(raw, Files.readAllBytes(storage.state.parent.resolve(name))) }
            if (oldReceipt != null) {
                val retry = cli(storage, "disable-ai", "--operation-id", "synthetic-legacy-global-001", "--reason", "synthetic-upgrade-fixture")
                assertEquals(oldReceipt.body, retry.body)
            }
            val global = cli(storage, "disable-ai", "--operation-id", "synthetic-after-model-global", "--reason", "synthetic-rehearsal")
            assertEquals(0, global.exit, global.raw)
            val matchingGlobal = Files.list(storage.journal).use { files ->
                files.filter { Files.isRegularFile(it) && sha256(Files.readAllBytes(it)) == global.body.get("journalReceipt").get("sha256").stringValue() }
                    .findFirst().orElseThrow()
            }
            assertEquals(1, JsonMapper.builder().build().readTree(Files.readAllBytes(matchingGlobal)).get("formatVersion").intValue())
            oldJournal.forEach { (name, raw) -> assertArrayEquals(raw, Files.readAllBytes(storage.state.parent.resolve(name))) }
            val mixed = cli(storage, "status")
            assertTrue(mixed.body.get("globalAiRestricted").booleanValue())
            assertEquals(1, mixed.body.get("modelRestrictionCount").intValue())
        }
    }

    @Test
    fun `a separate operator can disable one exact model without making it a global restriction`() {
        val storage = freshStorage()
        assertEquals(0, cli(storage, "initialize-synthetic").exit)
        val disabled = cli(storage, "disable-model", "--operation-id", "synthetic-model-1", "--reason", "synthetic-rehearsal",
            "--provider", "cloud_function", "--family", "gemini", "--model-id", "synthetic-model")
        assertEquals(0, disabled.exit, disabled.raw)
        assertEquals("CONFIRMED_LOCAL", disabled.body.get("outcome").stringValue())
        assertEquals("synthetic-model-1", disabled.body.get("operationId").stringValue())
        assertFalse(disabled.raw.contains("synthetic-rehearsal"))
        assertFalse(disabled.body.has("target"))
        val status = cli(storage, "status")
        assertEquals(0, status.exit, status.raw)
        assertTrue(status.body.get("restricted").booleanValue())
        assertFalse(status.body.get("globalAiRestricted").booleanValue())
        assertEquals(1, status.body.get("modelRestrictionCount").intValue())
        assertEquals(1, status.body.get("confirmedOperationCount").intValue())
    }

    private data class Storage(val state: Path, val journal: Path)

    private fun freshStorage(): Storage {
        val root = Files.createDirectories(Path.of("build", "local-model-restriction-tests"))
        val cohort = Files.createTempDirectory(root, "model-cli-").toAbsolutePath()
        return Storage(cohort.resolve("state"), cohort.resolve("journal"))
    }

    private fun legacyStorage(name: String): Storage {
        val storage = freshStorage()
        val resource = checkNotNull(javaClass.getResource("/restriction/v1/$name"))
        val source = Path.of(resource.toURI())
        Files.walk(source).use { files ->
            files.forEach { path ->
                val target = storage.state.parent.resolve(source.relativize(path).toString())
                if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
            }
        }
        return storage
    }

    private fun storedBytes(storage: Storage): Map<String, ByteArray> = Files.walk(storage.state.parent).use { files ->
        files.filter { Files.isRegularFile(it) }.toList()
            .associate { storage.state.parent.relativize(it).toString().replace('\\', '/') to Files.readAllBytes(it) }
    }

    private fun assertSameFiles(expected: Map<String, ByteArray>, storage: Storage) {
        val actual = storedBytes(storage)
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (name, raw) -> assertArrayEquals(raw, actual.getValue(name), name) }
    }

    private fun sha256(raw: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))

    private fun cli(storage: Storage, command: String, vararg extra: String): LocalOperatorResult =
        LocalRestrictionOperatorProcess.await(
            LocalRestrictionOperatorProcess.start(storage.state, storage.journal, command, *extra),
        )

    private fun modelArguments(operation: String, provider: String = "cloud_function", family: String = "gemini", id: String = "synthetic-target"): Array<String> {
        val encoded = id.any { it.code > 127 }
        return arrayOf("--operation-id", operation, "--provider", provider, "--family", family,
            if (encoded) "--model-id-base64" else "--model-id",
            if (encoded) Base64.getEncoder().encodeToString(id.toByteArray(Charsets.UTF_8)) else id,
            "--reason", "synthetic-rehearsal")
    }
}
