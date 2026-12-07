package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalAfdianHandoffAckProxy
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
import com.floating.lyrics.core.supporters.SupporterVerificationSnapshot
import com.floating.lyrics.core.supporters.SupporterVerificationState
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
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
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
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Real local HTTP/child CLI/Dynamo wire-loss acceptance, not a producer/database crash or live/cloud proof. */
@Tag("local-dynamodb")
class SupporterAfdianHandoffAckLossHttpTest {
    @Test
    fun `a committed mapping handoff with lost acknowledgement preserves last good recognition and resumes publication without reverification`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        val identity = SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, AfdianDurableHintOracle.namespace)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Fixture DDL only. No target hint, journal or projection is seeded.
            val evidence = Files.createDirectory(database.artifacts.resolve("al"))
            Files.writeString(evidence.resolve("baseline-callback.json"), AfdianDurableHintOracle.baselineCallback, UTF_8, CREATE_NEW)
            Files.writeString(evidence.resolve("target-callback.json"), AfdianDurableHintOracle.targetCallback, UTF_8, CREATE_NEW)
            assertEquals(AfdianDurableHintOracle.baselineDigest, sha256(AfdianDurableHintOracle.baselineCallback.toByteArray(UTF_8)))
            assertEquals(identity.rawPayloadSha256, sha256(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)))

            AfdianDurableHintProviderFixture(Files.createDirectory(evidence.resolve("v"))).use { provider ->
                val directClient = LocalSupporterDynamoClient.connect(database.endpoint)
                DynamoSupporterStore(directClient, settings).use { store ->
                    val verificationJournal = store.verificationJournal()
                    val recoveryJournal = DynamoSupporterRecoveryJournal(directClient, settings)
                    val context = provider.invocation("application-start", 0) { open(database.endpoint, provider.endpoint) }
                    try {
                        store.initializeSynthetic(writerEpoch = 1)
                        client().use { http ->
                            val empty = get(http, context, evidence, "e0")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, json.readTree(empty.body()).get("items").size())
                            val baselineHttp = provider.invocation("baseline-authenticated-http", 3) {
                                post(http, context, evidence, "b0", AfdianDurableHintOracle.baselineCallback)
                            }
                            assertEquals(200, baselineHttp.statusCode(), "Genuine verified baseline ingress is a prerequisite.")
                            assertEquals(0, baselineHttp.body().size)
                            val baselineReceived = checkNotNull(store.receipt(baselineKey))
                            assertEquals(SupporterReceiptState.RECEIVED, baselineReceived.state)
                            assertEquals(AfdianDurableHintOracle.baselineDigest, baselineReceived.rawPayloadSha256)
                            assertNull(baselineReceived.recognitionVersion)
                            assertNull(baselineReceived.catalogVersion)
                            assertArrayEquals(empty.body(), get(http, context, evidence, "b1").body(),
                                "Authenticated verified ingress alone must not publish.")
                            val baselineR1 = provider.invocation("baseline-existing-r1", 0) {
                                AfdianDurableHintCliProcess.recover(evidence, "br", database.endpoint,
                                    AfdianDurableHintOracle.namespace, baselineKey.eventId)
                            }
                            assertNaturalExit(baselineR1, 0)
                            assertScope(baselineR1.body)
                            assertEquals("RECOVERY_LOCAL", baselineR1.body.get("outcome").stringValue())
                            assertEquals("APPLIED", baselineR1.body.get("recovery").get("state").stringValue())
                            assertEquals(1L, baselineR1.body.get("recovery").get("attemptCount").longValue())
                            val baselineReceipt = checkNotNull(store.receipt(baselineKey))
                            assertEquals(baselineReceived.copy(state = SupporterReceiptState.APPLIED,
                                recognitionVersion = 1, catalogVersion = 1), baselineReceipt)
                            val baselinePublic = get(http, context, evidence, "b2")
                            assertPublic(baselinePublic, AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            assertNotModified(get(http, context, evidence, "b3", AfdianDurableHintOracle.baselineEtag),
                                AfdianDurableHintOracle.baselineEtag)

                            // Existing owned provider sends actual synthetic403; genuine ingress maps it to HTTP503.
                            // This is not a live WAF failure or an acknowledgement-loss fixture response.
                            val unavailable = provider.invocation("actual-provider403-ingress503", 1) {
                                post(http, context, evidence, "u0", AfdianDurableHintOracle.targetCallback)
                            }
                            assertEquals(503, unavailable.statusCode())
                            assertEquals(0, unavailable.body().size)
                            provider.assertHealthy()
                            assertNull(store.receipt(key), "An authenticated unverified hint is not a mapped receipt.")
                            val raw = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, store.ingress(key))
                            assertEquals(identity, raw.hint.identity)
                            assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), raw.hint.rawPayloadBytes())
                            assertOriginalRaw(directClient, evidence, "raw-before", key)
                            val firstBackoff = checkNotNull(verificationJournal.read(identity))
                            assertEquals(SupporterVerificationState.BACKOFF, firstBackoff.state)
                            assertEquals(1L, firstBackoff.attemptCount)
                            assertEquals(2L, firstBackoff.revision)
                            assertEquals(5000L, Math.subtractExact(checkNotNull(firstBackoff.nextAttemptAtEpochMillis),
                                checkNotNull(firstBackoff.backoffAtEpochMillis)))
                            assertPublic(get(http, context, evidence, "u1"),
                                AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                            val pendingInspection = inspect(evidence, "i0", database.endpoint, provider, key)
                            assertEquals("UNVERIFIED", pendingInspection.get("ingressState").stringValue())
                            assertTrue(pendingInspection.get("mappedReceipt").isNull)
                            assertVerification(pendingInspection.get("verification"), firstBackoff)
                            waitUntilDue(checkNotNull(firstBackoff.nextAttemptAtEpochMillis), evidence)
                            provider.restore()

                            val proxy = LocalAfdianHandoffAckProxy(database.endpoint, inboxTable, catalogTable,
                                AfdianDurableHintOracle.namespace, firstBackoff,
                                Files.createDirectory(evidence.resolve("p")).toRealPath())
                            val proxyEndpoint = proxy.endpoint
                            proxy.use {
                                val providerBefore = provider.requestCount()
                                val fault = processUntilUnconfirmed(evidence, proxy.endpoint, provider, identity)
                                val faultProcessReceipt = assertNaturalExit(fault, 2)
                                // Releasing the held ACK is sequenced after the actual unchanged helper returned,
                                // sealed exit2, and confirmed that its original child is no longer alive.
                                proxy.firstWorkerFinished()
                                proxy.awaitIdle()
                                proxy.assertHealthy()
                                val faultTraffic = proxy.snapshot("after-fault")
                                assertFault(faultTraffic)
                                assertEquals(0, faultTraffic.catalogWriteActions)
                                assertEquals(0, faultTraffic.restoredRequests)
                                assertEquals(0, faultTraffic.successfulRestoredResponses)
                                assertEquals(3, Math.subtractExact(provider.requestCount(), providerBefore),
                                    "Exactly the restored signed exact-order/latest-order-page/sponsor verification is allowed.")

                                // Read the normal endpoint, not the deliberately faulted proxy. The acknowledgement
                                // was lost only after the exact mapped row and all three verification rows committed.
                                val mapped = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(key))
                                val received = mapped.receipt
                                assertEquals(key, received.key)
                                assertEquals(identity.rawPayloadSha256, received.rawPayloadSha256)
                                assertEquals(SupporterReceiptState.RECEIVED, received.state)
                                assertNull(received.recognitionVersion)
                                assertNull(received.catalogVersion)
                                assertOriginalRaw(directClient, evidence, "raw-mapped", key)
                                val verified = checkNotNull(verificationJournal.read(identity))
                                assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                                assertEquals(2L, verified.attemptCount)
                                assertEquals(4L, verified.revision)
                                assertEquals(firstBackoff.runId, verified.runId)
                                assertEquals(firstBackoff.attemptId, verified.previousAttemptId)
                                assertNotEquals(firstBackoff.attemptId, verified.attemptId)
                                assertEquals(faultTraffic.verifiedRunId, verified.runId)
                                assertEquals(faultTraffic.verifiedAttemptId, verified.attemptId)
                                assertEquals(mapped.mappingDeclarationSha256, verified.mappingDeclarationSha256)
                                val unpublishedRecovery = recoveryJournal.read(received)
                                assertNull(unpublishedRecovery, "Lost mapping handoff confirmation must not create an R1 reservation.")
                                val mappedInspection = inspect(evidence, "i1", database.endpoint, provider, key)
                                assertEquals("RECEIVED", mappedInspection.get("ingressState").stringValue())
                                assertEquals("RECEIVED", mappedInspection.get("mappedReceipt").get("state").stringValue())
                                assertTrue(mappedInspection.get("mappedReceipt").get("recognitionVersion").isNull)
                                assertTrue(mappedInspection.get("mappedReceipt").get("catalogVersion").isNull)
                                assertVerification(mappedInspection.get("verification"), verified)
                                val afterFault = get(http, context, evidence, "f0")
                                assertPublic(afterFault, AfdianDurableHintOracle.baselinePublic, AfdianDurableHintOracle.baselineEtag)
                                assertArrayEquals(baselinePublic.body(), afterFault.body())
                                assertNotModified(get(http, context, evidence, "f1", AfdianDurableHintOracle.baselineEtag),
                                    AfdianDurableHintOracle.baselineEtag)
                                assertEquals(baselineReceipt, store.receipt(baselineKey))
                                write(evidence.resolve("committed-unpublished.json"), mapOf(
                                    "qualification" to "ACTUAL_LOCAL_ATOMIC_HANDOFF_COMMIT_WITH_ZERO_ACK_BYTES_NOT_A_PROCESS_OR_DATABASE_CRASH",
                                    "eventId" to key.eventId, "rawPayloadSha256" to identity.rawPayloadSha256,
                                    "mappedReceiptState" to received.state.name, "recognitionVersion" to received.recognitionVersion,
                                    "catalogVersion" to received.catalogVersion, "verificationState" to verified.state.name,
                                    "verificationAttemptCount" to verified.attemptCount, "verificationRunId" to verified.runId,
                                    "verificationAttemptId" to verified.attemptId, "r1JournalAbsent" to (unpublishedRecovery == null),
                                    "faultedChildExitCode" to faultProcessReceipt.get("exitCode").intValue(),
                                    "originalChildForcedStop" to faultProcessReceipt.get("forcedStop").booleanValue(),
                                    "actualProviderRequestCount" to provider.requestCount(), "lastGoodPublicSha256" to sha256(afterFault.body())))

                                proxy.restore()
                                val appliedResults = processPass(evidence, "r", proxy.endpoint, provider)
                                assertEquals(1, appliedResults.size, "Exactly the original mapped target must resume existing R1.")
                                val applied = appliedResults.single()
                                assertIdentity(applied, identity)
                                assertTrue(applied.get("originalIngressValidated").booleanValue())
                                assertEquals("APPLIED", applied.get("outcome").stringValue())
                                assertVerification(applied.get("verification"), verified)
                                assertEquals("APPLIED", applied.get("recovery").get("state").stringValue())
                                assertEquals(1L, applied.get("recovery").get("attemptCount").longValue())
                                assertEquals("APPLIED", applied.get("receipt").get("state").stringValue())
                                assertEquals(1L, applied.get("receipt").get("recognitionVersion").longValue())
                                assertEquals(2L, applied.get("receipt").get("catalogVersion").longValue())
                                val publishedReceipt = checkNotNull(store.receipt(key))
                                assertEquals(received.copy(state = SupporterReceiptState.APPLIED,
                                    recognitionVersion = 1, catalogVersion = 2), publishedReceipt)
                                assertEquals(verified, verificationJournal.read(identity), "Publication cannot reverify or reset the original verification attempt.")
                                val appliedR1 = checkNotNull(recoveryJournal.read(publishedReceipt))
                                assertEquals(SupporterRecoveryState.APPLIED, appliedR1.state)
                                assertEquals(1L, appliedR1.attemptCount)
                                assertEquals(baselineReceipt, store.receipt(baselineKey))
                                assertPublic(get(http, context, evidence, "a0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                                assertNotModified(get(http, context, evidence, "a1", AfdianDurableHintOracle.finalEtag),
                                    AfdianDurableHintOracle.finalEtag)
                                val finalInspection = inspect(evidence, "i2", database.endpoint, provider, key)
                                assertEquals("APPLIED", finalInspection.get("ingressState").stringValue())
                                assertVerification(finalInspection.get("verification"), verified)
                                proxy.awaitIdle()
                                proxy.assertHealthy()
                                val appliedTraffic = proxy.snapshot("after-apply")
                                assertFault(appliedTraffic)
                                assertTrue(appliedTraffic.restoredRequests > 0)
                                assertEquals(appliedTraffic.restoredRequests, appliedTraffic.successfulRestoredResponses)
                                assertTrue(appliedTraffic.catalogWriteActions > 0)

                                val later = processPass(evidence, "n", proxy.endpoint, provider)
                                assertTrue(later.isEmpty(), "A later ordinary pass must not rediscover or republish the APPLIED target.")
                                assertEquals(publishedReceipt, store.receipt(key))
                                assertEquals(verified, verificationJournal.read(identity))
                                assertEquals(appliedR1, recoveryJournal.read(publishedReceipt))
                                assertEquals(baselineReceipt, store.receipt(baselineKey))
                                assertPublic(get(http, context, evidence, "n0"), AfdianDurableHintOracle.finalPublic, AfdianDurableHintOracle.finalEtag)
                                assertNotModified(get(http, context, evidence, "n1", AfdianDurableHintOracle.finalEtag),
                                    AfdianDurableHintOracle.finalEtag)
                                proxy.awaitIdle()
                                proxy.assertHealthy()
                                val laterTraffic = proxy.snapshot("after-later")
                                assertFault(laterTraffic)
                                assertEquals(appliedTraffic.catalogWriteActions, laterTraffic.catalogWriteActions,
                                    "Read-only later discovery must not issue another public catalog write.")
                                assertEquals(laterTraffic.restoredRequests, laterTraffic.successfulRestoredResponses)
                                assertEquals(laterTraffic.forwardedOrdinaryRequests, laterTraffic.successfulOrdinaryResponses)
                                assertEquals(7, provider.requestCount(), "Only baseline3, exact-lookup outage1 and the original restored exact/latest/sponsor verification3 are allowed.")
                                provider.assertHealthy()
                            }
                            var refused = false
                            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", proxyEndpoint.port), 1000) } }
                            catch (_: ConnectException) { refused = true }
                            write(evidence.resolve("proxy-port-closed.json"), mapOf("endpoint" to proxyEndpoint.toString(),
                                "connectionRefused" to refused, "observedUtc" to Instant.now().toString()))
                            assertTrue(refused, "Owned proxy listener must refuse after normal socket/thread cleanup.")
                        }
                    } finally {
                        try { context.close() }
                        finally {
                            write(evidence.resolve("application-stop.json"), mapOf("contextId" to context.id,
                                "contextActive" to context.isActive, "ownerJvmPid" to ProcessHandle.current().pid(),
                                "endedUtc" to Instant.now().toString()))
                            check(!context.isActive) { "Owned Spring application did not close normally." }
                        }
                    }
                }
            }
        }
    }

    /** Resume real returned cursors, including filtered empty pages, until the one faulted candidate is observed. */
    private fun processUntilUnconfirmed(directory: Path, endpoint: URI, provider: AfdianDurableHintProviderFixture,
        identity: SupporterHintIdentity): AfdianDurableHintCliProcess.Result {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        repeat(4) { page ->
            val label = "f${page + 1}"
            val result = provider.invocation("fault-worker-${page + 1}") {
                AfdianDurableHintCliProcess.process(directory, label, endpoint, AfdianDurableHintOracle.namespace, cursor, credentials(provider))
            }
            assertProcessingPage(result.body)
            val actual = result.body.get("results")
            if (actual.size() > 0) {
                assertEquals(1, actual.size())
                assertEquals(2, result.exit, result.stdout + result.stderr)
                val candidate = actual.get(0)
                assertIdentity(candidate, identity)
                assertTrue(candidate.get("originalIngressValidated").booleanValue())
                assertEquals("UNCONFIRMED", candidate.get("outcome").stringValue(),
                    "A real committed handoff with unavailable exact confirmation must remain honest uncertainty.")
                assertTrue(candidate.get("verification").isNull)
                assertTrue(candidate.get("recovery").isNull)
                assertTrue(candidate.get("receipt").isNull)
                return result
            }
            assertNaturalExit(result, 0)
            val continuation = result.body.get("continuation")
            assertFalse(continuation.isNull, "The original raw target must remain discoverable for the faulted worker.")
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Actual empty-page continuation must progress.")
        }
        error("The two-event fixture did not reach its original target through bounded real discovery.")
    }

    private fun processPass(directory: Path, label: String, endpoint: URI, provider: AfdianDurableHintProviderFixture): List<JsonNode> {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val results = mutableListOf<JsonNode>()
        repeat(4) { page ->
            val run = "$label${page + 1}"
            val result = provider.invocation("$label-normal-worker-${page + 1}", 0) {
                AfdianDurableHintCliProcess.process(directory, run, endpoint, AfdianDurableHintOracle.namespace, cursor, credentials(provider))
            }
            assertNaturalExit(result, 0)
            assertProcessingPage(result.body)
            result.body.get("results").forEach { results.add(it) }
            val continuation = result.body.get("continuation")
            if (continuation.isNull) return results
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Normal worker must resume its actual cursor, not manually choose the event.")
        }
        error("The finite two-event fixture did not complete its bounded pass.")
    }

    private fun inspect(directory: Path, label: String, endpoint: URI, provider: AfdianDurableHintProviderFixture,
        key: SupporterEventKey): JsonNode {
        val result = provider.invocation("inspect-$label", 0) {
            AfdianDurableHintCliProcess.inspect(directory, label, endpoint, AfdianDurableHintOracle.namespace, key.eventId)
        }
        assertNaturalExit(result, 0)
        assertScope(result.body)
        assertEquals("AFDIAN_VERIFICATION_LOCAL", result.body.get("outcome").stringValue())
        assertFalse(result.body.get("absenceProvesRollback").booleanValue())
        assertIdentity(result.body.get("event"), SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest))
        return result.body
    }

    private fun assertProcessingPage(body: JsonNode) {
        assertScope(body)
        assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", body.get("outcome").stringValue())
        assertEquals("afdian", body.get("platform").stringValue())
        assertEquals(1, body.get("queryCount").intValue())
        assertTrue(body.get("evaluatedCount").intValue() in 0..1)
        assertTrue(body.get("results").isArray)
        assertEquals(body.get("results").size(), body.get("returnedCount").intValue())
        assertEquals(body.get("continuation").isNull, body.get("endOfPass").booleanValue())
        assertFalse(body.get("absenceProvesRollback").booleanValue())
    }

    private fun assertNaturalExit(result: AfdianDurableHintCliProcess.Result, expected: Int): JsonNode {
        assertEquals(expected, result.exit, result.stdout + result.stderr)
        val receipt = json.readTree(Files.readAllBytes(result.artifacts.resolve("process-receipt.json")))
        assertEquals(expected, receipt.get("exitCode").intValue())
        assertFalse(receipt.get("forcedStop").booleanValue(), "A malformed fixture or child timeout is not product uncertainty.")
        assertFalse(receipt.get("processAlive").booleanValue())
        assertTrue(receipt.get("pid").longValue() > 0)
        return receipt
    }

    private fun assertFault(traffic: LocalAfdianHandoffAckProxy.Snapshot) {
        assertEquals(1, traffic.observedHandoffs)
        assertEquals(1, traffic.forwardedHandoffs)
        assertEquals(1, traffic.committedHandoffs)
        assertEquals(1, traffic.withheldAcknowledgements)
        assertEquals(0, traffic.handoffDownstreamBytes, "No header, status, body or other ACK bytes may reach the original handoff caller.")
        assertEquals(1, traffic.blockedVerificationHeadReads)
        assertTrue(traffic.forwardedOrdinaryRequests > 0)
        assertEquals(traffic.forwardedOrdinaryRequests, traffic.successfulOrdinaryResponses)
        val request = json.readTree(Files.readAllBytes(checkNotNull(traffic.handoffRequestBody)))
        val actions = request.get("TransactItems")
        assertEquals(4, actions.size())
        assertTrue((0 until actions.size()).all { index ->
            val action = actions.get(index)
            action.properties().map { field -> field.key }.toSet() == setOf("Put") &&
                action.get("Put").get("TableName").stringValue() == inboxTable
        })
        val wirePath = checkNotNull(traffic.handoffUpstreamResponse)
        val wire = Files.readAllBytes(wirePath)
        assertTrue(Regex("HTTP/1\\.[01] 200(?: |\\r)").containsMatchIn(String(wire, ISO_8859_1)),
            "The withheld ACK must be a captured real successful upstream response, not a synthetic commit assertion.")
        val upstreamReceipt = json.readTree(Files.readAllBytes(wirePath.resolveSibling(wirePath.fileName.toString().removeSuffix(".bin") + ".json")))
        assertEquals(200, upstreamReceipt.get("status").intValue())
        assertTrue(upstreamReceipt.get("completedFraming").booleanValue())
        assertEquals(sha256(wire), upstreamReceipt.get("wire").get("sha256").stringValue())
        val blocked = json.readTree(Files.readAllBytes(checkNotNull(traffic.blockedReadbackBody)))
        assertEquals(inboxTable, blocked.get("TableName").stringValue())
        assertTrue(blocked.get("ConsistentRead").booleanValue())
        assertEquals(AfdianDurableHintOracle.namespace, blocked.get("Key").get("pk").get("S").stringValue())
        assertEquals("verify#afdian#" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(AfdianDurableHintOracle.targetEvent.toByteArray(UTF_8)), blocked.get("Key").get("sk").get("S").stringValue())
        fun event(kind: String) = traffic.events.single { it.kind == kind }
        assertTrue(event("handoff-observed").sequence < event("handoff-upstream-complete").sequence)
        assertTrue(event("handoff-upstream-complete").sequence < event("handoff-ack-withheld").sequence)
        assertTrue(event("handoff-ack-withheld").sequence < event("verification-head-readback-blocked").sequence)
        assertTrue(event("readback-negative-response-sent").sequence < event("first-worker-finished").sequence)
        assertTrue(event("first-worker-finished").sequence < event("held-handoff-socket-closed").sequence,
            "The original held ACK socket must not close early merely because readback was observed.")
    }

    private fun assertOriginalRaw(client: DynamoDbClient, directory: Path, label: String, key: SupporterEventKey) {
        val sort = "event#afdian#" + Base64.getUrlEncoder().withoutPadding().encodeToString(key.eventId.toByteArray(UTF_8))
        val item = client.getItem(GetItemRequest.builder().tableName(inboxTable).consistentRead(true).key(mapOf(
            "pk" to AttributeValue.builder().s(AfdianDurableHintOracle.namespace).build(),
            "sk" to AttributeValue.builder().s(sort).build())).build()).item()
        assertEquals(AfdianDurableHintOracle.namespace, checkNotNull(item["pk"]).s())
        assertEquals(sort, checkNotNull(item["sk"]).s())
        assertEquals(key.eventId, checkNotNull(item["eventId"]).s())
        assertEquals(AfdianDurableHintOracle.targetDigest, checkNotNull(item["rawPayloadSha256"]).s())
        val bytes = checkNotNull(item["rawPayload"]).b().asByteArray()
        assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), bytes)
        assertEquals(AfdianDurableHintOracle.targetDigest, sha256(bytes))
        Files.write(directory.resolve("$label.bin"), bytes, CREATE_NEW)
        write(directory.resolve("$label.json"), mapOf("table" to inboxTable, "namespace" to AfdianDurableHintOracle.namespace,
            "sortKey" to sort, "consistentRead" to true, "kind" to checkNotNull(item["kind"]).s(),
            "receiptState" to checkNotNull(item["receiptState"]).s(), "rawPayloadBytes" to bytes.size,
            "rawPayloadSha256" to sha256(bytes), "observedUtc" to Instant.now().toString()))
    }

    private fun assertVerification(value: JsonNode, expected: SupporterVerificationSnapshot) {
        assertEquals(expected.state.name, value.get("state").stringValue())
        assertEquals(expected.attemptCount, value.get("attemptCount").longValue())
        assertEquals(expected.revision, value.get("revision").longValue())
        assertEquals(expected.runId, value.get("runId").stringValue())
        assertEquals(expected.attemptId, value.get("attemptId").stringValue())
        if (expected.previousAttemptId == null) assertTrue(value.get("previousAttemptId").isNull)
        else assertEquals(expected.previousAttemptId, value.get("previousAttemptId").stringValue())
        assertFalse(value.has("expectedWriterEpoch"))
        assertFalse(value.has("recognitionVersion"))
        assertFalse(value.has("catalogVersion"))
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
            check(System.nanoTime() < deadline) { "The actual stored first-backoff due time exceeded its existing bounded wait." }
            Thread.sleep(25)
        }
        write(directory.resolve("due-wait.json"), mapOf("recordedNextAttemptAtEpochMillis" to due,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(),
            "productClockOverride" to false, "journalReset" to false, "waitBudgetSeconds" to 10))
    }

    private fun open(endpoint: URI, provider: URI): ConfigurableApplicationContext = SpringApplicationBuilder(CoreApplication::class.java).run(
        "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
        "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=$inboxTable",
        "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=${AfdianDurableHintOracle.namespace}",
        "--local.supporters-kofi.enabled=false", "--local.supporters-afdian.enabled=true",
        "--local.supporters-afdian.verification-token=${AfdianDurableHintOracle.verificationToken}",
        "--local.supporters-afdian.creator-user-id=${AfdianDurableHintOracle.creator}",
        "--local.supporters-afdian.api-token=${AfdianDurableHintOracle.apiToken}", "--local.supporters-afdian.provider-endpoint=$provider")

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
        assertArrayEquals(literal.toByteArray(UTF_8), response.body(), "Independent literals fix actual provider-owned rows, order, dates, lapse and privacy.")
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
