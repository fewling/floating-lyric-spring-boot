package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** First exact-key recovery tracer: actual operator JVMs, owned storage and ordinary public HTTP. */
@Tag("local-dynamodb")
class SupporterRecoveryCliHttpTest {
    @Test
    fun `fresh synthetic recovery processes publish one received supporter once and retain the one attempt`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("recovery-operator-processes"))
            val eventFile = directory.resolve("synthetic-recovery-event.json")
            val envelope = json.createObjectNode().put("schemaVersion", 1).put("synthetic", true)
                .put("platform", "afdian").put("eventId", eventId)
                .put("expectedRecognitionVersion", 0)
                .put("rawPayloadBase64", Base64.getEncoder().encodeToString(rawPayload.toByteArray(UTF_8)))
                .set("recognition", json.readTree(recognition))
            Files.writeString(eventFile, json.writeValueAsString(envelope), UTF_8, CREATE_NEW)

            assertSuccess(operator(directory, database.endpoint, "initialize-synthetic", "--writer-epoch", "1"),
                "INITIALIZED_SYNTHETIC")
            val received = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
            assertSuccess(received, "RECEIVED_LOCAL")
            val originalReceipt = received.body.get("receipt")
            assertReceipt(originalReceipt, "RECEIVED")
            assertTrue(originalReceipt.get("recognitionVersion").isNull)
            assertTrue(originalReceipt.get("catalogVersion").isNull)
            val inspected = operator(directory, database.endpoint, "receipt", *eventKeyOptions())
            assertSuccess(inspected, "RECEIPT_LOCAL")
            assertEquals(originalReceipt, inspected.body.get("receipt"),
                "Existing receipt lookup must establish durable input before testing recovery.")

            startApplication(database.endpoint).use { context ->
                val pending = publicPage(context)
                assertEquals(0, json.readTree(pending.body()).get("items").size(), "Receiving alone is not publication.")

                // This string-only process boundary compiles against the old CLI.
                // Its current INVALID_COMMAND/64 must cause a behavioral RED here,
                // after the real receive/receipt/empty-HTTP prerequisites succeeded.
                val recovered = operator(directory, database.endpoint, "recover-synthetic", *eventKeyOptions(),
                    "--writer-epoch", "1")
                assertRecovery(recovered)
                val recovery = recovered.body.get("recovery")
                val applied = recovered.body.get("receipt")
                val confirmed = operator(directory, database.endpoint, "receipt", *eventKeyOptions())
                assertSuccess(confirmed, "RECEIPT_LOCAL")
                assertEquals(applied, confirmed.body.get("receipt"), "Recovery must return the current durable applied receipt.")

                val published = publicPage(context)
                val items = json.readTree(published.body()).get("items")
                assertEquals(1, items.size())
                assertEquals(json.readTree(recognition), items.get(0), "Recovery must publish the exact validated recognition.")
                assertPublicPrivacy(published.body())

                // No in-memory recovery object crosses into this new operator JVM.
                val recoveredAgain = operator(directory, database.endpoint, "recover-synthetic", *eventKeyOptions(),
                    "--writer-epoch", "1")
                assertRecovery(recoveredAgain)
                assertEquals(recovery, recoveredAgain.body.get("recovery"), "An applied exact-key retry must retain the one attempt.")
                assertEquals(applied, recoveredAgain.body.get("receipt"), "A fresh recovery must not advance either public version.")
                val confirmedAgain = operator(directory, database.endpoint, "receipt", *eventKeyOptions())
                assertSuccess(confirmedAgain, "RECEIPT_LOCAL")
                assertEquals(applied, confirmedAgain.body.get("receipt"))
                val replayed = publicPage(context)
                assertEquals(published.body(), replayed.body(), "Repeated recovery must not add another public effect.")
                assertEquals(published.headers().firstValue("ETag"), replayed.headers().firstValue("ETag"))
                assertPublicPrivacy(replayed.body())
            }
        }
    }

    private data class OperatorResult(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun operator(directory: Path, endpoint: URI, command: String, vararg extra: String): OperatorResult {
        val run = Files.createTempDirectory(directory, "invocation-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
        require(scratch.isAbsolute && Files.isDirectory(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-recovery-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Root must wire the actual test runtime classpath to the separately selected operator JVM."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", command,
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", inboxTable, "--catalog-table", catalogTable, "--namespace", namespace) + extra
        // Own exact argument-file bytes; never shell-interpret caller values or
        // rely on Windows' bounded process command line for the resolved classpath.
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
        val lineage = linkedMapOf<String, Any>(
            "argv" to builder.command(), "cwd" to run.toString(), "operatorCommand" to command,
            "argumentFile" to argumentFile.toString(),
            "argumentFileSha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(argumentFile))),
        )
        Files.writeString(run.resolve("process-command.json"), json.writeValueAsString(lineage) + "\n", UTF_8, CREATE_NEW)
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Exact recovery operator exceeded its local deadline; logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count(), "Operator stdout must contain one JSON object.")
            for (text in listOf(output, error)) {
                assertPrivateInputAbsent(text)
                assertFalse(text.contains(recognition), "Operator output must not echo the mapped declaration.")
                assertFalse(text.contains(directory.toString()), "Operator output must not expose selected local input/output paths.")
            }
            return OperatorResult(process.exitValue(), json.readTree(output), output, error)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned recovery operator did not terminate.")
                }
                assertFalse(process.isAlive, "Exact owned recovery operator remains alive.")
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true), "Owned recovery operator PID remains alive.")
            } finally {
                val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                    .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            }
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun eventKeyOptions(): Array<String> = arrayOf("--platform", "afdian", "--event-id-base64",
        Base64.getEncoder().encodeToString(eventId.toByteArray(UTF_8)))

    private fun assertSuccess(result: OperatorResult, outcome: String) {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertTrue(result.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        assertFalse(result.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(result.body.get("paidWorkAuthorized").booleanValue())
        assertEquals(outcome, result.body.get("outcome").stringValue())
    }

    private fun assertRecovery(result: OperatorResult) {
        assertSuccess(result, "RECOVERY_LOCAL")
        val recovery = result.body.get("recovery")
        assertTrue(recovery.isObject)
        assertEquals("APPLIED", recovery.get("state").stringValue())
        assertTrue(recovery.get("attemptCount").isIntegralNumber)
        assertEquals(1L, recovery.get("attemptCount").longValue())
        val receipt = result.body.get("receipt")
        assertReceipt(receipt, "APPLIED")
        assertEquals(1L, receipt.get("recognitionVersion").longValue())
        assertEquals(1L, receipt.get("catalogVersion").longValue())
    }

    private fun assertReceipt(receipt: JsonNode, state: String) {
        assertEquals(setOf("platform", "eventId", "rawPayloadSha256", "state", "recognitionVersion", "catalogVersion"),
            receipt.properties().map { it.key }.toSet())
        assertEquals("afdian", receipt.get("platform").stringValue())
        assertEquals(eventId, receipt.get("eventId").stringValue())
        assertEquals(payloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals(state, receipt.get("state").stringValue())
    }

    private fun assertPrivateInputAbsent(text: String) {
        for (private in listOf(rawPayload, Base64.getEncoder().encodeToString(rawPayload.toByteArray(UTF_8)),
            "recovery-private-sentinel", "recovery-not-an-account", "privatePayment", "applicationUuid", "rawPayloadBase64")) {
            assertFalse(text.contains(private), "Operator/public output exposed private synthetic input.")
        }
    }

    private fun assertPublicPrivacy(text: String) {
        assertPrivateInputAbsent(text)
        for (private in listOf(eventId, "\"eventId\"", "\"receipt\"", "\"recovery\"", "\"attemptCount\"",
            "rawPayloadSha256", "recognitionVersion", "catalogVersion", "writerEpoch")) {
            assertFalse(text.contains(private), "Public response exposed private event/recovery/store metadata.")
        }
    }

    companion object {
        private const val eventId = "recovery-event-001"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-event-001","privatePayment":"recovery-private-sentinel","applicationUuid":"recovery-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"recovery-recognition-001","tier":"Synthetic recovery supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "a1baa9ba4e59b85ecbe008fd75520584e5e80138ccfa8db410ada3fd4287f80c"
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
