package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Actual bounded CLI traversal; reported counters are not physical SDK instrumentation or receipt validation. */
@Tag("local-dynamodb")
class SupporterPendingDiscoveryCliHttpTest {
    @Test
    fun `an empty evaluated first page resumes to the untouched received event without publishing or creating recovery metadata`() {
        val keyA = SupporterEventKey(SupporterPlatform.AFDIAN, eventIdA)
        val keyB = SupporterEventKey(SupporterPlatform.AFDIAN, eventIdB)
        val eventA = SyntheticMappedSupporterEvent(keyA, rawA.toByteArray(UTF_8), recognitionA, expectedRecognitionVersion = 0)
        val eventB = SyntheticMappedSupporterEvent(keyB, rawB.toByteArray(UTF_8), recognitionB, expectedRecognitionVersion = 0)
        // Query ordering is the existing serialized ASCII sort key, not provider
        // chronology or the spelling/arrival order of the Unicode event IDs.
        assertEquals(encodedA, encodedKey(eventIdA))
        assertEquals(encodedB, encodedKey(eventIdB))
        assertTrue(encodedA < encodedB, "The APPLIED row must consume the first limit1 evaluation.")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("pending-discovery-operators"))
            startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val receivedA = events.receive(eventA)
                        val receivedB = events.receive(eventB)
                        assertEquals(digestA, receivedA.rawPayloadSha256)
                        assertEquals(digestB, receivedB.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receivedA.state)
                        assertEquals(SupporterReceiptState.RECEIVED, receivedB.state)
                        assertEquals(receivedA, events.receipt(keyA))
                        assertEquals(receivedB, events.receipt(keyB))
                        assertEquals(0, json.readTree(publicPage(context).body()).get("items").size())
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        assertNull(journal.read(receivedA))
                        assertNull(journal.read(receivedB), "B is untouched raw RECEIVED, not a retry-head fixture.")

                        // Existing explicit manual publication, not recovery,
                        // establishes the APPLIED row that the first page filters.
                        val appliedA = events.publish(keyA, expectedWriterEpoch = 1)
                        assertEquals(SupporterReceiptState.APPLIED, appliedA.state)
                        assertEquals(1L, appliedA.recognitionVersion)
                        assertEquals(1L, appliedA.catalogVersion)
                        assertEquals(receivedB, events.receipt(keyB))
                        assertNull(journal.read(receivedB))
                        val publicBefore = publicPage(context)
                        val beforeItems = json.readTree(publicBefore.body()).get("items")
                        assertEquals(1, beforeItems.size())
                        assertEquals(json.readTree(recognitionA), beforeItems.get(0))
                        assertPublicPrivacy(publicBefore.body())

                        // No future domain/adapter type is referenced. Baseline
                        // CLI INVALID_COMMAND/64 should make assertPage fail here
                        // only after real tables/receipts/manual publish/HTTP work.
                        var page = assertPage(operator(directory, database.endpoint, "discover-pending",
                            "--platform", "afdian", "--max-evaluated-items", "1"))
                        assertEquals(1L, page.get("evaluatedCount").longValue())
                        assertEquals(0, page.get("candidates").size())
                        assertFalse(page.get("endOfPass").booleanValue())
                        assertTrue(page.get("continuation").isString)
                        val found = mutableListOf<JsonNode>()
                        val seenCursors = mutableSetOf<String>()
                        var calls = 1
                        // At most four discovery invocations, including a possible
                        // empty final page after the last actual candidate.
                        for (nextCall in 2..4) {
                            if (page.get("endOfPass").booleanValue()) break
                            val cursor = page.get("continuation").stringValue()
                            assertTrue(seenCursors.add(cursor), "An unchanged stable fixture must make cursor progress.")
                            page = assertPage(operator(directory, database.endpoint, "discover-pending",
                                "--platform", "afdian", "--max-evaluated-items", "1", "--cursor", cursor))
                            calls = nextCall
                            for (candidate in page.get("candidates")) found.add(candidate)
                        }
                        assertTrue(calls in 2..4)
                        assertTrue(page.get("endOfPass").booleanValue(), "The finite two-row fixture must end within four explicit calls.")
                        assertTrue(page.get("continuation").isNull)
                        assertEquals(1, found.size, "Exactly B must be returned once, with no APPLIED A or retry-head dependency.")
                        assertEquals("afdian", found.single().get("platform").stringValue())
                        assertEquals(eventIdB, found.single().get("eventId").stringValue())
                        assertEquals(digestB, found.single().get("rawPayloadSha256").stringValue())

                        assertEquals(appliedA, events.receipt(keyA))
                        assertEquals(receivedB, events.receipt(keyB))
                        assertEquals(receivedA, events.receive(eventA), "Discovery cannot change the original receive acknowledgement.")
                        assertEquals(receivedB, events.receive(eventB))
                        assertNull(journal.read(appliedA), "Manual A still has no recovery metadata.")
                        assertNull(journal.read(receivedB), "Discovery cannot admit or repair B recovery metadata.")
                        val publicAfter = publicPage(context)
                        assertArrayEquals(publicBefore.body().toByteArray(UTF_8), publicAfter.body().toByteArray(UTF_8))
                        assertEquals(publicBefore.headers().firstValue("ETag"), publicAfter.headers().firstValue("ETag"))
                        assertPublicPrivacy(publicAfter.body())

                        // Separate, already-existing R1 command: only this explicit
                        // effect after all read-only checks may publish the found key.
                        val recovered = operator(directory, database.endpoint, "recover-synthetic",
                            "--platform", "afdian", "--event-id-base64",
                            Base64.getEncoder().encodeToString(eventIdB.toByteArray(UTF_8)), "--writer-epoch", "1")
                        assertSuccess(recovered, "RECOVERY_LOCAL")
                        assertEquals("APPLIED", recovered.body.get("recovery").get("state").stringValue())
                        assertEquals(1L, recovered.body.get("recovery").get("attemptCount").longValue())
                        assertEquals("afdian", recovered.body.get("receipt").get("platform").stringValue())
                        assertEquals(eventIdB, recovered.body.get("receipt").get("eventId").stringValue())
                        assertEquals(digestB, recovered.body.get("receipt").get("rawPayloadSha256").stringValue())
                        assertEquals("APPLIED", recovered.body.get("receipt").get("state").stringValue())
                        assertEquals(1L, recovered.body.get("receipt").get("recognitionVersion").longValue())
                        assertEquals(2L, recovered.body.get("receipt").get("catalogVersion").longValue())
                        val confirmedB = checkNotNull(events.receipt(keyB))
                        assertEquals(SupporterReceiptState.APPLIED, confirmedB.state)
                        assertEquals(keyB, confirmedB.key)
                        assertEquals(digestB, confirmedB.rawPayloadSha256)
                        assertEquals(1L, confirmedB.recognitionVersion)
                        assertEquals(2L, confirmedB.catalogVersion)
                        assertEquals(receivedB, events.receive(eventB))
                        val explicitlyPublished = publicPage(context)
                        val items = json.readTree(explicitlyPublished.body()).get("items")
                        assertEquals(2, items.size())
                        assertEquals(setOf(json.readTree(recognitionA), json.readTree(recognitionB)), items.toList().toSet())
                        assertNotEquals(publicAfter.headers().firstValue("ETag"), explicitlyPublished.headers().firstValue("ETag"))
                        assertPublicPrivacy(explicitlyPublished.body())
                    }
                }
            }
        }
    }

    private data class OperatorResult(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun operator(directory: Path, endpoint: URI, command: String, vararg extra: String): OperatorResult {
        val run = Files.createTempDirectory(directory, "invocation-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select explicit owned scratch." })
        require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-discovery-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) { "Root must wire the actual CLI runtime classpath." }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", command,
            "--synthetic-local-only", "--endpoint", endpoint.toString(), "--inbox-table", inboxTable,
            "--catalog-table", catalogTable, "--namespace", namespace) + extra
        require((arguments + java.toString() + run.toString()).all { value ->
            value.all { it.code in 32..126 } && '\r' !in value && '\n' !in value
        }) { "ASCII child args only; IDs use Base64, and cursor bytes are passed exactly without repair." }
        val argumentFile = run.resolve("java-arguments.txt")
        Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n", transform = ::javaArgument), UTF_8, CREATE_NEW)
        val stdout = run.resolve("stdout.log")
        val stderr = run.resolve("stderr.log")
        val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) {
            environment["SystemRoot"] = systemRoot
            environment["WINDIR"] = systemRoot
        }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        Files.writeString(run.resolve("process-command.json"), json.writeValueAsString(linkedMapOf(
            "argv" to builder.command(), "expandedArguments" to arguments, "cwd" to run.toString(),
            "operatorCommand" to command, "argumentFile" to fileReference(argumentFile),
            "javaExecutable" to fileReference(java), "environmentKeysOnly" to environment.keys.sorted(),
        )) + "\n", UTF_8, CREATE_NEW)
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Owned operator exceeded its test watchdog; retained logs: $run")
            assertTrue(Files.size(stdout) <= 65_536 && Files.size(stderr) <= 65_536)
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertTrue(output.endsWith("\n"), "CLI must emit explicit UTF-8 JSON plus LF.")
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count())
            for (text in listOf(output, error)) {
                assertPrivateInputAbsent(text)
                assertFalse(text.contains(directory.toString()), "CLI output cannot echo selected local paths.")
            }
            return OperatorResult(process.exitValue(), json.readTree(output), output, error)
        } finally {
            var pidAbsent = false
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned CLI did not terminate.")
                }
                assertFalse(process.isAlive)
                pidAbsent = ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true)
                assertTrue(pidAbsent, "Owned CLI PID remains alive.")
            } finally {
                val receipt = linkedMapOf<String, Any>("pid" to process.pid(), "startedUtc" to started.toString(),
                    "endedUtc" to Instant.now().toString(), "forcedStop" to forced, "processAlive" to process.isAlive,
                    "pidAbsent" to pidAbsent, "terminationMode" to if (forced) "FORCED_EXACT_OWNED_PROCESS" else "NORMAL_PROCESS_EXIT",
                    "command" to fileReference(run.resolve("process-command.json")), "argumentFile" to fileReference(argumentFile))
                if (!process.isAlive) receipt["exitCode"] = process.exitValue()
                if (Files.isRegularFile(stdout)) receipt["stdout"] = fileReference(stdout)
                if (Files.isRegularFile(stderr)) receipt["stderr"] = fileReference(stderr)
                Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            }
        }
    }

    private fun assertPage(result: OperatorResult): JsonNode {
        assertSuccess(result, "PENDING_CANDIDATES_LOCAL")
        val body = result.body
        assertEquals(setOf("synthetic", "authorization", "cloudDurabilityProven", "paidWorkAuthorized", "outcome",
            "platform", "candidates", "evaluatedCount", "returnedCount", "queryCount", "continuation", "endOfPass",
            "receiptsValidated", "publicationPerformed", "absenceProvesRollback"), body.properties().map { it.key }.toSet())
        assertEquals("afdian", body.get("platform").stringValue())
        val candidates = body.get("candidates")
        assertTrue(candidates.isArray)
        assertTrue(body.get("evaluatedCount").isIntegralNumber)
        assertTrue(body.get("evaluatedCount").longValue() in 0L..1L)
        assertTrue(body.get("returnedCount").isIntegralNumber)
        assertEquals(candidates.size().toLong(), body.get("returnedCount").longValue())
        assertTrue(body.get("returnedCount").longValue() <= body.get("evaluatedCount").longValue())
        assertTrue(body.get("queryCount").isIntegralNumber)
        assertEquals(1L, body.get("queryCount").longValue(), "Reported count only; physical SDK instrumentation is a later test seam.")
        for (name in listOf("receiptsValidated", "publicationPerformed", "absenceProvesRollback")) {
            assertTrue(body.get(name).isBoolean)
            assertFalse(body.get(name).booleanValue())
        }
        assertTrue(body.get("endOfPass").isBoolean)
        val cursor = body.get("continuation")
        if (cursor.isNull) assertTrue(body.get("endOfPass").booleanValue())
        else {
            assertTrue(cursor.isString)
            assertFalse(cursor.stringValue().isEmpty())
            assertFalse(body.get("endOfPass").booleanValue())
        }
        for (candidate in candidates) {
            assertEquals(setOf("platform", "eventId", "rawPayloadSha256"), candidate.properties().map { it.key }.toSet())
            assertEquals("afdian", candidate.get("platform").stringValue())
            assertTrue(candidate.get("eventId").isString)
            assertTrue(Regex("[0-9a-f]{64}").matches(candidate.get("rawPayloadSha256").stringValue()))
        }
        return body
    }

    private fun assertSuccess(result: OperatorResult, outcome: String) {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertTrue(result.body.get("synthetic").isBoolean)
        assertTrue(result.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        for (name in listOf("cloudDurabilityProven", "paidWorkAuthorized")) {
            assertTrue(result.body.get(name).isBoolean)
            assertFalse(result.body.get(name).booleanValue())
        }
        assertEquals(outcome, result.body.get("outcome").stringValue())
    }

    private fun encodedKey(id: String): String = "event#afdian#" + Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray(UTF_8))
    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun fileReference(path: Path): Map<String, Any> = linkedMapOf("path" to path.toString(), "bytes" to Files.size(path),
        "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))))

    private fun assertPrivateInputAbsent(text: String) {
        for (value in listOf(rawA, rawB, Base64.getEncoder().encodeToString(rawA.toByteArray(UTF_8)),
            Base64.getEncoder().encodeToString(rawB.toByteArray(UTF_8)), "pending-discovery-a-private", "pending-discovery-b-private",
            "privatePayment", "rawPayloadBase64", "mappingDeclaration", "\"userId\"", recognitionA, recognitionB)) {
            assertFalse(text.contains(value), "Operator/public response leaked private input or mapped recognition.")
        }
    }

    private fun assertPublicPrivacy(text: String) {
        for (value in listOf(eventIdA, eventIdB, digestA, digestB, "pending-discovery-a-private", "pending-discovery-b-private",
            "privatePayment", "rawPayload", "mappingDeclaration", "rawPayloadSha256", "recognitionVersion", "catalogVersion",
            "writerEpoch", "\"recovery\"", "\"attemptCount\"", "\"continuation\"", "receiptsValidated")) {
            assertFalse(text.contains(value), "Public response leaked private event/store/discovery metadata.")
        }
    }

    companion object {
        private const val eventIdA = "pending-discovery-a-\u00e9-\u96ea"
        private const val eventIdB = "pending-discovery-b-\u00e9-\u96ea"
        private const val encodedA = "event#afdian#cGVuZGluZy1kaXNjb3ZlcnktYS3DqS3pm6o"
        private const val encodedB = "event#afdian#cGVuZGluZy1kaXNjb3ZlcnktYi3DqS3pm6o"
        private const val rawA = """{"synthetic":true,"event":"pending-discovery-a","privatePayment":"pending-discovery-a-private"}"""
        private const val rawB = """{"synthetic":true,"event":"pending-discovery-b","privatePayment":"pending-discovery-b-private"}"""
        private const val digestA = "170cc99882f30b67bb6fdecd3a46ea6dd412826f9d696609c3bf6564d964d705"
        private const val digestB = "67c852bb190510923329dda681a8e6b25d135a6f17982e03935fda15e2e5bfe9"
        private const val recognitionA = """{"platform":"afdian","userId":"pending-discovery-recognition-a","tier":"Synthetic discovery supporter A","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val recognitionB = """{"platform":"afdian","userId":"pending-discovery-recognition-b","tier":"Synthetic discovery supporter B","rank":20,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
