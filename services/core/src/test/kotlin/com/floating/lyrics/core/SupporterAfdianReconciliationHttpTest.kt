package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderHttpSupport as H
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderOracle as O
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderProviderFixture
import com.floating.lyrics.core.supporters.AfdianReconciliationCliProcess
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterIngressRecord
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryReason
import com.floating.lyrics.core.supporters.SupporterRecoveryState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterVerificationState
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Clock
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/** Actual older-first publication, immutable conflict, fresh provider observation and existing R1 recovery. */
@Tag("local-dynamodb")
class SupporterAfdianReconciliationHttpTest {
    @Test
    fun `older publication first converges through a fresh immutable observation without rebasing quarantined newer event`() {
        val now = Instant.now()
        assertTrue(!now.isBefore(Instant.parse("2026-12-01T00:00:00Z")) && now.isBefore(Instant.parse("2027-05-01T00:00:00Z")),
            "PREREQUISITE_ACTUAL_CLOCK_WINDOW: literal public oracle needs December1,2026≤now<May1,2027; never override business time.")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, O.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Explicit empty head/DDL only, never fabricated business rows.
            val evidence = Files.createDirectory(database.artifacts.resolve("rr"))
            for (hint in listOf(O.a, O.e, O.c)) {
                Files.writeString(evidence.resolve("${hint.event.takeLast(1)}-original-callback.json"), hint.callback, UTF_8, CREATE_NEW)
                assertEquals(hint.digest, H.sha256(hint.callback.toByteArray(UTF_8)))
            }
            val providerDirectory = Files.createDirectory(evidence.resolve("v"))
            AfdianLatestPaidOrderProviderFixture(providerDirectory).use { provider ->
                val direct = LocalSupporterDynamoClient.connect(database.endpoint)
                DynamoSupporterStore(direct, settings).use { store ->
                    val verification = store.verificationJournal()
                    val recovery = DynamoSupporterRecoveryJournal(direct, settings)
                    val clock = H.ObservingSystemClock()
                    val context = provider.invocation("real-http-start", 0) { H.open(database.endpoint, provider.endpoint, clock) }
                    val acceptance = linkedMapOf<String, Any?>("synthetic" to true, "startedUtc" to now.toString(),
                        "businessClockOverride" to false, "clockObserverAlwaysDelegatesSystemUtc" to true,
                        "childClockNonuseDynamicallyObserved" to false, "completedStage" to "START",
                        "qualification" to "LOCAL_REAL_HTTP_SIGNED_PROVIDER_DYNAMO_CHILD_CLI_PUBLIC_WALL_NOT_LIVE_PROVIDER_OR_CLOUD")
                    try {
                        assertEquals(clock, context.getBean(Clock::class.java))
                        store.initializeSynthetic(writerEpoch = 1)
                        for (hint in listOf(O.a, O.e, O.c)) assertNull(store.ingress(hint.key))
                        H.client().use { http ->
                            val empty = H.get(http, context, evidence, "e0")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, H.json.readTree(empty.body()).get("items").size())

                            // Establish genuine B/version1 through the authenticated callback and actual child R1.
                            val admittedA = provider.invocation("A-observes-canonical-B", 3) {
                                H.post(http, context, evidence, "a0", O.a)
                            }
                            assertEquals(200, admittedA.statusCode())
                            assertEquals(0, admittedA.body().size)
                            val receivedA = received(store, O.a)
                            val originalA = H.retainInbox(direct, evidence, "a-received", O.a)
                            assertEquals(0L, originalA.expectedVersion)
                            assertArrayEquals(empty.body(), H.get(http, context, evidence, "a1").body())
                            recover(evidence, "ar", database.endpoint, provider, O.a, "APPLIED")
                            val publishedA = checkNotNull(store.receipt(O.a.key))
                            assertEquals(receivedA.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 1, catalogVersion = 1), publishedA)
                            H.assertPublic(H.get(http, context, evidence, "a2"), O.publicB, O.etagB)

                            // Hold E/B and C/C at the same genuine version1 baseline, then publish the older E first.
                            val admittedE = provider.invocation("E-mapped-B-held-at-version1", 3) {
                                H.post(http, context, evidence, "e1", O.e)
                            }
                            assertEquals(200, admittedE.statusCode())
                            assertEquals(0, admittedE.body().size)
                            val receivedE = received(store, O.e)
                            val originalE = H.retainInbox(direct, evidence, "e-held", O.e)
                            assertEquals(1L, originalE.expectedVersion)
                            assertNull(recovery.read(receivedE))
                            provider.advance()
                            val admittedC = provider.invocation("C-mapped-C-held-at-version1", 3) {
                                H.post(http, context, evidence, "c0", O.c)
                            }
                            assertEquals(200, admittedC.statusCode())
                            assertEquals(0, admittedC.body().size)
                            val receivedC = received(store, O.c)
                            val mappedC = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(O.c.key))
                            val originalC = H.retainInbox(direct, evidence, "c-held", O.c)
                            assertEquals(1L, originalC.expectedVersion)
                            val verifiedC = checkNotNull(verification.read(O.c.identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verifiedC.state)
                            assertEquals(mappedC.mappingDeclarationSha256, verifiedC.mappingDeclarationSha256)
                            assertNull(recovery.read(receivedC))
                            H.assertPublic(H.get(http, context, evidence, "c1"), O.publicB, O.etagB)
                            recover(evidence, "er", database.endpoint, provider, O.e, "APPLIED")
                            val publishedE = checkNotNull(store.receipt(O.e.key))
                            assertEquals(receivedE.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 2, catalogVersion = 2), publishedE)
                            val appliedE = checkNotNull(recovery.read(publishedE))
                            val appliedMappingE = store.ingress(O.e.key)
                            H.assertPublic(H.get(http, context, evidence, "e2"), O.publicB, O.etagB)
                            H.retainCatalog(direct, evidence, "e", 2)

                            // This is a genuine existing publication conflict, not a test-written quarantine.
                            recover(evidence, "cr", database.endpoint, provider, O.c, "QUARANTINED")
                            val quarantinedC = checkNotNull(recovery.read(receivedC))
                            assertEquals(SupporterRecoveryState.QUARANTINED, quarantinedC.state)
                            assertEquals(SupporterRecoveryReason.PUBLICATION_CONFLICT, quarantinedC.reasonCode)
                            assertEquals(2L, quarantinedC.revision)
                            assertEquals(1L, quarantinedC.attemptCount)
                            assertEquals("PUBLICATION_CONFLICT", checkNotNull(quarantinedC.alert).kind)
                            assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantinedC.alert).delivery)
                            assertEquals(receivedC, store.receipt(O.c.key))
                            assertEquals(mappedC, store.ingress(O.c.key))
                            assertEquals(verifiedC, verification.read(O.c.identity))
                            H.assertSameDeclaration(originalC, H.retainInbox(direct, evidence, "c-quarantined", O.c))
                            H.assertPublic(H.get(http, context, evidence, "q0"), O.publicB, O.etagB)
                            acceptance["completedStage"] = "OLDER_E_APPLIED2_NEWER_C_PUBLICATION_CONFLICT2"

                            val requestId = "33800022-0000-4000-8000-000000000001"
                            val observationEvent = "afdian-reconciliation:$requestId"
                            val observationRaw = """{"schemaVersion":1,"synthetic":true,"kind":"AFDIAN_RECONCILIATION_OBSERVATION","requestId":"33800022-0000-4000-8000-000000000001","writerEpoch":1,"original":{"platform":"afdian","eventId":"synthetic-order-338-lp-C","rawPayloadSha256":"b3a4342b192add9f3d934f36579937320743a4babf07f973a2247b44769d87cd"},"expectedRecoveryRevision":2}"""
                            val observation = O.Hint(observationEvent, observationRaw, observationDigest)
                            assertEquals(observationDigest, H.sha256(observationRaw.toByteArray(UTF_8)))
                            assertNull(store.ingress(observation.key))
                            // FIRST RED is the actual unimplemented CLI outcome; no new production symbol is compiled here.
                            val reconciled = provider.invocation("fresh-immutable-C-observation-with-current-baseline") {
                                AfdianReconciliationCliProcess.reconcile(evidence, "rr", database.endpoint, provider.endpoint,
                                    O.c.event, O.c.digest, quarantinedC.revision, requestId)
                            }
                            acceptance["actualReconciliationExit"] = reconciled.exit
                            acceptance["actualReconciliationOutcome"] = reconciled.body.get("outcome").stringValue()
                            acceptance["actualProviderRequestsAtCommandCheckpoint"] = provider.requestCount()
                            H.write(evidence.resolve("reconciliation-command-checkpoint.json"), acceptance)
                            assertEquals("AFDIAN_RECONCILIATION_LOCAL", reconciled.body.get("outcome").stringValue(),
                                "AFDIAN_RECONCILIATION_COMMAND_MISSING: a fresh fenced immutable observation must converge after older-first publication; the quarantined original cannot be rebased.")
                            H.assertNaturalExit(reconciled)
                            assertEquals("OBSERVATION", reconciled.body.get("status").stringValue())
                            assertTrue(reconciled.body.get("thisInvocationIntakeAttempted").booleanValue())
                            assertFalse(reconciled.body.get("absenceProvesRollback").booleanValue())
                            assertEquals("APPLIED", reconciled.body.get("recovery").get("state").stringValue())
                            assertEquals(1L, reconciled.body.get("recovery").get("attemptCount").longValue())
                            val observationReceipt = checkNotNull(store.receipt(observation.key))
                            assertEquals(SupporterEventReceipt(observation.key, observationDigest, SupporterReceiptState.APPLIED, 3, 3), observationReceipt)
                            assertReceipt(reconciled.body.get("observation"), observationReceipt)
                            val mappedObservation = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(observation.key))
                            val originalObservation = H.retainInbox(direct, evidence, "o-applied", observation)
                            assertEquals(2L, originalObservation.expectedVersion)
                            val observationRecovery = checkNotNull(recovery.read(observationReceipt))
                            assertEquals(SupporterRecoveryState.APPLIED, observationRecovery.state)
                            assertEquals(1L, observationRecovery.attemptCount)
                            assertEquals(12, provider.requestCount())
                            assertEquals(4, provider.prefixCount())
                            H.assertPublic(H.get(http, context, evidence, "r0"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "r1", O.etagC), O.etagC)
                            H.retainCatalog(direct, evidence, "r", 3)

                            val inspectedObservation = inspect(evidence, "oi", database.endpoint, provider, observation)
                            assertEquals(H.json.readTree(observationRaw), inspectedObservation.get("reconciliation"))
                            assertEquals(H.json.readTree("""{"schemaVersion":1,"policy":"NEWEST_VERIFIED_PAID_ORDER_PREFIX","hintedOrderId":"synthetic-order-338-lp-C","canonicalOrderId":"synthetic-order-338-lp-C","canonicalOrderPage":1}"""),
                                inspectedObservation.get("source"), "Reconciliation provenance binds the original hint, not the synthetic observation event key.")
                            val mappingJson = H.json.readTree(originalObservation.declaration)
                            assertEquals(H.json.readTree(observationRaw), mappingJson.get("_afdianReconciliation"))

                            // Existing exact request is provider-free and must return the persisted winning observation/R1.
                            val replay = provider.invocation("exact-observation-request-replay", 0) {
                                AfdianReconciliationCliProcess.reconcile(evidence, "rp", database.endpoint, provider.endpoint,
                                    O.c.event, O.c.digest, quarantinedC.revision, requestId)
                            }
                            H.assertNaturalExit(replay)
                            assertEquals("AFDIAN_RECONCILIATION_LOCAL", replay.body.get("outcome").stringValue())
                            assertEquals("OBSERVATION", replay.body.get("status").stringValue())
                            assertFalse(replay.body.get("thisInvocationIntakeAttempted").booleanValue())
                            assertFalse(replay.body.get("absenceProvesRollback").booleanValue())
                            assertReceipt(replay.body.get("observation"), observationReceipt)
                            assertEquals(reconciled.body.get("recovery"), replay.body.get("recovery"))

                            // Durable exact replay must not eagerly require provider configuration at parse/construction time.
                            val replayWithoutProvider = provider.invocation("exact-observation-request-replay-provider-config-absent", 0) {
                                AfdianReconciliationCliProcess.reconcile(evidence, "rn", database.endpoint, provider.endpoint,
                                    O.c.event, O.c.digest, quarantinedC.revision, requestId, configureProvider = false)
                            }
                            H.assertNaturalExit(replayWithoutProvider)
                            assertEquals("AFDIAN_RECONCILIATION_LOCAL", replayWithoutProvider.body.get("outcome").stringValue())
                            assertEquals("OBSERVATION", replayWithoutProvider.body.get("status").stringValue())
                            assertFalse(replayWithoutProvider.body.get("thisInvocationIntakeAttempted").booleanValue())
                            assertFalse(replayWithoutProvider.body.get("absenceProvesRollback").booleanValue())
                            assertReceipt(replayWithoutProvider.body.get("observation"), observationReceipt)
                            assertEquals(reconciled.body.get("recovery"), replayWithoutProvider.body.get("recovery"))
                            val replayEnvironment = H.json.readTree(Files.readAllBytes(replayWithoutProvider.artifacts.resolve("environment-keys.json")))
                            val actualEnvironmentKeys = replayEnvironment.get("keysOnly").toList().map { it.stringValue() }
                            for (key in listOf("LOCAL_AFDIAN_PROVIDER_ENDPOINT", "LOCAL_AFDIAN_CREATOR_USER_ID", "LOCAL_AFDIAN_API_TOKEN")) {
                                assertFalse(actualEnvironmentKeys.contains(key), "The actual replay child environment must omit all provider configuration.")
                            }
                            assertFalse(replayEnvironment.get("valuesRecorded").booleanValue())
                            assertEquals(12, provider.requestCount())
                            assertEquals(observationReceipt, store.receipt(observation.key))
                            assertEquals(observationRecovery, recovery.read(observationReceipt))
                            H.assertPublic(H.get(http, context, evidence, "n0"), O.publicC, O.etagC)
                            H.retainCatalog(direct, evidence, "n", 3)

                            // Same request id cannot silently adopt changed original digest, revision or writer epoch.
                            val changedRequests = listOf(Triple(O.a.digest, 2L, 1L), Triple(O.c.digest, 3L, 1L), Triple(O.c.digest, 2L, 2L))
                            for ((index, changed) in changedRequests.withIndex()) {
                                val conflict = provider.invocation("same-id-different-declaration-$index", 0) {
                                    AfdianReconciliationCliProcess.reconcile(evidence, "x$index", database.endpoint, provider.endpoint,
                                        O.c.event, changed.first, changed.second, requestId, changed.third)
                                }
                                assertConflict(conflict)
                            }
                            val stale = provider.invocation("new-id-stale-parent-recovery-revision", 0) {
                                AfdianReconciliationCliProcess.reconcile(evidence, "xs", database.endpoint, provider.endpoint,
                                    O.c.event, O.c.digest, 1, "33800022-0000-4000-8000-000000000002")
                            }
                            assertConflict(stale)
                            val staleKey = SupporterEventKey(SupporterPlatform.AFDIAN,
                                "afdian-reconciliation:33800022-0000-4000-8000-000000000002")
                            assertNull(store.ingress(staleKey), "A stale pre-intake parent is rejected before provider I/O or observation admission.")

                            val alreadyApplied = provider.invocation("original-already-applied-no-fake-observation", 0) {
                                AfdianReconciliationCliProcess.reconcile(evidence, "ap", database.endpoint, provider.endpoint,
                                    O.a.event, O.a.digest, 2, "33800022-0000-4000-8000-000000000003")
                            }
                            H.assertNaturalExit(alreadyApplied)
                            assertEquals("AFDIAN_RECONCILIATION_LOCAL", alreadyApplied.body.get("outcome").stringValue())
                            assertEquals("ORIGINAL_ALREADY_APPLIED", alreadyApplied.body.get("status").stringValue())
                            assertFalse(alreadyApplied.body.get("thisInvocationIntakeAttempted").booleanValue())
                            assertFalse(alreadyApplied.body.get("absenceProvesRollback").booleanValue())
                            assertTrue(alreadyApplied.body.get("observation").isNull)
                            assertReceipt(alreadyApplied.body.get("originalReceipt"), publishedA)
                            val appliedKey = SupporterEventKey(SupporterPlatform.AFDIAN,
                                "afdian-reconciliation:33800022-0000-4000-8000-000000000003")
                            assertNull(store.ingress(appliedKey))

                            // None of these operations rewrites original C's RECEIVED/raw/mapping/verification/quarantine.
                            assertEquals(receivedC, store.receipt(O.c.key))
                            assertEquals(mappedC, store.ingress(O.c.key))
                            assertEquals(verifiedC, verification.read(O.c.identity))
                            assertEquals(quarantinedC, recovery.read(receivedC))
                            assertEquals(publishedE, store.receipt(O.e.key))
                            assertEquals(appliedMappingE, store.ingress(O.e.key))
                            assertEquals(appliedE, recovery.read(publishedE))
                            assertEquals(publishedA, store.receipt(O.a.key))
                            assertEquals(observationReceipt, store.receipt(observation.key))
                            assertEquals(mappedObservation, store.ingress(observation.key))
                            assertEquals(observationRecovery, recovery.read(observationReceipt))
                            for ((hint, original) in listOf(O.a to originalA, O.e to originalE, O.c to originalC, observation to originalObservation)) {
                                H.assertSameDeclaration(original, H.retainInbox(direct, evidence, "final-${hint.event.takeLast(1)}", hint))
                            }
                            H.assertPublic(H.get(http, context, evidence, "f0"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "f1", O.etagC), O.etagC)
                            H.retainCatalog(direct, evidence, "final", 3)
                            val finalSnapshot = Files.readString(evidence.resolve("final-stored-snapshot.json"), UTF_8)
                            for (private in listOf("_afdianReconciliation", "AFDIAN_RECONCILIATION_OBSERVATION", requestId, observationEvent)) {
                                assertFalse(finalSnapshot.contains(private), "Stored public projection disclosed the private reconciliation request.")
                            }
                            assertEquals(12, provider.requestCount())
                            assertEquals(4, provider.prefixCount())
                            provider.assertHealthy()
                            acceptance.putAll(mapOf("completedStage" to "FRESH_OBSERVATION_PUBLISHED3_ORIGINAL_C_UNCHANGED",
                                "actualProviderRequests" to provider.requestCount(), "actualPrefixPages" to provider.prefixCount(),
                                "originalNewerEventQuarantinedRevision" to quarantinedC.revision,
                                "actualObservationRecognitionVersion" to observationReceipt.recognitionVersion,
                                "actualObservationCatalogVersion" to observationReceipt.catalogVersion,
                                "exactReplayWithoutProviderConfiguration" to true,
                                "requestId" to requestId, "observationEventId" to observation.event, "observationRawSha256" to observation.digest,
                                "finalPublicBodySha256" to H.sha256(O.publicC.toByteArray(UTF_8)), "finalEtag" to O.etagC,
                                "originalCDeclarationSha256" to originalC.declarationSha256,
                                "observationDeclarationSha256" to originalObservation.declarationSha256))
                        }
                    } catch (failure: Throwable) {
                        acceptance["failureClass"] = failure.javaClass.name
                        acceptance["failureMessage"] = failure.message?.take(2048)
                        throw failure
                    } finally {
                        try { context.close() }
                        finally {
                            acceptance["contextActiveAfterClose"] = context.isActive
                            acceptance["endedUtc"] = Instant.now().toString()
                            H.write(evidence.resolve("reconciliation-acceptance.json"), acceptance)
                            check(!context.isActive)
                        }
                    }
                }
            }
        }
    }

    private fun received(store: DynamoSupporterStore, hint: O.Hint): SupporterEventReceipt = checkNotNull(store.receipt(hint.key)).also {
        assertEquals(SupporterReceiptState.RECEIVED, it.state)
        assertEquals(hint.digest, it.rawPayloadSha256)
        assertNull(it.recognitionVersion)
        assertNull(it.catalogVersion)
    }

    private fun recover(directory: Path, label: String, endpoint: URI, provider: AfdianLatestPaidOrderProviderFixture,
        hint: O.Hint, expected: String) {
        val result = provider.invocation("$label-real-existing-r1-no-provider", 0) {
            AfdianDurableHintCliProcess.recover(directory, label, endpoint, O.namespace, hint.event)
        }
        H.assertNaturalExit(result)
        assertEquals("RECOVERY_LOCAL", result.body.get("outcome").stringValue())
        assertEquals(expected, result.body.get("recovery").get("state").stringValue())
        assertEquals(1L, result.body.get("recovery").get("attemptCount").longValue())
    }

    private fun inspect(directory: Path, label: String, endpoint: URI, provider: AfdianLatestPaidOrderProviderFixture,
        hint: O.Hint): JsonNode {
        val result = provider.invocation("$label-real-operator-inspection-no-provider", 0) {
            AfdianDurableHintCliProcess.inspect(directory, label, endpoint, O.namespace, hint.event)
        }
        H.assertNaturalExit(result)
        assertEquals("AFDIAN_VERIFICATION_LOCAL", result.body.get("outcome").stringValue())
        assertEquals(hint.event, result.body.get("event").get("eventId").stringValue())
        assertEquals(hint.digest, result.body.get("event").get("rawPayloadSha256").stringValue())
        return result.body
    }

    private fun assertReceipt(actual: JsonNode, expected: SupporterEventReceipt) {
        assertEquals(expected.key.platform.wireName, actual.get("platform").stringValue())
        assertEquals(expected.key.eventId, actual.get("eventId").stringValue())
        assertEquals(expected.rawPayloadSha256, actual.get("rawPayloadSha256").stringValue())
        assertEquals(expected.state.name, actual.get("state").stringValue())
        assertEquals(checkNotNull(expected.recognitionVersion), actual.get("recognitionVersion").longValue())
        assertEquals(checkNotNull(expected.catalogVersion), actual.get("catalogVersion").longValue())
    }

    private fun assertConflict(result: AfdianDurableHintCliProcess.Result) {
        assertEquals(3, result.exit, result.stdout + result.stderr)
        assertEquals("OPERATION_CONFLICT", result.body.get("outcome").stringValue())
        val receipt = H.json.readTree(Files.readAllBytes(result.artifacts.resolve("process-receipt.json")))
        assertEquals(3, receipt.get("exitCode").intValue())
        assertFalse(receipt.get("forcedStop").booleanValue())
        assertFalse(receipt.get("processAlive").booleanValue())
    }

    companion object {
        private const val observationDigest = "ae4933b55116653314a828c4e98c0b18d3edd78d72e389bf6fedc559b515ab29"
    }
}
