package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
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
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Real local HTTP/discovery/restart/operator/public tracer; no live provider or cloud acceptance. */
@Tag("local-dynamodb")
class SupporterAfdianDurableHintHttpTest {
    @Test
    fun `authenticated hint survives provider outage and restart before bounded verified publication`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val targetKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Fixture DDL only, never a target inbox/projection seed.
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-durable-hint-tracer"))
            Files.writeString(evidence.resolve("baseline-callback.json"), AfdianDurableHintOracle.baselineCallback, UTF_8, CREATE_NEW)
            Files.writeString(evidence.resolve("target-callback.json"), AfdianDurableHintOracle.targetCallback, UTF_8, CREATE_NEW)
            assertEquals(AfdianDurableHintOracle.baselineDigest, sha256(AfdianDurableHintOracle.baselineCallback.toByteArray(UTF_8)))
            assertEquals(AfdianDurableHintOracle.targetDigest, sha256(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)))
            AfdianDurableHintProviderFixture(Files.createDirectory(evidence.resolve("provider"))).use { provider ->
                val first = Files.createDirectory(evidence.resolve("before-restart"))
                val initialContext = provider.invocation("initial-application-start", 0) { open(database.endpoint, provider.endpoint) }
                val checkpoint = try {
                    val store = initialContext.getBean(SharedSupporterStore::class.java)
                    store.initializeSynthetic(writerEpoch = 1)
                    assertNull(store.receipt(baselineKey))
                    assertNull(store.receipt(targetKey))
                    client().use { http ->
                        val empty = get(http, initialContext, first, "empty")
                        assertEquals(200, empty.statusCode())
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        val acknowledged = provider.invocation("baseline-http", 3) {
                            post(http, initialContext, first, "baseline-ingress", AfdianDurableHintOracle.baselineCallback)
                        }
                        assertEquals(200, acknowledged.statusCode(), "Verified baseline HTTP is a prerequisite, not the intended RED.")
                        assertEquals(0, acknowledged.body().size)
                        val received = checkNotNull(store.receipt(baselineKey))
                        assertEquals(SupporterReceiptState.RECEIVED, received.state)
                        assertEquals(AfdianDurableHintOracle.baselineDigest, received.rawPayloadSha256)
                        assertNull(received.recognitionVersion)
                        assertNull(received.catalogVersion)
                        val beforeR1 = get(http, initialContext, first, "baseline-before-r1")
                        assertArrayEquals(empty.body(), beforeR1.body(), "Ingress alone must not publish the baseline.")
                        val recovered = provider.invocation("baseline-r1", 0) {
                            AfdianDurableHintCliProcess.recover(first, "baseline-r1", database.endpoint,
                                AfdianDurableHintOracle.namespace, AfdianDurableHintOracle.baselineEvent)
                        }
                        assertEquals(0, recovered.exit, recovered.stdout + recovered.stderr)
                        assertScope(recovered.body)
                        assertEquals("RECOVERY_LOCAL", recovered.body.get("outcome").stringValue())
                        assertEquals("APPLIED", recovered.body.get("recovery").get("state").stringValue())
                        assertEquals(1L, recovered.body.get("recovery").get("attemptCount").longValue())
                        val baseline = checkNotNull(store.receipt(baselineKey))
                        assertEquals(received.copy(state = SupporterReceiptState.APPLIED,
                            recognitionVersion = 1, catalogVersion = 1), baseline)
                        assertPublic(get(http, initialContext, first, "baseline-published"),
                            AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                        assertNotModified(get(http, initialContext, first, "baseline-304", AfdianDurableHintOracle.baselineEtag),
                            AfdianDurableHintOracle.baselineEtag)

                        val rejected = provider.invocation("target-provider-outage", 1) {
                            post(http, initialContext, first, "outage-ingress", AfdianDurableHintOracle.targetCallback)
                        }
                        assertEquals(503, rejected.statusCode(), "Unavailable verification must not grant or acknowledge mapped recognition.")
                        assertEquals(0, rejected.body().size)
                        provider.assertHealthy()
                        assertEquals(baseline, store.receipt(baselineKey))
                        assertPublic(get(http, initialContext, first, "last-good-after-outage"),
                            AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                        assertNotModified(get(http, initialContext, first, "last-good-304", AfdianDurableHintOracle.baselineEtag),
                            AfdianDurableHintOracle.baselineEtag)

                        // Existing command and real Query: current production loses this hint before reaching any new CLI.
                        val candidates = discoverPass(first, "outage-discovery", database.endpoint, provider)
                        write(first.resolve("durable-discovery-checkpoint.json"), mapOf("actualIngressStatus" to rejected.statusCode(),
                            "expectedEventId" to AfdianDurableHintOracle.targetEvent, "expectedDigest" to AfdianDurableHintOracle.targetDigest,
                            "actualCandidates" to candidates.map { json.readTree(it) }, "lastGoodVerified" to true,
                            "qualification" to "MISSING_DURABLE_HINT_IS_THE_FIRST_BEHAVIORAL_RED_NOT_A_NEW_COMMAND_OR_SYMBOL"))
                        assertEquals(listOf(targetIdentity), candidates,
                            "MISSING_DURABLE_AUTHENTICATED_HINT: real503 must retain the original key/digest in existing AFDIAN discovery.")

                        val inspection = provider.invocation("inspect-unverified", 0) {
                            AfdianDurableHintCliProcess.inspect(first, "inspect-unverified", database.endpoint,
                                AfdianDurableHintOracle.namespace, AfdianDurableHintOracle.targetEvent)
                        }
                        assertEquals(0, inspection.exit, inspection.stdout + inspection.stderr)
                        assertScope(inspection.body)
                        assertEquals("AFDIAN_VERIFICATION_LOCAL", inspection.body.get("outcome").stringValue())
                        assertEquals("UNVERIFIED", inspection.body.get("ingressState").stringValue())
                        assertEquals(json.readTree(targetIdentity), inspection.body.get("event"))
                        assertTrue(inspection.body.get("mappedReceipt").isNull, "An unverified hint is not a mapped receipt.")
                        val verification = inspection.body.get("verification")
                        assertEquals("BACKOFF", verification.get("state").stringValue())
                        assertEquals(1L, verification.get("attemptCount").longValue())
                        assertFalse(verification.has("recognitionVersion"))
                        assertFalse(verification.has("catalogVersion"))
                        val at = verification.get("backoffAtEpochMillis").decimalValue().longValueExact()
                        val due = verification.get("nextAttemptAtEpochMillis").decimalValue().longValueExact()
                        assertEquals(5000L, Math.subtractExact(due, at), "First-phase due time uses the selected5s backoff, not a reset.")
                        InitialCheckpoint(baseline, due)
                    }
                } finally {
                    close(initialContext, first)
                }

                val baseline = checkpoint.receipt
                val originalDataset = database.database
                database.restart() // Ordinary stop/reopen of the SAME owner, not a DB crash claim.
                assertEquals(originalDataset, database.database)
                write(evidence.resolve("ordinary-database-restart.json"), mapOf("sameOwnedDataset" to true,
                    "dataset" to database.database.toString(), "endpoint" to database.endpoint.toString(),
                    "observedUtc" to Instant.now().toString(), "qualification" to "ORDINARY_RESTART_NOT_CRASH_OR_CLOUD_DURABILITY"))
                provider.restore()
                val second = Files.createDirectory(evidence.resolve("after-restart"))
                val reopened = provider.invocation("reopened-application-start", 0) { open(database.endpoint, provider.endpoint) }
                try {
                    val store = reopened.getBean(SharedSupporterStore::class.java)
                    client().use { http ->
                        assertEquals(baseline, store.receipt(baselineKey))
                        assertPublic(get(http, reopened, second, "reopened-last-good"),
                            AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                        assertNotModified(get(http, reopened, second, "reopened-304", AfdianDurableHintOracle.baselineEtag),
                            AfdianDurableHintOracle.baselineEtag)
                        assertEquals(listOf(targetIdentity), discoverPass(second, "reopened-discovery", database.endpoint, provider),
                            "Ordinary restart must retain the original hint rather than depend on an HTTP retry.")
                        waitUntilDue(checkpoint.due, second)
                        val processed = processPass(second, database.endpoint, provider)
                        assertEquals(1, processed.size, "Exactly the one original unverified candidate should be processed.")
                        val result = processed.single()
                        assertEquals("afdian", result.get("platform").stringValue())
                        assertEquals(AfdianDurableHintOracle.targetEvent, result.get("eventId").stringValue())
                        assertEquals(AfdianDurableHintOracle.targetDigest, result.get("rawPayloadSha256").stringValue())
                        assertTrue(result.get("originalIngressValidated").booleanValue())
                        assertEquals("APPLIED", result.get("outcome").stringValue(), "Exit0 or VERIFIED alone is not published recognition.")
                        assertEquals("VERIFIED", result.get("verification").get("state").stringValue())
                        assertEquals(2L, result.get("verification").get("attemptCount").longValue())
                        assertEquals("APPLIED", result.get("recovery").get("state").stringValue())
                        assertEquals(1L, result.get("recovery").get("attemptCount").longValue())
                        val receipt = result.get("receipt")
                        assertEquals("APPLIED", receipt.get("state").stringValue())
                        assertEquals(1L, receipt.get("recognitionVersion").longValue())
                        assertEquals(2L, receipt.get("catalogVersion").longValue())
                        val actual = checkNotNull(store.receipt(targetKey))
                        assertEquals(SupporterReceiptState.APPLIED, actual.state)
                        assertEquals(AfdianDurableHintOracle.targetDigest, actual.rawPayloadSha256)
                        assertEquals(1L, actual.recognitionVersion)
                        assertEquals(2L, actual.catalogVersion)
                        assertEquals(baseline, store.receipt(baselineKey), "The new supporter must not rewrite the old receipt.")
                        assertPublic(get(http, reopened, second, "published-target"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                        assertNotModified(get(http, reopened, second, "target-304", AfdianDurableHintOracle.finalEtag), AfdianDurableHintOracle.finalEtag)
                        val finalInspection = provider.invocation("inspect-applied", 0) {
                            AfdianDurableHintCliProcess.inspect(second, "inspect-applied", database.endpoint,
                                AfdianDurableHintOracle.namespace, AfdianDurableHintOracle.targetEvent)
                        }
                        assertEquals(0, finalInspection.exit, finalInspection.stdout + finalInspection.stderr)
                        assertScope(finalInspection.body)
                        assertEquals("AFDIAN_VERIFICATION_LOCAL", finalInspection.body.get("outcome").stringValue())
                        assertEquals("APPLIED", finalInspection.body.get("ingressState").stringValue())
                        assertEquals(json.readTree(targetIdentity), finalInspection.body.get("event"))
                        assertEquals("VERIFIED", finalInspection.body.get("verification").get("state").stringValue())
                        assertEquals(2L, finalInspection.body.get("verification").get("attemptCount").longValue())
                        assertEquals("APPLIED", finalInspection.body.get("mappedReceipt").get("state").stringValue())
                        provider.assertHealthy()
                        assertEquals(7, provider.requestCount(), "Only baseline3, failed exact lookup1 and restored exact/latest/sponsor verification3 are allowed.")
                    }
                } finally {
                    close(reopened, second)
                }
            }
        }
    }

    private data class InitialCheckpoint(val receipt: SupporterEventReceipt, val due: Long)

    private fun discoverPass(directory: Path, label: String, endpoint: URI, provider: AfdianDurableHintProviderFixture): List<String> {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val candidates = mutableListOf<String>()
        repeat(4) { page ->
            val result = provider.invocation("$label-${page + 1}", 0) {
                AfdianDurableHintCliProcess.discover(directory, "$label-${page + 1}", endpoint, AfdianDurableHintOracle.namespace, cursor)
            }
            assertEquals(0, result.exit, result.stdout + result.stderr)
            assertScope(result.body)
            assertEquals("PENDING_CANDIDATES_LOCAL", result.body.get("outcome").stringValue())
            assertEquals("afdian", result.body.get("platform").stringValue())
            assertEquals(1, result.body.get("queryCount").intValue())
            assertTrue(result.body.get("evaluatedCount").intValue() in 0..1)
            assertFalse(result.body.get("receiptsValidated").booleanValue())
            assertFalse(result.body.get("publicationPerformed").booleanValue())
            assertFalse(result.body.get("absenceProvesRollback").booleanValue())
            val actual = result.body.get("candidates")
            assertTrue(actual.isArray)
            assertEquals(actual.size(), result.body.get("returnedCount").intValue())
            for (candidate in actual) candidates.add(json.writeValueAsString(candidate))
            val continuation = result.body.get("continuation")
            assertEquals(continuation.isNull, result.body.get("endOfPass").booleanValue())
            if (continuation.isNull) return candidates
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Actual discovery continuation must progress, including empty pages.")
        }
        error("A finite two-event fixture did not finish its bounded discovery pass.")
    }

    private fun processPass(directory: Path, endpoint: URI, provider: AfdianDurableHintProviderFixture): List<JsonNode> {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val results = mutableListOf<JsonNode>()
        val credentials = AfdianDurableHintCliProcess.Credentials(provider.endpoint, AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken)
        repeat(4) { page ->
            val result = provider.invocation("normal-processing-${page + 1}") {
                AfdianDurableHintCliProcess.process(directory, "normal-processing-${page + 1}", endpoint,
                    AfdianDurableHintOracle.namespace, cursor, credentials)
            }
            assertEquals(0, result.exit, result.stdout + result.stderr)
            assertScope(result.body)
            assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", result.body.get("outcome").stringValue())
            assertEquals("afdian", result.body.get("platform").stringValue())
            assertEquals(1, result.body.get("queryCount").intValue())
            assertTrue(result.body.get("evaluatedCount").intValue() in 0..1)
            val actual = result.body.get("results")
            assertTrue(actual.isArray)
            for (candidate in actual) results.add(candidate)
            val continuation = result.body.get("continuation")
            assertEquals(continuation.isNull, result.body.get("endOfPass").booleanValue())
            if (continuation.isNull) return results
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Worker must resume the actual continuation, not manually select an event.")
        }
        error("A finite two-event fixture did not finish its bounded processing pass.")
    }

    private fun waitUntilDue(due: Long, directory: Path) {
        val began = Instant.now()
        val deadline = System.nanoTime() + SECONDS.toNanos(6)
        while (Instant.now().toEpochMilli() < due) {
            check(System.nanoTime() < deadline) { "Actual first-backoff due time was not reached within the selected policy's wait allowance." }
            Thread.sleep(25)
        }
        write(directory.resolve("due-wait.json"), mapOf("recordedNextAttemptAtEpochMillis" to due,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(),
            "productClockOverride" to false, "journalReset" to false))
    }

    private fun open(endpoint: URI, provider: URI): ConfigurableApplicationContext = SpringApplicationBuilder(CoreApplication::class.java).run(
        "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
        "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=$inboxTable",
        "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=${AfdianDurableHintOracle.namespace}",
        "--local.supporters-kofi.enabled=false", "--local.supporters-afdian.enabled=true",
        "--local.supporters-afdian.verification-token=${AfdianDurableHintOracle.verificationToken}",
        "--local.supporters-afdian.creator-user-id=${AfdianDurableHintOracle.creator}",
        "--local.supporters-afdian.api-token=${AfdianDurableHintOracle.apiToken}", "--local.supporters-afdian.provider-endpoint=$provider")

    private fun close(context: ConfigurableApplicationContext, directory: Path) {
        try {
            context.close()
        } finally {
            write(directory.resolve("application-stop.json"), mapOf("contextId" to context.id, "contextActive" to context.isActive,
                "ownerJvmPid" to ProcessHandle.current().pid(), "endedUtc" to Instant.now().toString()))
            check(!context.isActive) { "Owned Spring application did not close normally." }
        }
    }

    private fun post(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String, callback: String): HttpResponse<ByteArray> =
        exchange(http, context, HttpRequest.newBuilder(base(context).resolve("/internal/local/supporters/afdian?token=${AfdianDurableHintOracle.verificationToken}"))
            .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofByteArray(callback.toByteArray(UTF_8))).build(), directory, label)

    private fun get(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String, etag: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(base(context).resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache")
        if (etag != null) request.header("If-None-Match", etag)
        return exchange(http, context, request.GET().build(), directory, label)
    }

    private fun exchange(http: HttpClient, context: ConfigurableApplicationContext, request: HttpRequest, directory: Path, label: String): HttpResponse<ByteArray> {
        val started = Instant.now()
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(directory.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        write(directory.resolve("$label-http.json"), mapOf("method" to request.method(),
            "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}", "queryRecorded" to false,
            "pid" to ProcessHandle.current().pid(), "port" to base(context).port, "contextId" to context.id,
            "startedUtc" to started.toString(), "endedUtc" to Instant.now().toString(),
            "status" to response.statusCode(), "headers" to response.headers().map(),
            "bodyBytes" to response.body().size, "bodySha256" to sha256(response.body())))
        return response
    }

    private fun assertPublic(response: HttpResponse<ByteArray>, literal: String, etag: String) {
        assertEquals(200, response.statusCode())
        assertArrayEquals(literal.toByteArray(UTF_8), response.body(), "Independent literal fixes provider-owned rows, order, dates, lapse and privacy.")
        assertEquals(etag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
        val body = String(response.body(), UTF_8)
        for (private in listOf(AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.verificationToken,
            AfdianDurableHintOracle.creator, AfdianDurableHintOracle.baselineEvent, AfdianDurableHintOracle.targetEvent,
            "PRIVATE_", "CALLBACK_", "PROFILE_NAME_MUST_NOT_WIN", "rawPayload", "mappingDeclaration", "verification",
            "recognitionVersion", "catalogVersion", "attemptCount", "writerEpoch", "runId", "receipt")) {
            assertFalse(body.contains(private), "Public API disclosed private ingress/provider/journal data.")
        }
    }

    private fun assertNotModified(response: HttpResponse<ByteArray>, etag: String) {
        assertEquals(304, response.statusCode())
        assertEquals(0, response.body().size)
        assertEquals(etag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
    }

    private fun assertScope(body: JsonNode) {
        assertTrue(body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", body.get("authorization").stringValue())
        assertFalse(body.get("cloudDurabilityProven").booleanValue())
        assertFalse(body.get("paidWorkAuthorized").booleanValue())
    }

    private fun base(context: ConfigurableApplicationContext): URI =
        URI("http://127.0.0.1:${checkNotNull((context as ServletWebServerApplicationContext).webServer).port}")
    private fun client(): HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).proxy(noProxy).build()
    private fun sha256(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun write(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)

    companion object {
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private const val targetIdentity = """{"platform":"afdian","eventId":"synthetic-order-338-durable-02","rawPayloadSha256":"c7455e0090c6dca893491315b4ec51da045caca8748490323808ebe8728aca9f"}"""
        private val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
    }
}
