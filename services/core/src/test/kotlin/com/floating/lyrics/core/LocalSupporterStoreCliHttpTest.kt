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
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Separate real local operator processes -> shared storage -> ordinary public HTTP. */
@Tag("local-dynamodb")
class LocalSupporterStoreCliHttpTest {
    @Test
    fun `separate synthetic operator processes receipt and publish one durable supporter without exposing private input`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("operator-processes"))
            val eventFile = directory.resolve("synthetic-mapped-event.json")
            val envelope = json.createObjectNode()
                .put("schemaVersion", 1).put("synthetic", true)
                .put("platform", "afdian").put("eventId", eventId)
                .put("expectedRecognitionVersion", 0)
                .put("rawPayloadBase64", Base64.getEncoder().encodeToString(rawPayload.toByteArray(UTF_8)))
                .set("recognition", json.readTree(recognition))
            Files.writeString(eventFile, json.writeValueAsString(envelope), UTF_8, CREATE_NEW)

            val initialized = operator(directory, database.endpoint, "initialize-synthetic", "--writer-epoch", "1")
            assertSuccess(initialized, "INITIALIZED_SYNTHETIC")

            val received = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
            assertSuccess(received, "RECEIVED_LOCAL")
            val originalReceipt = received.body.get("receipt")
            assertReceipt(originalReceipt, "RECEIVED")
            assertTrue(originalReceipt.get("recognitionVersion").isNull)
            assertTrue(originalReceipt.get("catalogVersion").isNull)
            val inspected = operator(directory, database.endpoint, "receipt", *eventKeyOptions())
            assertSuccess(inspected, "RECEIPT_LOCAL")
            assertEquals(originalReceipt, inspected.body.get("receipt"), "A fresh operator must read the original durable receipt.")

            startApplication(database.endpoint).use { context ->
                val pending = publicPage(context)
                assertEquals(0, json.readTree(pending.body()).get("items").size(), "Receiving is not publication.")
                val published = operator(directory, database.endpoint, "publish-synthetic", *eventKeyOptions(), "--writer-epoch", "1")
                assertSuccess(published, "APPLIED_LOCAL")
                val applied = published.body.get("receipt")
                assertReceipt(applied, "APPLIED")
                assertEquals(1L, applied.get("recognitionVersion").longValue())
                assertEquals(1L, applied.get("catalogVersion").longValue())
                val public = publicPage(context)
                val items = json.readTree(public.body()).get("items")
                assertEquals(1, items.size())
                assertEquals(json.readTree(recognition), items.get(0))
                assertPrivateInputAbsent(public.body())
                for (private in listOf(eventId, "recognitionVersion", "catalogVersion", "writerEpoch")) {
                    assertFalse(public.body().contains(private), "Public response leaked an operator/store identity.")
                }

                val receivedAgain = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
                assertSuccess(receivedAgain, "RECEIVED_LOCAL")
                assertEquals(originalReceipt, receivedAgain.body.get("receipt"), "Receive replay retains the original acknowledgement.")
                val publishedAgain = operator(directory, database.endpoint, "publish-synthetic", *eventKeyOptions(), "--writer-epoch", "1")
                assertSuccess(publishedAgain, "APPLIED_LOCAL")
                assertEquals(applied, publishedAgain.body.get("receipt"))
                val inspectedAgain = operator(directory, database.endpoint, "receipt", *eventKeyOptions())
                assertSuccess(inspectedAgain, "RECEIPT_LOCAL")
                assertEquals(applied, inspectedAgain.body.get("receipt"), "Separate retries cannot advance either durable version.")
                val replayed = publicPage(context)
                assertEquals(public.body(), replayed.body())
                assertEquals(public.headers().firstValue("ETag"), replayed.headers().firstValue("ETag"))
            }
        }
    }

    @Test
    fun `malformed admission leaves no receipt and the exact Unicode event key can later publish normally`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("operator-admission"))
            val eventFile = directory.resolve("same-exact-event.json")
            val encodedPayload = Base64.getEncoder().encodeToString(admissionPayload.toByteArray(UTF_8))
            val envelope = json.createObjectNode().put("schemaVersion", 1).put("synthetic", true)
                .put("platform", "afdian").put("eventId", admissionEventId)
                .put("expectedRecognitionVersion", 0).put("rawPayloadBase64", encodedPayload)
                .set("recognition", json.readTree(recognition))
            val valid = json.writeValueAsString(envelope)
            assertSuccess(operator(directory, database.endpoint, "initialize-synthetic", "--writer-epoch", "1"),
                "INITIALIZED_SYNTHETIC")

            // One admission boundary, not simulated SDK failures. Each child
            // receives the same exact file/key with one malformed declaration.
            val malformed = listOf(
                valid.replace("\"rawPayloadBase64\":\"$encodedPayload\"", "\"rawPayloadBase64\":\"$admissionSentinel\""),
                valid.replaceFirst("{", "{\"schemaVersion\":1,"),
                valid + """ {"private":"$admissionSentinel"}""",
                valid.replace("\"expectedRecognitionVersion\":0", "\"expectedRecognitionVersion\":\"0\""),
            )
            for (candidate in malformed) {
                assertFalse(candidate == valid, "The intended malformed input mutation must actually land.")
                Files.writeString(eventFile, candidate, UTF_8)
                val rejected = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
                assertSafeFailure(rejected, 64, "INVALID_COMMAND")
                assertAdmissionPrivateAbsent(rejected, encodedPayload)
            }
            val missing = operator(directory, database.endpoint, "receipt", *eventKeyOptions(admissionEventId))
            assertSafeFailure(missing, 5, "NOT_FOUND_LOCAL")
            assertTrue(missing.body.get("absenceProvesRollback").isBoolean)
            assertFalse(missing.body.get("absenceProvesRollback").booleanValue(),
                "Not-found must not be presented as a rollback proof.")

            startApplication(database.endpoint).use { context ->
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size(), "Rejected admission grants no public effect.")
                // Restore only the synthetic driver input—not inbox/catalog
                // state—then retry the original exact event identity.
                Files.writeString(eventFile, valid, UTF_8)
                val received = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
                assertSuccess(received, "RECEIVED_LOCAL")
                val original = received.body.get("receipt")
                assertReceipt(original, "RECEIVED", admissionEventId, admissionPayloadSha256)
                assertTrue(original.get("recognitionVersion").isNull)
                assertTrue(original.get("catalogVersion").isNull)
                val inspected = operator(directory, database.endpoint, "receipt", *eventKeyOptions(admissionEventId))
                assertSuccess(inspected, "RECEIPT_LOCAL")
                assertEquals(original, inspected.body.get("receipt"), "Lookup must preserve whitespace, Unicode and newline exactly.")
                val published = operator(directory, database.endpoint, "publish-synthetic", *eventKeyOptions(admissionEventId),
                    "--writer-epoch", "1")
                assertSuccess(published, "APPLIED_LOCAL")
                val applied = published.body.get("receipt")
                assertReceipt(applied, "APPLIED", admissionEventId, admissionPayloadSha256)
                assertEquals(1L, applied.get("recognitionVersion").longValue())
                assertEquals(1L, applied.get("catalogVersion").longValue())
                val public = publicPage(context)
                val items = json.readTree(public.body()).get("items")
                assertEquals(1, items.size())
                assertEquals(json.readTree(recognition), items.get(0))
                assertPrivateInputAbsent(public.body())
                assertFalse(public.body().contains(admissionSentinel))
                assertFalse(public.body().contains(encodedPayload))

                val receivedAgain = operator(directory, database.endpoint, "receive-synthetic", "--event-file", eventFile.toString())
                assertSuccess(receivedAgain, "RECEIVED_LOCAL")
                assertEquals(original, receivedAgain.body.get("receipt"))
                val publishedAgain = operator(directory, database.endpoint, "publish-synthetic", *eventKeyOptions(admissionEventId),
                    "--writer-epoch", "1")
                assertSuccess(publishedAgain, "APPLIED_LOCAL")
                assertEquals(applied, publishedAgain.body.get("receipt"))
                for (result in listOf(received, inspected, published, receivedAgain, publishedAgain)) {
                    assertAdmissionPrivateAbsent(result, encodedPayload)
                }
                val replayed = publicPage(context)
                assertEquals(public.body(), replayed.body())
                assertEquals(public.headers().firstValue("ETag"), replayed.headers().firstValue("ETag"))
            }
        }
    }

    private data class OperatorResult(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun operator(directory: Path, endpoint: URI, command: String, vararg extra: String): OperatorResult {
        val run = Files.createTempDirectory(directory, "invocation-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
        require(scratch.isAbsolute && Files.isDirectory(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Root must wire the actual test runtime classpath to the separately selected operator JVM."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", command,
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", inboxTable, "--catalog-table", catalogTable, "--namespace", namespace) + extra
        // An owned Java argument file avoids Windows' process command-line size
        // limit without changing any caller token or shell-interpreting values.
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
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Exact operator process exceeded its local deadline; logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count(), "Operator stdout must contain one JSON object.")
            assertPrivateInputAbsent(output)
            assertPrivateInputAbsent(error)
            assertFalse(output.contains(recognition), "CLI output must not echo the full mapped declaration.")
            assertFalse(error.contains(recognition), "CLI errors must not echo the full mapped declaration.")
            assertFalse(output.contains(directory.toString()), "CLI stdout must not reveal its selected local input/output path.")
            assertFalse(error.contains(directory.toString()), "CLI stderr must not reveal its selected local input/output path.")
            return OperatorResult(process.exitValue(), json.readTree(output), output, error)
        } finally {
            if (process.isAlive) {
                forced = true
                process.destroyForcibly()
                assertTrue(process.waitFor(5, SECONDS), "Exact owned operator process did not terminate.")
            }
            val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
            if (!process.isAlive) receipt.put("exitCode", process.exitValue())
            Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun eventKeyOptions(id: String = eventId): Array<String> = arrayOf("--platform", "afdian", "--event-id-base64",
        Base64.getEncoder().encodeToString(id.toByteArray(UTF_8)))

    private fun assertSuccess(result: OperatorResult, outcome: String) {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertTrue(result.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        assertFalse(result.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(result.body.get("paidWorkAuthorized").booleanValue())
        assertEquals(outcome, result.body.get("outcome").stringValue())
    }

    private fun assertReceipt(receipt: JsonNode, state: String, expectedId: String = eventId,
        expectedPayloadSha256: String = payloadSha256) {
        assertEquals(setOf("platform", "eventId", "rawPayloadSha256", "state", "recognitionVersion", "catalogVersion"),
            receipt.properties().map { it.key }.toSet())
        assertEquals("afdian", receipt.get("platform").stringValue())
        assertEquals(expectedId, receipt.get("eventId").stringValue())
        assertEquals(expectedPayloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals(state, receipt.get("state").stringValue())
    }

    private fun assertSafeFailure(result: OperatorResult, exit: Int, outcome: String) {
        assertEquals(exit, result.exit, result.stdout + result.stderr)
        assertEquals(setOf("synthetic", "authorization", "cloudDurabilityProven", "paidWorkAuthorized", "outcome") +
            (if (outcome == "NOT_FOUND_LOCAL") setOf("absenceProvesRollback") else emptySet()),
            result.body.properties().map { it.key }.toSet(), "A rejection may not add paths, raw input, exceptions or a receipt.")
        assertTrue(result.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        assertFalse(result.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(result.body.get("paidWorkAuthorized").booleanValue())
        assertEquals(outcome, result.body.get("outcome").stringValue())
    }

    private fun assertAdmissionPrivateAbsent(result: OperatorResult, encodedPayload: String) {
        for (private in listOf(admissionSentinel, admissionPayload, encodedPayload)) {
            assertFalse((result.stdout + result.stderr).contains(private), "Admission output echoed synthetic private input.")
        }
    }

    private fun assertPrivateInputAbsent(text: String) {
        for (private in listOf(rawPayload, "operator-private-sentinel", "operator-not-an-account", "privatePayment",
            "applicationUuid", "rawPayloadBase64")) {
            assertFalse(text.contains(private), "Operator/public output exposed private input or the complete mapped declaration.")
        }
    }

    companion object {
        private const val eventId = "operator-event-001"
        private const val rawPayload = """{"synthetic":true,"event":"operator-event-001","privatePayment":"operator-private-sentinel","applicationUuid":"operator-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"operator-recognition-001","tier":"Synthetic operator supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "1048c86bcb820db5da70d92b8186f21f3331c2a8612fe566a7abe1a7b9ff25af"
        private const val admissionEventId = " \tDonation 雪\n "
        private const val admissionSentinel = "SYNTHETIC-ADMISSION-DO-NOT-ECHO"
        private const val admissionPayload = """{"synthetic":true,"privatePayment":"negative-private-payment","doNotEcho":"SYNTHETIC-ADMISSION-DO-NOT-ECHO"}"""
        private const val admissionPayloadSha256 = "5d74a0081399c75936e59510ea24e7846f7d95d76b1eeb21f4f77126a3fe322f"
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
