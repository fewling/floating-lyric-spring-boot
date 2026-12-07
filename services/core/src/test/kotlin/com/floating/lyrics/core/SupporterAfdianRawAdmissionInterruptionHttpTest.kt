package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.AfdianProducerInterruptionProcess
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalAfdianRawAdmissionGateProxy
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterHintIdentity
import com.floating.lyrics.core.supporters.SupporterIngressRecord
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterVerificationState
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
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

/** Forced original Spring producer interruption after raw commit; not a database/power-loss/cloud crash claim. */
@Tag("local-dynamodb")
class SupporterAfdianRawAdmissionInterruptionHttpTest {
    @Test
    fun `a forced producer interruption after committed raw ingress recovers the original hint without inventing a verification claim`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        val identity = SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, AfdianDurableHintOracle.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // DDL only. No target, verification reservation or projection is seeded.
            val evidence = Files.createDirectory(database.artifacts.resolve("ri"))
            Files.writeString(evidence.resolve("target-callback.json"), AfdianDurableHintOracle.targetCallback, UTF_8, CREATE_NEW)
            assertEquals(identity.rawPayloadSha256, sha256(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)))
            AfdianDurableHintProviderFixture(Files.createDirectory(evidence.resolve("v"))).use { provider ->
                val direct = LocalSupporterDynamoClient.connect(database.endpoint)
                DynamoSupporterStore(direct, settings).use { store ->
                    val journal = store.verificationJournal()
                    val recovery = DynamoSupporterRecoveryJournal(direct, settings)
                    store.initializeSynthetic(writerEpoch = 1)
                    client().use { http ->
                        // Establish a nonempty last-good wall through genuine authenticated ingress and existing R1.
                        val baselineApp = provider.invocation("baseline-real-application-start", 0) { open(database.endpoint, provider.endpoint) }
                        try {
                            val endpoint = base(baselineApp)
                            assertEquals(0, json.readTree(get(http, endpoint, evidence, "e0").body()).get("items").size())
                            val admitted = provider.invocation("baseline-authenticated-http", 3) {
                                exchange(http, endpoint, postRequest(endpoint, AfdianDurableHintOracle.baselineCallback), evidence, "b0")
                            }
                            assertEquals(200, admitted.statusCode())
                            assertEquals(0, admitted.body().size)
                            val received = checkNotNull(store.receipt(baselineKey))
                            assertEquals(SupporterReceiptState.RECEIVED, received.state)
                            assertEquals(AfdianDurableHintOracle.baselineDigest, received.rawPayloadSha256)
                            assertNull(received.recognitionVersion)
                            assertNull(received.catalogVersion)
                            val baselineR1 = provider.invocation("baseline-existing-r1", 0) {
                                AfdianDurableHintCliProcess.recover(evidence, "br", database.endpoint, AfdianDurableHintOracle.namespace, baselineKey.eventId)
                            }
                            assertCli(baselineR1)
                            assertEquals("APPLIED", baselineR1.body.get("recovery").get("state").stringValue())
                            assertEquals(1L, baselineR1.body.get("recovery").get("attemptCount").longValue())
                            assertPublic(get(http, endpoint, evidence, "b1"), AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            assertNotModified(get(http, endpoint, evidence, "b2", AfdianDurableHintOracle.baselineEtag), AfdianDurableHintOracle.baselineEtag)
                        } finally {
                            baselineApp.close()
                            write(evidence.resolve("baseline-application-stop.json"), mapOf("contextId" to baselineApp.id,
                                "contextActive" to baselineApp.isActive, "observedUtc" to Instant.now().toString()))
                            assertFalse(baselineApp.isActive)
                        }
                        val baselineReceipt = checkNotNull(store.receipt(baselineKey))
                        assertEquals(SupporterReceiptState.APPLIED, baselineReceipt.state)
                        assertNull(store.ingress(key))
                        assertNull(journal.read(identity), "The interrupted target must not inherit a fabricated zero-attempt journal.")

                        val gate = LocalAfdianRawAdmissionGateProxy(database.endpoint, inboxTable, catalogTable,
                            AfdianDurableHintOracle.namespace, Files.createDirectory(evidence.resolve("g")).toRealPath())
                        val gateEndpoint = gate.endpoint
                        gate.use {
                            provider.invocation("actual-owned-producer-interruption-no-provider", 0) {
                                AfdianProducerInterruptionProcess.start(evidence, "p", gate.endpoint, provider.endpoint).use { producer ->
                                    gate.bindProducer(producer)
                                    producer.awaitReady()
                                    assertTrue(producer.isAlive)
                                    assertPublic(get(http, producer.endpoint, evidence, "p0"),
                                        AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                                    val request = postRequest(producer.endpoint, AfdianDurableHintOracle.targetCallback)
                                    val began = Instant.now()
                                    val pendingHttp = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
                                    gate.awaitCommitted()
                                    assertFalse(pendingHttp.isDone, "The genuine HTTP admission must still be awaiting persistence confirmation when its raw commit is observed.")
                                    val held = gate.snapshot("before-kill")
                                    assertGate(held)
                                    assertFalse(held.gatesReleased)
                                    assertTrue(producer.isAlive)
                                    val death = producer.terminateDeliberately()
                                    assertDeath(death, "DELIBERATE_OWNED_PRODUCER_INTERRUPTION", forced = true)
                                    gate.releaseAfterConfirmedDeath()
                                    captureInterruptedHttp(pendingHttp, request, began, evidence)
                                    gate.awaitIdle()
                                    gate.assertHealthy()
                                    val stopped = gate.snapshot("after-kill")
                                    assertGate(stopped)
                                    assertTrue(stopped.gatesReleased)
                                    fun event(kind: String) = stopped.events.single { it.kind == kind }
                                    assertTrue(event("raw-upstream-complete").sequence < event("raw-ack-held").sequence)
                                    assertTrue(event("raw-ack-held").sequence < event("parent-observed-raw-commit").sequence)
                                    assertTrue(event("parent-observed-raw-commit").sequence < event("original-producer-death-confirmed").sequence)
                                    assertTrue(event("original-producer-death-confirmed").sequence < event("gates-released-after-death").sequence)
                                    assertTrue(event("gates-released-after-death").sequence < event("held-raw-socket-closed").sequence)
                                    for (readback in stopped.events.filter { it.kind == "held-readback-socket-closed" }) {
                                        assertTrue(event("gates-released-after-death").sequence < readback.sequence)
                                    }
                                }
                            }
                        }
                        assertPortRefused(gateEndpoint, evidence.resolve("gate-port-closed.json"))
                        assertEquals(3, provider.requestCount(), "Only the three baseline requests are allowed; the interrupted target may not contact the provider at all.")

                        // Typed normal-endpoint readback plus the actual operator prove raw persistence and NO claim.
                        val raw = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, store.ingress(key))
                        assertEquals(identity, raw.hint.identity)
                        assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), raw.hint.rawPayloadBytes())
                        assertEquals(identity.rawPayloadSha256, sha256(raw.hint.rawPayloadBytes()))
                        Files.write(evidence.resolve("raw-after-kill.bin"), raw.hint.rawPayloadBytes(), CREATE_NEW)
                        assertNull(store.receipt(key))
                        assertNull(journal.read(identity), "There is no admitted verification journal, not an invented PENDING/count0 run.")
                        val inspection = provider.invocation("inspect-interrupted-raw-no-provider", 0) {
                            AfdianDurableHintCliProcess.inspect(evidence, "i0", database.endpoint, AfdianDurableHintOracle.namespace, key.eventId)
                        }
                        assertCli(inspection)
                        assertIdentity(inspection.body.get("event"), identity)
                        assertEquals("AFDIAN_VERIFICATION_LOCAL", inspection.body.get("outcome").stringValue())
                        assertEquals("UNVERIFIED", inspection.body.get("ingressState").stringValue())
                        assertTrue(inspection.body.get("mappedReceipt").isNull)
                        assertTrue(inspection.body.get("verification").isNull)
                        assertEquals(baselineReceipt, store.receipt(baselineKey))

                        provider.restore()
                        AfdianProducerInterruptionProcess.start(evidence, "s", database.endpoint, provider.endpoint).use { fresh ->
                            provider.invocation("fresh-real-application-start-no-provider", 0) { fresh.awaitReady() }
                            assertPublic(get(http, fresh.endpoint, evidence, "s0"),
                                AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            assertNotModified(get(http, fresh.endpoint, evidence, "s1", AfdianDurableHintOracle.baselineEtag),
                                AfdianDurableHintOracle.baselineEtag)
                            val appliedResults = processPass(evidence, "r", database.endpoint, provider, expectedProviderRequests = 3)
                            assertEquals(1, appliedResults.size)
                            val applied = appliedResults.single()
                            assertIdentity(applied, identity)
                            assertTrue(applied.get("originalIngressValidated").booleanValue())
                            assertEquals("APPLIED", applied.get("outcome").stringValue())
                            assertEquals("VERIFIED", applied.get("verification").get("state").stringValue())
                            assertEquals(1L, applied.get("verification").get("attemptCount").longValue())
                            assertEquals("APPLIED", applied.get("recovery").get("state").stringValue())
                            assertEquals(1L, applied.get("recovery").get("attemptCount").longValue())
                            val published = checkNotNull(store.receipt(key))
                            assertEquals(SupporterReceiptState.APPLIED, published.state)
                            assertEquals(identity.rawPayloadSha256, published.rawPayloadSha256)
                            assertEquals(1L, published.recognitionVersion)
                            assertEquals(2L, published.catalogVersion)
                            val verified = checkNotNull(journal.read(identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                            assertEquals(1L, verified.attemptCount)
                            assertEquals(2L, verified.revision)
                            assertNull(verified.previousAttemptId)
                            assertNull(verified.backoffAtEpochMillis)
                            assertNull(verified.nextAttemptAtEpochMillis)
                            val appliedR1 = checkNotNull(recovery.read(published))
                            assertEquals(SupporterRecoveryState.APPLIED, appliedR1.state)
                            assertEquals(1L, appliedR1.attemptCount)
                            assertEquals(baselineReceipt, store.receipt(baselineKey))
                            assertPublic(get(http, fresh.endpoint, evidence, "a0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                            assertNotModified(get(http, fresh.endpoint, evidence, "a1", AfdianDurableHintOracle.finalEtag), AfdianDurableHintOracle.finalEtag)
                            assertTrue(processPass(evidence, "n", database.endpoint, provider, expectedProviderRequests = 0).isEmpty())
                            assertEquals(published, store.receipt(key))
                            assertEquals(verified, journal.read(identity))
                            assertEquals(appliedR1, recovery.read(published))
                            assertEquals(baselineReceipt, store.receipt(baselineKey))
                            assertPublic(get(http, fresh.endpoint, evidence, "n0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                            assertNotModified(get(http, fresh.endpoint, evidence, "n1", AfdianDurableHintOracle.finalEtag), AfdianDurableHintOracle.finalEtag)
                            val ordinary = provider.invocation("fresh-real-application-normal-stdin-close", 0) { fresh.stopNormally() }
                            assertDeath(ordinary, "NORMAL_STDIN_SHUTDOWN", forced = false)
                        }
                        provider.assertHealthy()
                        assertEquals(6, provider.requestCount(), "Only baseline3 and the fresh ordinary exact/latest/sponsor verification3 are permitted.")
                    }
                }
            }
        }
    }

    private fun processPass(directory: Path, label: String, endpoint: URI, provider: AfdianDurableHintProviderFixture,
        expectedProviderRequests: Int): List<JsonNode> {
        val before = provider.requestCount()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val results = mutableListOf<JsonNode>()
        val credentials = AfdianDurableHintCliProcess.Credentials(provider.endpoint, AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken)
        repeat(4) { page ->
            val run = "$label${page + 1}"
            val result = provider.invocation("$label-bounded-worker-${page + 1}") {
                AfdianDurableHintCliProcess.process(directory, run, endpoint, AfdianDurableHintOracle.namespace, cursor, credentials)
            }
            assertCli(result)
            val body = result.body
            assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", body.get("outcome").stringValue())
            assertEquals("afdian", body.get("platform").stringValue())
            assertEquals(1, body.get("queryCount").intValue())
            assertTrue(body.get("evaluatedCount").intValue() in 0..1)
            assertTrue(body.get("results").isArray)
            assertEquals(body.get("results").size(), body.get("returnedCount").intValue())
            assertFalse(body.get("absenceProvesRollback").booleanValue())
            for (item in body.get("results")) results.add(item)
            val continuation = body.get("continuation")
            assertEquals(continuation.isNull, body.get("endOfPass").booleanValue())
            if (continuation.isNull) {
                assertEquals(expectedProviderRequests, Math.subtractExact(provider.requestCount(), before))
                return results
            }
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Use each actual returned cursor, including filtered empty pages; do not manually select the target.")
        }
        error("The finite two-event fixture did not finish its ordinary bounded pass.")
    }

    private fun captureInterruptedHttp(future: CompletableFuture<HttpResponse<ByteArray>>, request: HttpRequest,
        began: Instant, directory: Path) {
        try {
            val response = future.get(10, SECONDS)
            Files.write(directory.resolve("interrupted-http-body.bin"), response.body(), CREATE_NEW)
            write(directory.resolve("interrupted-http.json"), mapOf("startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(),
                "method" to request.method(), "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}",
                "queryRecorded" to false, "status" to response.statusCode(), "bodyBytes" to response.body().size,
                "bodySha256" to sha256(response.body()), "headers" to response.headers().map(), "completion" to "ACTUAL_HTTP_RESPONSE"))
            assertEquals(503, response.statusCode(), "Only an observed unsuccessful normal admission response is acceptable; never HTTP200.")
            assertEquals(0, response.body().size)
        } catch (failure: ExecutionException) {
            val cause = checkNotNull(failure.cause)
            assertTrue(cause is IOException && cause !is HttpTimeoutException,
                "A timed-out/cancelled/malformed fixture is not actual producer-connection interruption: ${cause.javaClass.simpleName}")
            write(directory.resolve("interrupted-http.json"), mapOf("startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(),
                "method" to request.method(), "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}",
                "queryRecorded" to false, "completion" to "ACTUAL_CLIENT_IO_EXCEPTION_AFTER_ORIGINAL_PRODUCER_DEATH",
                "exceptionClass" to cause.javaClass.name, "successfulHttpResponseObserved" to false))
        }
    }

    private fun assertGate(value: LocalAfdianRawAdmissionGateProxy.Snapshot) {
        assertEquals(1, value.observedRawAdmissions)
        assertEquals(1, value.forwardedRawAdmissions)
        assertEquals(1, value.committedRawAdmissions)
        assertEquals(1, value.withheldAcknowledgements)
        assertEquals(0, value.rawAdmissionDownstreamBytes)
        assertTrue(value.heldReadbacks in 0..1, "Whether the unchanged SDK reaches its postcommit readback is an actual observation, not a fabricated requirement.")
        assertEquals(0, value.heldReadbackDownstreamBytes)
        assertEquals(0, value.verificationTransactions)
        assertEquals(0, value.unexpectedMutations)
        assertEquals(value.forwardedOrdinaryRequests, value.successfulOrdinaryResponses)
        val request = json.readTree(Files.readAllBytes(checkNotNull(value.rawRequestBody)))
        assertEquals(inboxTable, request.get("TableName").stringValue())
        assertEquals("supporter-authenticated-hint-v1", request.get("Item").get("kind").get("S").stringValue())
        assertEquals("UNVERIFIED", request.get("Item").get("receiptState").get("S").stringValue())
        val wirePath = checkNotNull(value.rawUpstreamResponse)
        val wire = Files.readAllBytes(wirePath)
        assertTrue(Regex("HTTP/1\\.[01] 200(?: |\\r)").containsMatchIn(String(wire, ISO_8859_1)))
        val receipt = json.readTree(Files.readAllBytes(wirePath.resolveSibling(wirePath.fileName.toString().removeSuffix(".bin") + ".json")))
        assertEquals(200, receipt.get("status").intValue())
        assertTrue(receipt.get("completedFraming").booleanValue())
        assertEquals(sha256(wire), receipt.get("wire").get("sha256").stringValue())
    }

    private fun assertDeath(value: JsonNode, mode: String, forced: Boolean) {
        assertEquals(mode, value.get("requestedMode").stringValue())
        assertEquals(mode, value.get("mode").stringValue())
        assertTrue(value.get("readyObserved").booleanValue())
        assertTrue(value.get("wasAliveAtTerminationRequest").booleanValue())
        assertEquals(forced, value.get("forcedTerminationRequested").booleanValue())
        assertEquals(!forced, value.get("stdinStopSent").booleanValue())
        assertFalse(value.get("processAlive").booleanValue())
        assertFalse(value.get("stdoutReaderAlive").booleanValue())
        assertFalse(value.get("readerFailed").booleanValue())
        assertTrue(value.get("httpPortRefused").booleanValue())
        assertFalse(value.has("lifecycleFailureClass"))
        if (forced) assertTrue(value.get("exitCode").intValue() != 0) else assertEquals(0, value.get("exitCode").intValue())
    }

    private fun assertCli(value: AfdianDurableHintCliProcess.Result) {
        assertEquals(0, value.exit, value.stdout + value.stderr)
        assertScope(value.body)
        val process = json.readTree(Files.readAllBytes(value.artifacts.resolve("process-receipt.json")))
        assertEquals(0, process.get("exitCode").intValue())
        assertFalse(process.get("forcedStop").booleanValue())
        assertFalse(process.get("processAlive").booleanValue())
    }

    private fun assertIdentity(value: JsonNode, identity: SupporterHintIdentity) {
        assertEquals("afdian", value.get("platform").stringValue())
        assertEquals(identity.key.eventId, value.get("eventId").stringValue())
        assertEquals(identity.rawPayloadSha256, value.get("rawPayloadSha256").stringValue())
    }

    private fun assertPortRefused(endpoint: URI, path: Path) {
        var refused = false
        try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", endpoint.port), 3000) } }
        catch (_: ConnectException) { refused = true }
        write(path, mapOf("endpoint" to endpoint.toString(), "connectionRefused" to refused,
            "observationBudgetMillis" to 3000, "observedUtc" to Instant.now().toString()))
        assertTrue(refused)
    }

    private fun open(endpoint: URI, provider: URI): ConfigurableApplicationContext = SpringApplicationBuilder(CoreApplication::class.java).run(
        "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
        "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=$inboxTable",
        "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=${AfdianDurableHintOracle.namespace}",
        "--local.supporters-kofi.enabled=false", "--local.supporters-afdian.enabled=true",
        "--local.supporters-afdian.verification-token=${AfdianDurableHintOracle.verificationToken}",
        "--local.supporters-afdian.creator-user-id=${AfdianDurableHintOracle.creator}",
        "--local.supporters-afdian.api-token=${AfdianDurableHintOracle.apiToken}", "--local.supporters-afdian.provider-endpoint=$provider")

    private fun postRequest(endpoint: URI, callback: String): HttpRequest = HttpRequest.newBuilder(
        endpoint.resolve("/internal/local/supporters/afdian?token=${AfdianDurableHintOracle.verificationToken}"))
        .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
        .POST(HttpRequest.BodyPublishers.ofByteArray(callback.toByteArray(UTF_8))).build()

    private fun get(http: HttpClient, endpoint: URI, directory: Path, label: String, etag: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(endpoint.resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache")
        if (etag != null) request.header("If-None-Match", etag)
        return exchange(http, endpoint, request.GET().build(), directory, label)
    }

    private fun exchange(http: HttpClient, endpoint: URI, request: HttpRequest, directory: Path, label: String): HttpResponse<ByteArray> {
        val began = Instant.now()
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(directory.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        write(directory.resolve("$label-http.json"), mapOf("method" to request.method(),
            "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}", "queryRecorded" to false,
            "clientJvmPid" to ProcessHandle.current().pid(), "serverPort" to endpoint.port,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(), "status" to response.statusCode(),
            "headers" to response.headers().map(), "bodyBytes" to response.body().size, "bodySha256" to sha256(response.body())))
        return response
    }

    private fun assertPublic(response: HttpResponse<ByteArray>, literal: String, etag: String) {
        assertEquals(200, response.statusCode())
        assertArrayEquals(literal.toByteArray(UTF_8), response.body(), "Independent existing literals fix rows/order/dates/lapse/privacy.")
        assertHeaders(response, etag)
        val body = String(response.body(), UTF_8)
        for (private in listOf(AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.verificationToken,
            AfdianDurableHintOracle.creator, AfdianDurableHintOracle.baselineEvent, AfdianDurableHintOracle.targetEvent,
            "PRIVATE_", "CALLBACK_", "PROFILE_NAME_MUST_NOT_WIN", "rawPayload", "mappingDeclaration", "verification",
            "recognitionVersion", "catalogVersion", "attemptCount", "writerEpoch", "runId", "receipt")) {
            assertFalse(body.contains(private), "Public wall disclosed private ingress/provider/journal input.")
        }
    }

    private fun assertNotModified(response: HttpResponse<ByteArray>, etag: String) {
        assertEquals(304, response.statusCode())
        assertEquals(0, response.body().size)
        assertHeaders(response, etag)
    }

    private fun assertHeaders(response: HttpResponse<ByteArray>, etag: String) {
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
        private val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }
    }
}
