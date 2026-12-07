package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalAfdianAdmission
import com.floating.lyrics.core.supporters.LocalAfdianFailure
import com.floating.lyrics.core.supporters.LocalAfdianProvider
import com.floating.lyrics.core.supporters.LocalAfdianRejected
import com.floating.lyrics.core.supporters.LocalAfdianVerificationCoordinator
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterHintIdentity
import com.floating.lyrics.core.supporters.SupporterIngressRecord
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SupporterVerificationState
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Clock
import java.time.Instant
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Actual authenticated ingress, bounded worker exhaustion and operator/public flow against a simulated provider only. */
@Tag("local-dynamodb")
class SupporterAfdianVerificationReplayHttpTest {
    @Test
    fun `operator replay preserves its exact declaration and last good wall until the original hint is verified and published`() {
        val baselineKey = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.baselineEvent)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent)
        val identity = SupporterHintIdentity(key, AfdianDurableHintOracle.targetDigest)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-verification-replay"))
            AfdianDurableHintProviderFixture(Files.createDirectory(evidence.resolve("provider")), maxAcceptedRequests = 9).use { provider ->
                DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { store ->
                    store.initializeSynthetic(writerEpoch = 1)
                    val journal = store.verificationJournal()
                    val coordinator = LocalAfdianVerificationCoordinator(store, journal,
                        LocalAfdianProvider(provider.endpoint, AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken),
                        Clock.systemUTC(), store::captureRecognitionBaselines)
                    val admission = LocalAfdianAdmission(store, coordinator, AfdianDurableHintOracle.verificationToken)
                    startApplication(database.endpoint).use { context ->
                        assertEquals(0, json.readTree(publicPage(context).body()).get("items").size())
                        provider.invocation("verified-baseline-admission", 3) {
                            admission.admit(AfdianDurableHintOracle.verificationToken,
                                AfdianDurableHintOracle.baselineCallback.toByteArray(UTF_8))
                        }
                        val receivedBaseline = checkNotNull(store.receipt(baselineKey))
                        assertEquals(SupporterReceiptState.RECEIVED, receivedBaseline.state)
                        assertEquals(AfdianDurableHintOracle.baselineDigest, receivedBaseline.rawPayloadSha256)
                        val baselineR1 = provider.invocation("baseline-existing-r1", 0) {
                            AfdianDurableHintCliProcess.recover(evidence, "baseline-r1", database.endpoint,
                                namespace, baselineKey.eventId)
                        }
                        assertEquals(0, baselineR1.exit, baselineR1.stdout + baselineR1.stderr)
                        assertEquals("APPLIED", baselineR1.body.get("recovery").get("state").stringValue())
                        val baselineReceipt = checkNotNull(store.receipt(baselineKey))
                        assertEquals(SupporterReceiptState.APPLIED, baselineReceipt.state)
                        val baseline = publicPage(context)
                        assertEquals(AfdianDurableHintOracle.baselinePublic, baseline.body())
                        assertEquals(AfdianDurableHintOracle.baselineEtag, baseline.headers().firstValue("ETag").orElseThrow())
                        Files.writeString(evidence.resolve("last-good-public.json"), baseline.body(), UTF_8, CREATE_NEW)

                        val rejection = provider.invocation("actual-target-provider-outage", 1) {
                            assertThrows(LocalAfdianRejected::class.java) {
                                admission.admit(AfdianDurableHintOracle.verificationToken,
                                    AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8))
                            }
                        }
                        assertEquals(LocalAfdianFailure.UNAVAILABLE, rejection.failure)
                        assertRaw(store, identity)
                        assertNull(store.receipt(key))
                        val firstBackoff = checkNotNull(journal.read(identity))
                        assertEquals(SupporterVerificationState.BACKOFF, firstBackoff.state)
                        assertEquals(1L, firstBackoff.attemptCount)
                        assertEquals(2L, firstBackoff.revision)
                        assertEquals(5000L, Math.subtractExact(checkNotNull(firstBackoff.nextAttemptAtEpochMillis),
                            checkNotNull(firstBackoff.backoffAtEpochMillis)))

                        // The existing real worker reaches each recorded due time without a journal
                        // reset, time argument or clock override. Provider503 is an owned fixture
                        // response, not evidence of live Afdian/WAF/cloud behavior or a crash.
                        waitUntilDue(checkNotNull(firstBackoff.nextAttemptAtEpochMillis), 10L,
                            evidence.resolve("first-retry-due-wait.json"))
                        val secondResults = processPass(evidence, database.endpoint, provider, "failed-retry-two")
                        assertEquals(1, secondResults.size)
                        val second = secondResults.single()
                        assertIdentity(second, identity)
                        assertTrue(second.get("originalIngressValidated").booleanValue())
                        assertEquals("BACKOFF", second.get("outcome").stringValue())
                        assertEquals(2L, second.get("verification").get("attemptCount").longValue())
                        assertTrue(second.get("receipt").isNull)
                        assertTrue(second.get("recovery").isNull)
                        val secondBackoff = checkNotNull(journal.read(identity))
                        assertEquals(SupporterVerificationState.BACKOFF, secondBackoff.state)
                        assertEquals(2L, secondBackoff.attemptCount)
                        assertEquals(30000L, Math.subtractExact(checkNotNull(secondBackoff.nextAttemptAtEpochMillis),
                            checkNotNull(secondBackoff.backoffAtEpochMillis)))
                        assertEquals(5, provider.requestCount())
                        assertEquals(baseline.body(), publicPage(context).body())
                        waitUntilDue(checkNotNull(secondBackoff.nextAttemptAtEpochMillis), 35L,
                            evidence.resolve("second-retry-due-wait.json"))
                        val thirdResults = processPass(evidence, database.endpoint, provider, "failed-retry-three")
                        assertEquals(1, thirdResults.size)
                        val third = thirdResults.single()
                        assertIdentity(third, identity)
                        assertTrue(third.get("originalIngressValidated").booleanValue())
                        assertEquals("QUARANTINED", third.get("outcome").stringValue())
                        assertEquals(3L, third.get("verification").get("attemptCount").longValue())
                        assertTrue(third.get("receipt").isNull)
                        assertTrue(third.get("recovery").isNull)
                        val quarantined = checkNotNull(journal.read(identity))
                        assertEquals(SupporterVerificationState.QUARANTINED, quarantined.state)
                        assertEquals(3L, quarantined.attemptCount)
                        assertEquals(6L, quarantined.revision)
                        assertEquals(quarantined, journal.read(identity))
                        assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantined.alert).delivery)
                        assertEquals("RETRY_EXHAUSTED_UNVERIFIED", checkNotNull(quarantined.alert).kind)
                        assertRaw(store, identity)
                        assertNull(store.receipt(key))
                        assertEquals(baseline.body(), publicPage(context).body())
                        assertEquals(baseline.headers().firstValue("ETag").orElseThrow(),
                            publicPage(context).headers().firstValue("ETag").orElseThrow())
                        Files.writeString(evidence.resolve("quarantine-prerequisite.json"), json.writeValueAsString(mapOf(
                            "qualification" to "ACTUAL_AUTHENTICATED_INGRESS_AND_BOUNDED_WORKER_RETRIES_AGAINST_SIMULATED_PROVIDER_503_NOT_LIVE_WAF_CLOUD_OR_CRASH_PROOF",
                            "state" to quarantined.state.name, "revision" to quarantined.revision,
                            "attemptCount" to quarantined.attemptCount, "rawPayloadSha256" to identity.rawPayloadSha256,
                            "firstRecordedDue" to firstBackoff.nextAttemptAtEpochMillis,
                            "secondRecordedDue" to secondBackoff.nextAttemptAtEpochMillis,
                            "providerRequestsBeforeReplay" to provider.requestCount())) + "\n", UTF_8, CREATE_NEW)

                        val replay = provider.invocation("operator-replay-no-provider-keys", 0) {
                            AfdianDurableHintCliProcess.replay(evidence, "replay-original", database.endpoint,
                                namespace, key.eventId, quarantined.revision, requestId)
                        }
                        assertEquals(0, replay.exit,
                            "AFDIAN_VERIFICATION_REPLAY_CLI_MISSING: stored QUARANTINED3 requires a real operator replay declaration. " +
                                replay.stdout + replay.stderr)
                        assertScope(replay.body)
                        assertEquals("AFDIAN_VERIFICATION_REPLAY_ACCEPTED_LOCAL", replay.body.get("outcome").stringValue())
                        assertIdentity(replay.body.get("event"), identity)
                        assertEquals("UNVERIFIED", replay.body.get("ingressState").stringValue())
                        assertTrue(replay.body.get("mappedReceipt").isNull)
                        val acknowledgement = replay.body.get("replay")
                        assertEquals(setOf("requestId", "fromRevision", "toRevision", "newRunId"),
                            acknowledgement.properties().map { it.key }.toSet())
                        assertEquals(requestId, acknowledgement.get("requestId").stringValue())
                        assertEquals(6L, acknowledgement.get("fromRevision").longValue())
                        assertEquals(7L, acknowledgement.get("toRevision").longValue())
                        assertNotEquals(quarantined.runId, acknowledgement.get("newRunId").stringValue())
                        val pendingView = replay.body.get("verification")
                        assertEquals("PENDING", pendingView.get("state").stringValue())
                        assertEquals(0L, pendingView.get("attemptCount").longValue())
                        assertEquals(7L, pendingView.get("revision").longValue())
                        assertEquals(quarantined.runId, pendingView.get("previousRunId").stringValue())
                        assertEquals(acknowledgement.get("newRunId").stringValue(), pendingView.get("runId").stringValue())
                        for (field in listOf("attemptId", "admittedAtEpochMillis", "reservationExpiresAtEpochMillis",
                            "backoffAtEpochMillis", "nextAttemptAtEpochMillis", "quarantinedAtEpochMillis", "alert")) {
                            assertTrue(pendingView.get(field).isNull, "Replay alone must not admit or schedule work.")
                        }
                        assertFalse(pendingView.has("recognitionVersion"))
                        assertFalse(pendingView.has("catalogVersion"))
                        assertFalse(pendingView.has("expectedWriterEpoch"))
                        val pending = checkNotNull(journal.read(identity))
                        assertEquals(SupporterVerificationState.PENDING, pending.state)
                        assertEquals(0L, pending.attemptCount)
                        val durableAcknowledgement = checkNotNull(journal.readReplay(identity, 6L, requestId))
                        assertEquals(acknowledgement.get("newRunId").stringValue(), durableAcknowledgement.newRunId)
                        assertRaw(store, identity)
                        assertNull(store.receipt(key))

                        val duplicate = provider.invocation("duplicate-replay-no-provider-keys", 0) {
                            AfdianDurableHintCliProcess.replay(evidence, "replay-duplicate", database.endpoint,
                                namespace, key.eventId, quarantined.revision, requestId)
                        }
                        assertEquals(0, duplicate.exit, duplicate.stdout + duplicate.stderr)
                        assertEquals(replay.body, duplicate.body, "Exact replay retry must return the original acknowledgement without resetting the run.")
                        assertEquals(pending, journal.read(identity))
                        val conflict = provider.invocation("different-replay-request-conflict", 0) {
                            AfdianDurableHintCliProcess.replay(evidence, "replay-conflict", database.endpoint,
                                namespace, key.eventId, quarantined.revision, otherRequestId)
                        }
                        assertEquals(3, conflict.exit, conflict.stdout + conflict.stderr)
                        assertEquals("OPERATION_CONFLICT", conflict.body.get("outcome").stringValue())
                        assertEquals(pending, journal.read(identity))
                        assertNull(journal.readReplay(identity, 6L, otherRequestId))
                        assertRaw(store, identity)
                        val unchanged = publicPage(context)
                        assertEquals(baseline.body(), unchanged.body())
                        assertEquals(AfdianDurableHintOracle.baselineEtag, unchanged.headers().firstValue("ETag").orElseThrow())

                        provider.restore()
                        val processed = processPass(evidence, database.endpoint, provider, "replayed-normal-processing")
                        assertEquals(1, processed.size)
                        val applied = processed.single()
                        assertIdentity(applied, identity)
                        assertTrue(applied.get("originalIngressValidated").booleanValue())
                        assertEquals("APPLIED", applied.get("outcome").stringValue())
                        assertEquals("VERIFIED", applied.get("verification").get("state").stringValue())
                        assertEquals(1L, applied.get("verification").get("attemptCount").longValue())
                        assertEquals("APPLIED", applied.get("recovery").get("state").stringValue())
                        assertEquals(1L, applied.get("recovery").get("attemptCount").longValue())
                        assertEquals("APPLIED", applied.get("receipt").get("state").stringValue())
                        assertEquals(1L, applied.get("receipt").get("recognitionVersion").longValue())
                        assertEquals(2L, applied.get("receipt").get("catalogVersion").longValue())
                        val current = checkNotNull(store.receipt(key))
                        assertEquals(SupporterReceiptState.APPLIED, current.state)
                        assertEquals(identity.rawPayloadSha256, current.rawPayloadSha256)
                        assertEquals(1L, current.recognitionVersion)
                        assertEquals(2L, current.catalogVersion)
                        assertEquals(baselineReceipt, store.receipt(baselineKey))
                        val completed = checkNotNull(journal.read(identity))
                        assertEquals(SupporterVerificationState.VERIFIED, completed.state)
                        assertEquals(1L, completed.attemptCount)
                        assertEquals(pending.runId, completed.runId)
                        val published = publicPage(context)
                        assertEquals(AfdianDurableHintOracle.finalPublic, published.body())
                        assertEquals(AfdianDurableHintOracle.finalEtag, published.headers().firstValue("ETag").orElseThrow())
                        Files.writeString(evidence.resolve("final-public.json"), published.body(), UTF_8, CREATE_NEW)
                        assertPublicPrivacy(published.body(), key)

                        val afterApplied = provider.invocation("replay-after-applied-no-provider-keys", 0) {
                            AfdianDurableHintCliProcess.replay(evidence, "replay-after-applied", database.endpoint,
                                namespace, key.eventId, quarantined.revision, requestId)
                        }
                        assertEquals(0, afterApplied.exit, afterApplied.stdout + afterApplied.stderr)
                        assertScope(afterApplied.body)
                        assertEquals("AFDIAN_VERIFICATION_REPLAY_ACCEPTED_LOCAL", afterApplied.body.get("outcome").stringValue())
                        assertEquals(acknowledgement, afterApplied.body.get("replay"))
                        assertIdentity(afterApplied.body.get("event"), identity)
                        assertEquals("APPLIED", afterApplied.body.get("ingressState").stringValue())
                        assertEquals("APPLIED", afterApplied.body.get("mappedReceipt").get("state").stringValue())
                        assertEquals("VERIFIED", afterApplied.body.get("verification").get("state").stringValue())
                        assertEquals(1L, afterApplied.body.get("verification").get("attemptCount").longValue())
                        assertEquals(completed, journal.read(identity))
                        assertEquals(durableAcknowledgement, journal.readReplay(identity, 6L, requestId))
                        assertEquals(current, store.receipt(key))
                        assertEquals(published.body(), publicPage(context).body())
                        provider.assertHealthy()
                        assertEquals(9, provider.requestCount(), "Only baseline3, three failed exact target lookups, and restored exact/latest/sponsor verification3 are allowed.")
                    }
                }
            }
        }
    }

    private fun processPass(directory: Path, endpoint: URI, provider: AfdianDurableHintProviderFixture, label: String): List<JsonNode> {
        val results = mutableListOf<JsonNode>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        val credentials = AfdianDurableHintCliProcess.Credentials(provider.endpoint,
            AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken)
        repeat(4) { page ->
            val result = provider.invocation("$label-${page + 1}") {
                AfdianDurableHintCliProcess.process(directory, "$label-${page + 1}", endpoint, namespace, cursor, credentials)
            }
            assertEquals(0, result.exit, result.stdout + result.stderr)
            assertScope(result.body)
            assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", result.body.get("outcome").stringValue())
            assertEquals("afdian", result.body.get("platform").stringValue())
            assertEquals(1, result.body.get("queryCount").intValue())
            assertTrue(result.body.get("evaluatedCount").intValue() in 0..1)
            val actual = result.body.get("results")
            assertTrue(actual.isArray)
            for (item in actual) results.add(item)
            val continuation = result.body.get("continuation")
            assertEquals(continuation.isNull, result.body.get("endOfPass").booleanValue())
            if (continuation.isNull) return results
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "The actual bounded page continuation must progress, including empty pages.")
        }
        error("The finite baseline/target fixture did not finish its bounded processing pass.")
    }

    private fun waitUntilDue(due: Long, limitSeconds: Long, evidence: Path) {
        val started = Instant.now()
        val deadline = System.nanoTime() + SECONDS.toNanos(limitSeconds)
        while (Instant.now().toEpochMilli() < due) {
            check(System.nanoTime() < deadline) { "The actual stored retry due time was not reached within its explicit wait bound." }
            Thread.sleep(25)
        }
        Files.writeString(evidence, json.writeValueAsString(mapOf(
            "recordedNextAttemptAtEpochMillis" to due, "startedUtc" to started.toString(),
            "endedUtc" to Instant.now().toString(), "waitLimitSeconds" to limitSeconds,
            "productClockOverride" to false, "journalReset" to false)) + "\n", UTF_8, CREATE_NEW)
    }

    private fun assertRaw(store: DynamoSupporterStore, identity: SupporterHintIdentity) {
        val original = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, store.ingress(identity.key))
        assertEquals(identity, original.hint.identity)
        assertArrayEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8), original.hint.rawPayloadBytes())
    }

    private fun assertIdentity(value: JsonNode, identity: SupporterHintIdentity) {
        assertEquals("afdian", value.get("platform").stringValue())
        assertEquals(identity.key.eventId, value.get("eventId").stringValue())
        assertEquals(identity.rawPayloadSha256, value.get("rawPayloadSha256").stringValue())
    }

    private fun assertScope(value: JsonNode) {
        assertTrue(value.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", value.get("authorization").stringValue())
        assertFalse(value.get("cloudDurabilityProven").booleanValue())
        assertFalse(value.get("paidWorkAuthorized").booleanValue())
    }

    private fun assertPublicPrivacy(body: String, key: SupporterEventKey) {
        for (private in listOf(key.eventId, AfdianDurableHintOracle.baselineEvent, AfdianDurableHintOracle.targetDigest,
            AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.verificationToken, AfdianDurableHintOracle.creator,
            "PRIVATE_", "CALLBACK_", "PROFILE_NAME_MUST_NOT_WIN", "rawPayload", "mappingDeclaration", "verification",
            "attemptCount", "recognitionVersion", "catalogVersion", "writerEpoch", "runId", "receipt", "replay")) {
            assertFalse(body.contains(private), "The public wall must not disclose private callback/provider/replay data.")
        }
    }

    companion object {
        private const val requestId = "33800000-0014-4000-8000-000000000001"
        private const val otherRequestId = "33800000-0014-4000-8000-000000000002"
        private val json = JsonMapper.builder().build()
    }
}
