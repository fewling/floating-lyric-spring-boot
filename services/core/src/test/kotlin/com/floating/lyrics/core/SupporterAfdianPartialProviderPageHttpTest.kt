package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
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
import com.floating.lyrics.core.supporters.SupporterVerificationReason
import com.floating.lyrics.core.supporters.SupporterVerificationSnapshot
import com.floating.lyrics.core.supporters.SupporterVerificationState
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.ISO_8859_1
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
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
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

/** A matching first page cannot map a hint when the required second page is unavailable. */
@Tag("local-dynamodb")
class SupporterAfdianPartialProviderPageHttpTest {
    @Test
    fun `incomplete matching sponsor page preserves original backoff and last good wall until bounded complete page recovery`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        val identity = SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, AfdianDurableHintOracle.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Fixture DDL only; all business rows come through authenticated HTTP and existing R1.
            val evidence = Files.createDirectory(database.artifacts.resolve("pp"))
            Files.writeString(evidence.resolve("target-callback.json"), AfdianDurableHintOracle.targetCallback, UTF_8, CREATE_NEW)
            assertEquals(identity.rawPayloadSha256, sha256(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)))
            val providerDirectory = Files.createDirectory(evidence.resolve("v"))
            AfdianDurableHintProviderFixture(providerDirectory,
                AfdianDurableHintProviderFixture.TargetFailure.INCOMPLETE_SPONSOR_PAGE, maxAcceptedRequests = 10).use { provider ->
                val direct = LocalSupporterDynamoClient.connect(database.endpoint)
                DynamoSupporterStore(direct, settings).use { store ->
                    val journal = store.verificationJournal()
                    val recovery = DynamoSupporterRecoveryJournal(direct, settings)
                    val context = provider.invocation("configured-real-http-application-start", 0) { open(database.endpoint, provider.endpoint) }
                    try {
                        store.initializeSynthetic(writerEpoch = 1)
                        assertNull(store.receipt(baselineKey))
                        assertNull(store.ingress(key))
                        assertNull(store.receipt(key))
                        assertNull(journal.read(identity))
                        client().use { http ->
                            val empty = get(http, context, evidence, "e0")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, json.readTree(empty.body()).get("items").size())
                            val baselineHttp = provider.invocation("baseline-authenticated-signed-provider-http", 3) {
                                post(http, context, evidence, "b0", AfdianDurableHintOracle.baselineCallback)
                            }
                            assertEquals(200, baselineHttp.statusCode(), "The independent nonempty baseline must be established before the negative case.")
                            assertEquals(0, baselineHttp.body().size)
                            val baselineReceived = checkNotNull(store.receipt(baselineKey))
                            assertEquals(SupporterReceiptState.RECEIVED, baselineReceived.state)
                            assertEquals(AfdianDurableHintOracle.baselineDigest, baselineReceived.rawPayloadSha256)
                            assertNull(baselineReceived.recognitionVersion)
                            assertNull(baselineReceived.catalogVersion)
                            assertArrayEquals(empty.body(), get(http, context, evidence, "b1").body())
                            val baselineR1 = provider.invocation("baseline-existing-r1", 0) {
                                AfdianDurableHintCliProcess.recover(evidence, "br", database.endpoint, AfdianDurableHintOracle.namespace, baselineKey.eventId)
                            }
                            assertNaturalExit(baselineR1, 0)
                            assertEquals("RECOVERY_LOCAL", baselineR1.body.get("outcome").stringValue())
                            assertEquals("APPLIED", baselineR1.body.get("recovery").get("state").stringValue())
                            assertEquals(1L, baselineR1.body.get("recovery").get("attemptCount").longValue())
                            val baselineReceipt = checkNotNull(store.receipt(baselineKey))
                            assertEquals(baselineReceived.copy(state = SupporterReceiptState.APPLIED,
                                recognitionVersion = 1, catalogVersion = 1), baselineReceipt)
                            val baselineRecovery = checkNotNull(recovery.read(baselineReceipt))
                            assertEquals(SupporterRecoveryState.APPLIED, baselineRecovery.state)
                            assertEquals(1L, baselineRecovery.attemptCount)
                            assertPublic(get(http, context, evidence, "b2"), AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            assertNotModified(get(http, context, evidence, "b3", AfdianDurableHintOracle.baselineEtag), AfdianDurableHintOracle.baselineEtag)
                            assertEquals(0, provider.incompletePageCount())

                            // The exact order, latest paid-order page and matching first sponsor page succeed; required sponsor page2 fails503.
                            val unavailable = provider.invocation("target-exact200-latest200-sponsor-page1-200-page2-503-admission503", 4) {
                                post(http, context, evidence, "u0", AfdianDurableHintOracle.targetCallback)
                            }
                            assertEquals(503, unavailable.statusCode(), "A matching sponsor in an incomplete provider page must not grant mapped recognition.")
                            assertEquals(0, unavailable.body().size)
                            waitForPartialEvidence(provider, evidence)
                            provider.assertHealthy()
                            assertEquals(7, provider.requestCount())
                            assertArrayEquals(AfdianDurableHintOracle.targetOrder.toByteArray(UTF_8),
                                retainedResponse(providerDirectory, 4, "/api/open/query-order"))
                            assertArrayEquals(AfdianDurableHintOracle.targetOrder.toByteArray(UTF_8),
                                retainedResponse(providerDirectory, 5, "/api/open/query-order"),
                                "The newest-first paid-order page must retain the independent single-order oracle.")
                            val partialBytes = retainedResponse(providerDirectory, 6, "/api/open/query-sponsor")
                            val partial = json.readTree(partialBytes)
                            assertEquals(200, partial.get("ec").intValue())
                            val partialData = partial.get("data")
                            assertEquals(2L, partialData.get("total_page").decimalValue().longValueExact())
                            assertEquals(21L, partialData.get("total_count").decimalValue().longValueExact())
                            assertEquals(20, partialData.get("list").size())
                            assertEquals(json.readTree(AfdianDurableHintOracle.targetSponsor).get("data").get("list").get(0), partialData.get("list").get(0),
                                "The first full page must retain the exact otherwise-valid matching sponsor despite its required next page.")
                            assertEquals(20, partialData.get("list").toList().map { it.get("user").get("user_id").stringValue() }.toSet().size)
                            val partialEvidence = json.readTree(Files.readAllBytes(providerDirectory.resolve("6-partial-page.json")))
                            assertEquals("/api/open/query-sponsor", partialEvidence.get("target").stringValue())
                            assertEquals(200, partialEvidence.get("httpStatus").intValue())
                            assertEquals(2, partialEvidence.get("actualTotalPage").intValue())
                            assertEquals(21, partialEvidence.get("actualTotalCount").intValue())
                            assertEquals(20, partialEvidence.get("actualListSize").intValue())
                            assertEquals(sha256(partialBytes), partialEvidence.get("responseBodySha256").stringValue())
                            assertTrue(partialEvidence.get("synthetic").booleanValue())
                            assertArrayEquals("{\"ec\":503,\"em\":\"PRIVATE_PROVIDER_SECOND_PAGE_UNAVAILABLE\"}".toByteArray(UTF_8),
                                retainedResponse(providerDirectory, 7, "/api/open/query-sponsor", 503))
                            val failedPage = json.readTree(Files.readAllBytes(providerDirectory.resolve("7-unavailable-page.json")))
                            assertEquals("/api/open/query-sponsor", failedPage.get("target").stringValue())
                            assertEquals(503, failedPage.get("httpStatus").intValue())
                            assertEquals(2, failedPage.get("requestedPage").intValue())
                            assertTrue(failedPage.get("synthetic").booleanValue())

                            val original = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, store.ingress(key))
                            assertEquals(identity, original.hint.identity)
                            assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), original.hint.rawPayloadBytes())
                            assertEquals(identity.rawPayloadSha256, sha256(original.hint.rawPayloadBytes()))
                            Files.write(evidence.resolve("raw-after-incomplete-page.bin"), original.hint.rawPayloadBytes(), CREATE_NEW)
                            assertNull(store.receipt(key))
                            val backoff = checkNotNull(journal.read(identity))
                            assertEquals(SupporterVerificationState.BACKOFF, backoff.state)
                            assertEquals(SupporterVerificationReason.PROVIDER_UNAVAILABLE, backoff.reasonCode)
                            assertEquals(1L, backoff.attemptCount)
                            assertEquals(2L, backoff.revision)
                            assertEquals(5000L, Math.subtractExact(checkNotNull(backoff.nextAttemptAtEpochMillis), checkNotNull(backoff.backoffAtEpochMillis)))
                            assertNull(backoff.mappingDeclarationSha256)
                            val beforeInspection = inspect(evidence, "i0", database.endpoint, provider, identity)
                            assertEquals("UNVERIFIED", beforeInspection.get("ingressState").stringValue())
                            assertTrue(beforeInspection.get("mappedReceipt").isNull)
                            assertVerification(beforeInspection.get("verification"), backoff)
                            assertEquals(backoff, journal.read(identity), "Inspection must not consume, reset or refund the stored run, attempt or due time.")
                            assertEquals(baselineReceipt, store.receipt(baselineKey))
                            assertEquals(baselineRecovery, recovery.read(baselineReceipt))
                            assertPublic(get(http, context, evidence, "u1"), AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            assertNotModified(get(http, context, evidence, "u2", AfdianDurableHintOracle.baselineEtag), AfdianDurableHintOracle.baselineEtag)
                            write(evidence.resolve("incomplete-page-rejection.json"), mapOf("synthetic" to true,
                                "actualAdmissionStatus" to unavailable.statusCode(), "actualProviderRequests" to provider.requestCount(),
                                "actualIncompletePages" to provider.incompletePageCount(), "actualFailedSponsorPages" to provider.failedSponsorPageCount(),
                                "actualPartialResponseBodySha256" to sha256(partialBytes),
                                "actualVerificationRunId" to backoff.runId, "actualVerificationAttemptId" to backoff.attemptId,
                                "actualVerificationAttemptCount" to backoff.attemptCount, "actualVerificationRevision" to backoff.revision,
                                "actualNextAttemptAtEpochMillis" to backoff.nextAttemptAtEpochMillis,
                                "qualification" to "LOCAL_MATCHING_SPONSOR_PAGE1_200_REQUIRED_PAGE2_503_NO_PARTIAL_MAPPING_OR_PUBLICATION"))

                            provider.restore() // Response restoration only: no clock override, journal seed/reset or HTTP readmission.
                            assertEquals(backoff, journal.read(identity))
                            waitUntilDue(checkNotNull(backoff.nextAttemptAtEpochMillis), evidence)
                            val appliedResults = processPass(evidence, "r", database.endpoint, provider, expectedProviderRequests = 3)
                            assertEquals(1, appliedResults.size)
                            val applied = appliedResults.single()
                            assertIdentity(applied, identity)
                            assertTrue(applied.get("originalIngressValidated").booleanValue())
                            assertEquals("APPLIED", applied.get("outcome").stringValue())
                            assertEquals("VERIFIED", applied.get("verification").get("state").stringValue())
                            assertEquals(2L, applied.get("verification").get("attemptCount").longValue())
                            assertEquals(backoff.runId, applied.get("verification").get("runId").stringValue())
                            assertEquals("APPLIED", applied.get("recovery").get("state").stringValue())
                            assertEquals(1L, applied.get("recovery").get("attemptCount").longValue())
                            val published = checkNotNull(store.receipt(key))
                            assertEquals(SupporterReceiptState.APPLIED, published.state)
                            assertEquals(identity.rawPayloadSha256, published.rawPayloadSha256)
                            assertEquals(1L, published.recognitionVersion)
                            assertEquals(2L, published.catalogVersion)
                            val verified = checkNotNull(journal.read(identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                            assertEquals(2L, verified.attemptCount)
                            assertEquals(4L, verified.revision)
                            assertEquals(backoff.runId, verified.runId)
                            assertEquals(backoff.attemptId, verified.previousAttemptId)
                            assertNotEquals(backoff.attemptId, verified.attemptId)
                            val appliedR1 = checkNotNull(recovery.read(published))
                            assertEquals(SupporterRecoveryState.APPLIED, appliedR1.state)
                            assertEquals(1L, appliedR1.attemptCount)
                            assertEquals(baselineReceipt, store.receipt(baselineKey))
                            assertEquals(baselineRecovery, recovery.read(baselineReceipt))
                            assertPublic(get(http, context, evidence, "a0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                            assertNotModified(get(http, context, evidence, "a1", AfdianDurableHintOracle.finalEtag), AfdianDurableHintOracle.finalEtag)
                            val finalInspection = inspect(evidence, "i1", database.endpoint, provider, identity)
                            assertEquals("APPLIED", finalInspection.get("ingressState").stringValue())
                            assertEquals("APPLIED", finalInspection.get("mappedReceipt").get("state").stringValue())
                            assertVerification(finalInspection.get("verification"), verified)
                            assertTrue(processPass(evidence, "n", database.endpoint, provider, expectedProviderRequests = 0).isEmpty())
                            assertEquals(published, store.receipt(key), "A later bounded pass must not republish the target.")
                            assertEquals(verified, journal.read(identity))
                            assertEquals(appliedR1, recovery.read(published))
                            assertEquals(baselineReceipt, store.receipt(baselineKey))
                            assertEquals(baselineRecovery, recovery.read(baselineReceipt))
                            assertPublic(get(http, context, evidence, "n0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                            assertNotModified(get(http, context, evidence, "n1", AfdianDurableHintOracle.finalEtag), AfdianDurableHintOracle.finalEtag)
                            provider.assertHealthy()
                            assertEquals(1, provider.incompletePageCount(), "Restoration and later passes must not emit another incomplete page.")
                            assertEquals(1, provider.failedSponsorPageCount(), "Only the original required second page may fail.")
                            assertEquals(0, provider.completeSponsorPageCount())
                            assertEquals(10, provider.requestCount(), "Only baseline3, incomplete-page exact/latest/sponsor verification4 and configured retry3 are allowed.")
                        }
                    } finally {
                        try { context.close() }
                        finally {
                            write(evidence.resolve("application-stop.json"), mapOf("contextId" to context.id, "contextActive" to context.isActive,
                                "ownerJvmPid" to ProcessHandle.current().pid(), "endedUtc" to Instant.now().toString()))
                            check(!context.isActive)
                        }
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
        repeat(4) { page ->
            val result = provider.invocation("$label-configured-worker-${page + 1}") {
                AfdianDurableHintCliProcess.process(directory, "$label${page + 1}", endpoint,
                    AfdianDurableHintOracle.namespace, cursor, credentials(provider))
            }
            assertNaturalExit(result, 0)
            val body = result.body
            assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", body.get("outcome").stringValue())
            assertEquals("afdian", body.get("platform").stringValue())
            assertEquals(1, body.get("queryCount").intValue())
            assertTrue(body.get("evaluatedCount").intValue() in 0..1)
            assertTrue(body.get("results").isArray)
            assertEquals(body.get("results").size(), body.get("returnedCount").intValue())
            assertFalse(body.get("absenceProvesRollback").booleanValue())
            for (candidate in body.get("results")) results.add(candidate)
            val continuation = body.get("continuation")
            assertEquals(continuation.isNull, body.get("endOfPass").booleanValue())
            if (continuation.isNull) {
                assertEquals(expectedProviderRequests, Math.subtractExact(provider.requestCount(), before))
                return results
            }
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Follow actual worker discovery continuations, including empty pages; never select the target manually.")
        }
        error("The two-event fixture did not finish its ordinary bounded pass.")
    }

    private fun inspect(directory: Path, label: String, endpoint: URI, provider: AfdianDurableHintProviderFixture,
        identity: SupporterHintIdentity): JsonNode {
        val result = provider.invocation("inspect-$label-no-provider", 0) {
            AfdianDurableHintCliProcess.inspect(directory, label, endpoint, AfdianDurableHintOracle.namespace, identity.key.eventId)
        }
        assertNaturalExit(result, 0)
        assertEquals("AFDIAN_VERIFICATION_LOCAL", result.body.get("outcome").stringValue())
        assertIdentity(result.body.get("event"), identity)
        assertFalse(result.body.get("absenceProvesRollback").booleanValue())
        return result.body
    }

    private fun assertVerification(value: JsonNode, expected: SupporterVerificationSnapshot) {
        assertEquals(expected.state.name, value.get("state").stringValue())
        assertEquals(expected.attemptCount, value.get("attemptCount").longValue())
        assertEquals(expected.revision, value.get("revision").longValue())
        assertEquals(expected.runId, value.get("runId").stringValue())
        assertEquals(expected.attemptId, value.get("attemptId").stringValue())
        if (expected.reasonCode == null) assertTrue(value.get("reasonCode").isNull)
        else assertEquals(checkNotNull(expected.reasonCode).name, value.get("reasonCode").stringValue())
        if (expected.backoffAtEpochMillis == null) assertTrue(value.get("backoffAtEpochMillis").isNull)
        else assertEquals(checkNotNull(expected.backoffAtEpochMillis), value.get("backoffAtEpochMillis").decimalValue().longValueExact())
        if (expected.nextAttemptAtEpochMillis == null) assertTrue(value.get("nextAttemptAtEpochMillis").isNull)
        else assertEquals(checkNotNull(expected.nextAttemptAtEpochMillis), value.get("nextAttemptAtEpochMillis").decimalValue().longValueExact())
        assertFalse(value.has("expectedWriterEpoch"))
        assertFalse(value.has("recognitionVersion"))
        assertFalse(value.has("catalogVersion"))
    }

    private fun retainedResponse(directory: Path, number: Int, target: String, status: Int = 200): ByteArray {
        val request = json.readTree(Files.readAllBytes(directory.resolve("$number-request.json")))
        assertEquals(target, request.get("target").stringValue())
        val wire = Files.readAllBytes(directory.resolve("$number-response-wire.bin"))
        val split = String(wire, ISO_8859_1).indexOf("\r\n\r\n")
        assertTrue(split > 0, "The prerequisite is a complete emitted HTTP response, not a malformed fixture frame.")
        val headers = String(wire, 0, split, ISO_8859_1).split("\r\n")
        val body = wire.copyOfRange(split + 4, wire.size)
        assertEquals(if (status == 200) "HTTP/1.1 200 OK" else "HTTP/1.1 503 Service Unavailable", headers.first())
        assertTrue(headers.contains("Content-Type: application/json"))
        assertTrue(headers.contains("Content-Length: ${body.size}"))
        val sent = json.readTree(Files.readAllBytes(directory.resolve("$number-response-sent.json")))
        assertEquals(status, sent.get("status").intValue())
        assertEquals(wire.size, sent.get("wireBytes").intValue())
        Instant.parse(sent.get("sentUtc").stringValue())
        return body
    }

    private fun waitForPartialEvidence(provider: AfdianDurableHintProviderFixture, directory: Path) {
        val began = Instant.now()
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (provider.incompletePageCount() != 1 || provider.failedSponsorPageCount() != 1) {
            check(System.nanoTime() < deadline) { "The actual emitted partial-page and failed-second-page evidence was not observed within its existing3s observation budget." }
            provider.assertHealthy()
            Thread.sleep(10)
        }
        write(directory.resolve("partial-evidence-wait.json"), mapOf("startedUtc" to began.toString(),
            "endedUtc" to Instant.now().toString(), "observationBudgetSeconds" to 3,
            "actualIncompletePages" to provider.incompletePageCount(), "actualFailedSponsorPages" to provider.failedSponsorPageCount(),
            "productClockOverride" to false))
    }

    private fun assertNaturalExit(value: AfdianDurableHintCliProcess.Result, expected: Int) {
        assertEquals(expected, value.exit, value.stdout + value.stderr)
        assertScope(value.body)
        val receipt = json.readTree(Files.readAllBytes(value.artifacts.resolve("process-receipt.json")))
        assertEquals(expected, receipt.get("exitCode").intValue())
        assertFalse(receipt.get("forcedStop").booleanValue())
        assertFalse(receipt.get("processAlive").booleanValue())
        assertTrue(receipt.get("pid").longValue() > 0)
    }

    private fun assertIdentity(value: JsonNode, identity: SupporterHintIdentity) {
        assertEquals("afdian", value.get("platform").stringValue())
        assertEquals(identity.key.eventId, value.get("eventId").stringValue())
        assertEquals(identity.rawPayloadSha256, value.get("rawPayloadSha256").stringValue())
    }

    private fun waitUntilDue(due: Long, directory: Path) {
        val began = Instant.now()
        val deadline = System.nanoTime() + SECONDS.toNanos(10)
        while (Instant.now().toEpochMilli() < due) {
            check(System.nanoTime() < deadline) { "Actual stored first-backoff due time exceeded its existing bounded wait." }
            Thread.sleep(25)
        }
        write(directory.resolve("due-wait.json"), mapOf("recordedNextAttemptAtEpochMillis" to due,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(), "waitBudgetSeconds" to 10,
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

    private fun post(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String,
        callback: String): HttpResponse<ByteArray> =
        exchange(http, context, HttpRequest.newBuilder(base(context).resolve("/internal/local/supporters/afdian?token=${AfdianDurableHintOracle.verificationToken}"))
            .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofByteArray(callback.toByteArray(UTF_8))).build(), directory, label)

    private fun get(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String,
        etag: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(base(context).resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache")
        if (etag != null) request.header("If-None-Match", etag)
        return exchange(http, context, request.GET().build(), directory, label)
    }

    private fun exchange(http: HttpClient, context: ConfigurableApplicationContext, request: HttpRequest,
        directory: Path, label: String): HttpResponse<ByteArray> {
        val began = Instant.now()
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(directory.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        write(directory.resolve("$label-http.json"), mapOf("method" to request.method(),
            "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}", "queryRecorded" to false,
            "pid" to ProcessHandle.current().pid(), "port" to base(context).port, "contextId" to context.id,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(), "status" to response.statusCode(),
            "headers" to response.headers().map(), "bodyBytes" to response.body().size, "bodySha256" to sha256(response.body())))
        return response
    }

    private fun assertPublic(response: HttpResponse<ByteArray>, literal: String, etag: String) {
        assertEquals(200, response.statusCode())
        assertArrayEquals(literal.toByteArray(UTF_8), response.body(), "Independent literals fix provider-owned rows, order, dates, lapse and privacy.")
        assertHeaders(response, etag)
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

    private fun credentials(provider: AfdianDurableHintProviderFixture) = AfdianDurableHintCliProcess.Credentials(
        provider.endpoint, AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken)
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
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
    }
}
