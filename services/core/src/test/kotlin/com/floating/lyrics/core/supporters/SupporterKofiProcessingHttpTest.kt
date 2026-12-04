package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** First processing tracer: real ingress/public HTTP and a fresh CLI JVM, never a keyed manual publish. */
@Tag("local-dynamodb")
class SupporterKofiProcessingHttpTest {
    @Test
    fun `bounded Ko-fi processing discovers an accepted form and publishes its recognition without an event key`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("kofi-processing-first-tracer"))
            SpringApplicationBuilder(CoreApplication::class.java).run(
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=${database.endpoint}",
                "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable",
                "--local.supporters-store.namespace=$processingNamespace",
                "--local.supporters-kofi.enabled=true",
                "--local.supporters-kofi.verification-token=$dummyToken",
            ).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val key = SupporterEventKey(SupporterPlatform.KOFI, transactionId)
                assertNull(store.receipt(key))
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())

                val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString("data=" + URLEncoder.encode(payload, UTF_8), UTF_8)).build()
                val acknowledged = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8))
                }
                assertEquals(200, acknowledged.statusCode(), "Real authenticated form admission must succeed before processing is tested.")
                assertEquals("", acknowledged.body(), "Receipt acknowledgement must not echo private input.")
                val durable = store.receipt(key)
                assertNotNull(durable, "The actual HTTP acceptance must leave an original shared durable receipt.")
                val received = checkNotNull(durable)
                assertEquals(key, received.key)
                assertEquals(payloadSha256, received.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, received.state)
                assertNull(received.recognitionVersion)
                assertNull(received.catalogVersion)
                val afterReceipt = publicPage(context)
                assertEquals(empty.body(), afterReceipt.body(), "Accepted ingress is still not publication.")
                assertEquals(empty.headers().firstValue("ETag"), afterReceipt.headers().firstValue("ETag"))
                Files.writeString(directory.resolve("before-processing.json"), json.writeValueAsString(
                    json.createObjectNode().put("actualIngressStatus", acknowledged.statusCode())
                        .put("receiptState", received.state.name).put("rawPayloadSha256", received.rawPayloadSha256)
                        .put("actualPublicItemCount", json.readTree(afterReceipt.body()).get("items").size())
                        .put("publicationUnchanged", empty.body() == afterReceipt.body()),
                ) + "\n", UTF_8, CREATE_NEW)

                // String-only CLI seam: old production code compiles unchanged.
                // INVALID_COMMAND/64 is the intended behavioral RED only after
                // the real form/receipt/public-empty checkpoint above exists.
                val processed = processPending(directory, database.endpoint)
                assertEquals(0, processed.exit, "Bounded discovered processing must succeed without a caller-supplied event key.\n" + processed.stdout + processed.stderr)
                assertEquals("KOFI_PENDING_PROCESSED_LOCAL", processed.body.get("outcome").stringValue())
                assertTrue(processed.body.get("synthetic").booleanValue())
                assertEquals("NONE_LOCAL_REHEARSAL", processed.body.get("authorization").stringValue())
                assertFalse(processed.body.get("cloudDurabilityProven").booleanValue())
                assertFalse(processed.body.get("paidWorkAuthorized").booleanValue())

                val published = publicPage(context)
                assertEquals(json.readTree(expectedPublicItems), json.readTree(published.body()).get("items"),
                    "The same real API must expose exactly the admitted transaction/name/date after discovered processing.")
                val applied = checkNotNull(store.receipt(key))
                assertEquals(key, applied.key)
                assertEquals(payloadSha256, applied.rawPayloadSha256)
                assertEquals(SupporterReceiptState.APPLIED, applied.state)
                assertEquals(1L, applied.recognitionVersion)
                assertEquals(1L, applied.catalogVersion)
                assertPrivateAbsent(published.body())
                for (field in listOf("rawPayloadSha256", "recognitionVersion", "catalogVersion", "writerEpoch", "attemptCount", "runId")) {
                    assertFalse(published.body().contains(field), "Public HTTP must not expose processing metadata.")
                }
            }
        }
    }

    private data class Processed(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun processPending(directory: Path, endpoint: URI): Processed {
        val run = Files.createDirectory(directory.resolve("process-pending-001"))
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
        require(scratch.isAbsolute && Files.isDirectory(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-kofi-processing-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Root must wire the actual runtime classpath for the separate processing JVM."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", "process-kofi-pending",
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", inboxTable, "--catalog-table", catalogTable, "--namespace", processingNamespace,
            "--writer-epoch", "1", "--max-evaluated-items", "1")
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
        val lineage = linkedMapOf<String, Any>("argv" to builder.command(), "cwd" to run.toString(),
            "argumentFile" to argumentFile.toString(), "argumentFileSha256" to HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(argumentFile))))
        Files.writeString(run.resolve("process-command.json"), json.writeValueAsString(lineage) + "\n", UTF_8, CREATE_NEW)
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Exact owned processing JVM exceeded the local deadline; logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count(), "Actual CLI stdout must be one JSON object.")
            assertPrivateAbsent(output)
            assertPrivateAbsent(error)
            return Processed(process.exitValue(), json.readTree(output), output, error)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned processing JVM did not terminate.")
                }
                assertFalse(process.isAlive, "Exact owned processing JVM remains alive.")
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true), "Owned processing JVM PID remains alive.")
            } finally {
                val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                    .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            }
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun assertPrivateAbsent(text: String) {
        for (value in listOf(dummyToken, "processing-private-message", "processing-private@example.invalid", "337.01", "HKD",
            "processing-kofi-337-message-001", "verification_token", "message_id", "amount", "currency", "email",
            "\"rawPayload\"", "rawPayloadBase64", "mappingDeclaration")) {
            assertFalse(text.contains(value), "Actual CLI/public output leaked private synthetic input.")
        }
    }

    companion object {
        private const val processingNamespace = "synthetic-kofi-processing-337#supporters#v1"
        private const val dummyToken = "synthetic-only-kofi-processing-337-token"
        private const val transactionId = "processing-kofi-337-transaction-001"
        private const val payload = """{"verification_token":"synthetic-only-kofi-processing-337-token","message_id":"processing-kofi-337-message-001","timestamp":"2026-11-20T09:41:00Z","type":"Donation","is_public":true,"from_name":"  Processing Ko-fi Supporter  ","message":"processing-private-message","amount":"337.01","currency":"HKD","email":"processing-private@example.invalid","is_subscription_payment":false,"is_first_subscription_payment":false,"kofi_transaction_id":"processing-kofi-337-transaction-001"}"""
        private const val payloadSha256 = "a579567c797af4a497450a6041631c0e5f3361eec84b4a4f41757ae4c4c56060"
        private const val expectedPublicItems = """[{"platform":"kofi","id":"processing-kofi-337-transaction-001","supportedAt":"2026-11-20T09:41:00Z","displayName":"Processing Ko-fi Supporter","avatarUrl":null}]"""
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
