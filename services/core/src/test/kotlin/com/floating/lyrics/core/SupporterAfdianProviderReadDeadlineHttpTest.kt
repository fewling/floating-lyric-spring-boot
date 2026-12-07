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

/** Local real read-stage deadline and recovery, not full total-budget exhaustion or live-provider timing. */
@Tag("local-dynamodb")
class SupporterAfdianProviderReadDeadlineHttpTest {
    @Test
    fun `withheld sponsor response reaches real read deadline and preserves original backoff and last good wall until bounded recovery`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        val identity = SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, AfdianDurableHintOracle.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Fixture DDL only; all business rows come through authenticated HTTP and existing R1.
            val evidence = Files.createDirectory(database.artifacts.resolve("rd"))
            Files.writeString(evidence.resolve("target-callback.json"), AfdianDurableHintOracle.targetCallback, UTF_8, CREATE_NEW)
            assertEquals(identity.rawPayloadSha256, sha256(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)))
            val providerDirectory = Files.createDirectory(evidence.resolve("v"))
            AfdianDurableHintProviderFixture(providerDirectory,
                AfdianDurableHintProviderFixture.TargetFailure.WITHHELD_SPONSOR_RESPONSE, maxAcceptedRequests = 9).use { provider ->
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
                            assertEquals(0, provider.withheldResponseCount())

                            // Exact order and latest paid-order page receive200; the accepted signed sponsor request receives ZERO response bytes.
                            // The fixture must remain open through the real client's EOF, not close at a simulated deadline.
                            val timeoutLabel = "target-exact200-latest200-sponsor-response-withheld-admission503"
                            val unavailable = provider.invocation(timeoutLabel, 3) {
                                post(http, context, evidence, "u0", AfdianDurableHintOracle.targetCallback)
                            }
                            assertEquals(503, unavailable.statusCode(), "A real provider read-stage timeout must not grant mapped recognition.")
                            assertEquals(0, unavailable.body().size)
                            waitForWithheldEvidence(provider, evidence)
                            provider.assertHealthy()
                            assertEquals(6, provider.requestCount())
                            assertEquals(0, provider.incompletePageCount())
                            assertArrayEquals(AfdianDurableHintOracle.targetOrder.toByteArray(UTF_8),
                                retainedResponse(providerDirectory, 4, "/api/open/query-order"))
                            assertArrayEquals(AfdianDurableHintOracle.targetOrder.toByteArray(UTF_8),
                                retainedResponse(providerDirectory, 5, "/api/open/query-order"),
                                "The newest-first paid-order page must retain the independent single-order oracle.")
                            val withheld = json.readTree(Files.readAllBytes(providerDirectory.resolve("6-response-withheld.json")))
                            assertEquals("/api/open/query-sponsor", withheld.get("target").stringValue())
                            assertTrue(withheld.get("httpStatus").isNull, "No response is not HTTP200, HTTP0 or a synthetic error status.")
                            assertEquals(0L, withheld.get("responseBytesSent").decimalValue().longValueExact())
                            assertTrue(withheld.get("clientEndedBeforeFixtureDeadline").booleanValue())
                            assertTrue(withheld.get("serverSocketOpenAtClientEnd").booleanValue())
                            val holdingStarted = Instant.parse(withheld.get("holdingStartedUtc").stringValue())
                            val clientEnded = Instant.parse(withheld.get("clientEndedUtc").stringValue())
                            assertFalse(clientEnded.isBefore(holdingStarted))
                            val heldNanos = withheld.get("heldNanos").decimalValue().longValueExact()
                            assertTrue(heldNanos >= 1_500_000_000L && heldNanos < 4_000_000_000L,
                                "The real2s read stage must end the open exchange, not immediate fixture close or the outer5s cap; actualHeldNanos=$heldNanos")
                            assertEquals(5000L, withheld.get("fixtureExchangeBudgetMillis").decimalValue().longValueExact())
                            assertTrue(withheld.get("synthetic").booleanValue())
                            assertFalse(withheld.get("clockOverride").booleanValue())
                            assertEquals("LOCAL_REAL_READ_STAGE_DEADLINE_NO_HTTP_RESPONSE_NOT_TOTAL_BUDGET_OR_LIVE_PROVIDER",
                                withheld.get("qualification").stringValue())
                            assertFalse(Files.exists(providerDirectory.resolve("6-response-wire.bin")))
                            assertFalse(Files.exists(providerDirectory.resolve("6-response-sent.json")))
                            assertFalse(Files.exists(providerDirectory.resolve("6-partial-page.json")))
                            val request = json.readTree(Files.readAllBytes(providerDirectory.resolve("6-request.json")))
                            assertEquals("/api/open/query-sponsor", request.get("target").stringValue())
                            val requestWire = Files.readAllBytes(providerDirectory.resolve("6-request-wire.bin"))
                            val requestSplit = String(requestWire, ISO_8859_1).indexOf("\r\n\r\n")
                            assertTrue(requestSplit > 0, "The failure prerequisite is an accepted complete signed request, not a malformed frame.")
                            val requestBody = requestWire.copyOfRange(requestSplit + 4, requestWire.size)
                            assertEquals(requestBody.size, request.get("bodyBytes").intValue())
                            assertEquals(sha256(requestBody), request.get("bodySha256").stringValue())
                            val envelope = json.readTree(requestBody)
                            assertEquals(AfdianDurableHintOracle.creator, envelope.get("user_id").stringValue())
                            assertEquals("{\"page\":1}", envelope.get("params").stringValue())
                            assertEquals(request.get("timestamp").longValue(), envelope.get("ts").longValue())
                            val timeoutInvocation = invocations(providerDirectory).single { it.get("label").stringValue() == timeoutLabel }
                            assertTrue(timeoutInvocation.get("actionCompleted").booleanValue())
                            assertEquals(3, timeoutInvocation.get("actualRequests").intValue())
                            assertEquals(3, timeoutInvocation.get("statuses").size())
                            assertEquals(200, timeoutInvocation.get("statuses").get(0).intValue())
                            assertEquals(200, timeoutInvocation.get("statuses").get(1).intValue())
                            assertTrue(timeoutInvocation.get("statuses").get(2).isNull,
                                "The three accepted requests have statuses[200,200,null], not three successful responses.")
                            assertEquals(listOf("EXACT_HINT_ORDER", "LATEST_PAID_ORDER_PAGE", "SPONSOR_PAGE"),
                                timeoutInvocation.get("requestKinds").toList().map { it.stringValue() })
                            assertFalse(timeoutInvocation.get("clockOverride").booleanValue())
                            val invocationStarted = Instant.parse(timeoutInvocation.get("startedUtc").stringValue())
                            val invocationEnded = Instant.parse(timeoutInvocation.get("endedUtc").stringValue())
                            assertTrue(envelope.get("ts").longValue() in invocationStarted.epochSecond..invocationEnded.epochSecond)
                            assertFalse(holdingStarted.isBefore(invocationStarted))

                            val original = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, store.ingress(key))
                            assertEquals(identity, original.hint.identity)
                            assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), original.hint.rawPayloadBytes())
                            assertEquals(identity.rawPayloadSha256, sha256(original.hint.rawPayloadBytes()))
                            Files.write(evidence.resolve("raw-after-read-deadline.bin"), original.hint.rawPayloadBytes(), CREATE_NEW)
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
                            write(evidence.resolve("read-deadline-rejection.json"), mapOf("synthetic" to true,
                                "actualAdmissionStatus" to unavailable.statusCode(), "actualProviderRequests" to provider.requestCount(),
                                "actualWithheldResponses" to provider.withheldResponseCount(), "actualIncompletePages" to provider.incompletePageCount(),
                                "actualProviderStatuses" to timeoutInvocation.get("statuses"),
                                "responseBytesSent" to withheld.get("responseBytesSent").decimalValue().longValueExact(),
                                "actualHoldingStartedUtc" to holdingStarted.toString(), "actualClientEndedUtc" to clientEnded.toString(),
                                "actualHeldNanos" to heldNanos, "actualSponsorRequestBodySha256" to sha256(requestBody),
                                "clientEndedBeforeFixtureDeadline" to withheld.get("clientEndedBeforeFixtureDeadline").booleanValue(),
                                "serverSocketOpenAtClientEnd" to withheld.get("serverSocketOpenAtClientEnd").booleanValue(),
                                "fixtureQualification" to withheld.get("qualification").stringValue(),
                                "actualVerificationRunId" to backoff.runId, "actualVerificationAttemptId" to backoff.attemptId,
                                "actualVerificationAttemptCount" to backoff.attemptCount, "actualVerificationRevision" to backoff.revision,
                                "actualNextAttemptAtEpochMillis" to backoff.nextAttemptAtEpochMillis,
                                "qualification" to "LOCAL_REAL_READ_STAGE_DEADLINE_NOT_FULL_TOTAL_BUDGET_LIVE_PROVIDER_OR_ISSUE_COMPLETION"))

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
                            assertEquals(1, provider.withheldResponseCount(), "Restoration and later passes must not withhold another response.")
                            assertEquals(0, provider.incompletePageCount(), "This deadline case must never use the incomplete-page failure mode.")
                            assertEquals(9, provider.requestCount(), "Only baseline3, deadline-attempt exact/latest/sponsor3 and configured recovery3 signed requests are allowed.")
                            assertFalse(Files.exists(providerDirectory.resolve("6-response-wire.bin")))
                            assertFalse(Files.exists(providerDirectory.resolve("6-response-sent.json")))
                            val statuses = invocations(providerDirectory).flatMap { it.get("statuses").toList() }
                            assertEquals(9, statuses.size)
                            assertEquals(8, statuses.count { !it.isNull && it.intValue() == 200 })
                            assertEquals(1, statuses.count { it.isNull })
                            write(evidence.resolve("read-deadline-recovery.json"), mapOf("synthetic" to true,
                                "actualSignedRequests" to provider.requestCount(), "actualSuccessfulHttpResponses" to statuses.count { !it.isNull && it.intValue() == 200 },
                                "actualWithheldResponses" to provider.withheldResponseCount(), "actualIncompletePages" to provider.incompletePageCount(),
                                "actualHeldNanos" to heldNanos, "actualVerificationRunId" to verified.runId,
                                "actualVerificationAttemptCount" to verified.attemptCount, "actualPublicationAttemptCount" to appliedR1.attemptCount,
                                "qualification" to "LOCAL_REAL_READ_STAGE_DEADLINE_AND_BOUNDED_RECOVERY_NOT_TOTAL_BUDGET_LIVE_PROVIDER_MULTIPAGE_DEPLOYMENT_ANDROID_OR_ISSUE_COMPLETION"))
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

    private fun retainedResponse(directory: Path, number: Int, target: String): ByteArray {
        val request = json.readTree(Files.readAllBytes(directory.resolve("$number-request.json")))
        assertEquals(target, request.get("target").stringValue())
        val wire = Files.readAllBytes(directory.resolve("$number-response-wire.bin"))
        val split = String(wire, ISO_8859_1).indexOf("\r\n\r\n")
        assertTrue(split > 0, "The prerequisite is a complete emitted HTTP response, not a malformed fixture frame.")
        val headers = String(wire, 0, split, ISO_8859_1).split("\r\n")
        val body = wire.copyOfRange(split + 4, wire.size)
        assertEquals("HTTP/1.1 200 OK", headers.first())
        assertTrue(headers.contains("Content-Type: application/json"))
        assertTrue(headers.contains("Content-Length: ${body.size}"))
        val sent = json.readTree(Files.readAllBytes(directory.resolve("$number-response-sent.json")))
        assertEquals(200, sent.get("status").intValue())
        assertEquals(wire.size, sent.get("wireBytes").intValue())
        Instant.parse(sent.get("sentUtc").stringValue())
        return body
    }

    private fun invocations(directory: Path): List<JsonNode> =
        Files.newDirectoryStream(directory, "invocation-*.json").use { entries ->
            entries.map { json.readTree(Files.readAllBytes(it)) }
        }

    private fun waitForWithheldEvidence(provider: AfdianDurableHintProviderFixture, directory: Path) {
        val began = Instant.now()
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (provider.withheldResponseCount() != 1) {
            check(System.nanoTime() < deadline) { "Actual client-EOF and persisted withheld-response evidence was not observed within its existing3s observation budget." }
            provider.assertHealthy()
            Thread.sleep(10)
        }
        provider.assertHealthy()
        write(directory.resolve("withheld-evidence-wait.json"), mapOf("startedUtc" to began.toString(),
            "endedUtc" to Instant.now().toString(), "observationBudgetSeconds" to 3,
            "actualWithheldResponses" to provider.withheldResponseCount(), "productClockOverride" to false))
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
