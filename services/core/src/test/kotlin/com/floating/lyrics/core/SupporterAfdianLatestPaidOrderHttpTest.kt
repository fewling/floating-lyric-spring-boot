package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderHttpSupport as H
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderOracle as O
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderProviderFixture
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterIngressRecord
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

/** Real synthetic HTTP→signed provider→durable handoff→actual child R1/worker→public wall. */
@Tag("local-dynamodb")
class SupporterAfdianLatestPaidOrderHttpTest {
    @Test
    fun `latest paid order owns names and duration while renewals and late observations retain publication fences`() {
        val now = Instant.now()
        assertTrue(!now.isBefore(Instant.parse("2026-12-01T00:00:00Z")) && now.isBefore(Instant.parse("2027-05-01T00:00:00Z")),
            "PREREQUISITE_ACTUAL_CLOCK_WINDOW: this literal duration oracle needs December1,2026≤now<May1,2027; never override business time.")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, O.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // DDL and the explicit empty head only, never fabricated business rows.
            val evidence = Files.createDirectory(database.artifacts.resolve("lp"))
            for (hint in O.hints) {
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
                    val context = provider.invocation("real-http-application-start", 0) { H.open(database.endpoint, provider.endpoint, clock) }
                    val acceptance = linkedMapOf<String, Any?>("synthetic" to true, "startedUtc" to now.toString(),
                        "businessClockOverride" to false, "clockObserverAlwaysDelegatesSystemUtc" to true,
                        "childClockNonuseDynamicallyObserved" to false, "completedStage" to "START",
                        "qualification" to "LOCAL_REAL_HTTP_SIGNED_PROVIDER_DYNAMO_CHILD_CLI_PUBLIC_WALL_NOT_LIVE_PROVIDER_OR_CLOUD")
                    try {
                        assertEquals(clock, context.getBean(Clock::class.java))
                        store.initializeSynthetic(writerEpoch = 1)
                        for (hint in O.hints) assertNull(store.ingress(hint.key))
                        H.client().use { http ->
                            val empty = H.get(http, context, evidence, "e0")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, H.json.readTree(empty.body()).get("items").size())

                            // FIRST RED must be the real public name+duration, not request framing/count or a new API symbol.
                            val admittedA = provider.invocation("A-authenticated-exact-hint-provider-verification") {
                                H.post(http, context, evidence, "a0", O.a)
                            }
                            assertEquals(200, admittedA.statusCode(), "Existing valid exact+sponsor verification is a prerequisite, not the intended RED.")
                            assertEquals(0, admittedA.body().size)
                            val receivedA = received(store, O.a)
                            val mappedA = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(O.a.key))
                            val verifiedA = checkNotNull(verification.read(O.a.identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verifiedA.state)
                            assertEquals(mappedA.mappingDeclarationSha256, verifiedA.mappingDeclarationSha256)
                            assertNull(recovery.read(receivedA))
                            assertArrayEquals(empty.body(), H.get(http, context, evidence, "a1").body(), "Mapped RECEIVED is not publication.")
                            val originalA = H.retainInbox(direct, evidence, "a-received", O.a)
                            recover(evidence, "ar", database.endpoint, provider, O.a, "APPLIED")
                            val publishedA = checkNotNull(store.receipt(O.a.key))
                            assertEquals(receivedA.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 1, catalogVersion = 1), publishedA)
                            val firstWall = H.get(http, context, evidence, "a2")
                            assertEquals(200, firstWall.statusCode())
                            val actualFirstRow = H.json.readTree(firstWall.body()).get("items").get(0)
                            acceptance["actualFirstPublicDisplayName"] = actualFirstRow.get("displayName").stringValue()
                            acceptance["actualFirstPublicActive"] = actualFirstRow.get("active").booleanValue()
                            acceptance["actualFirstProviderRequests"] = provider.requestCount()
                            acceptance["expectedFirstPublicDisplayName"] = "Renewed"
                            acceptance["expectedFirstPublicActive"] = true
                            acceptance["completedStage"] = "FIRST_PUBLIC_SEMANTIC_CHECKPOINT"
                            H.write(evidence.resolve("latest-paid-order-semantic-checkpoint.json"), acceptance)
                            assertEquals(listOf("Renewed", true),
                                listOf(actualFirstRow.get("displayName").stringValue(), actualFirstRow.get("active").booleanValue()),
                                "NEWEST_PAID_ORDER_MUST_OWN_NAME_AND_DURATION: older exact hint A must not override newest paid B or use one-month lapse.")
                            H.assertPublic(firstWall, O.publicB, O.etagB)
                            H.assertNotModified(H.get(http, context, evidence, "a3", O.etagB), O.etagB)

                            // Everything relying on the new prefix/provenance comes AFTER the semantic sentinel.
                            assertEquals(3, provider.requestCount())
                            assertEquals(1, provider.prefixCount())
                            assertArrayEquals(O.prefixB.toByteArray(UTF_8), H.retainedResponse(providerDirectory, 2, "/api/open/query-order"))
                            assertEquals(0L, originalA.expectedVersion)
                            assertSource(inspect(evidence, "ai", database.endpoint, provider, O.a), O.a, O.canonicalB)
                            H.retainCatalog(direct, evidence, "a", 1)
                            val appliedR1A = checkNotNull(recovery.read(publishedA))
                            assertEquals(SupporterRecoveryState.APPLIED, appliedR1A.state)
                            assertEquals(1L, appliedR1A.attemptCount)

                            // E is genuinely authenticated and mapped at version1 while B remains the provider's latest paid order.
                            val admittedE = provider.invocation("E-older-unseen-hint-observes-still-current-B", 3) {
                                H.post(http, context, evidence, "e1", O.e)
                            }
                            assertEquals(200, admittedE.statusCode())
                            assertEquals(0, admittedE.body().size)
                            val receivedE = received(store, O.e)
                            val mappedE = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(O.e.key))
                            val originalE = H.retainInbox(direct, evidence, "e-held", O.e)
                            assertEquals(1L, originalE.expectedVersion)
                            val verifiedE = checkNotNull(verification.read(O.e.identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verifiedE.state)
                            assertEquals(mappedE.mappingDeclarationSha256, verifiedE.mappingDeclarationSha256)
                            assertNull(recovery.read(receivedE))
                            assertSource(inspect(evidence, "ei", database.endpoint, provider, O.e), O.e, O.canonicalB)
                            H.assertPublic(H.get(http, context, evidence, "e2"), O.publicB, O.etagB)

                            // Provider-owned C changes the name/date and DOWNGRADES rank30→10; max-rank preservation is wrong.
                            provider.advance()
                            val admittedC = provider.invocation("C-renewal-authenticated-provider-state-advanced", 3) {
                                H.post(http, context, evidence, "c0", O.c)
                            }
                            assertEquals(200, admittedC.statusCode())
                            assertEquals(0, admittedC.body().size)
                            val receivedC = received(store, O.c)
                            val originalC = H.retainInbox(direct, evidence, "c-received", O.c)
                            assertEquals(1L, originalC.expectedVersion)
                            assertSource(inspect(evidence, "ci", database.endpoint, provider, O.c), O.c, O.canonicalC)
                            H.assertPublic(H.get(http, context, evidence, "c1"), O.publicB, O.etagB)
                            recover(evidence, "cr", database.endpoint, provider, O.c, "APPLIED")
                            val publishedC = checkNotNull(store.receipt(O.c.key))
                            assertEquals(receivedC.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 2, catalogVersion = 2), publishedC)
                            H.assertPublic(H.get(http, context, evidence, "c2"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "c3", O.etagC), O.etagC)
                            H.retainCatalog(direct, evidence, "c", 2)
                            acceptance["completedStage"] = "RENEWAL_C_PUBLISHED_VERSION2"

                            // E's old but verified declaration must stay version1/B; actual unchanged R1 fences it after C.
                            recover(evidence, "er", database.endpoint, provider, O.e, "QUARANTINED")
                            assertEquals(receivedE, store.receipt(O.e.key))
                            assertEquals(mappedE, store.ingress(O.e.key))
                            assertEquals(verifiedE, verification.read(O.e.identity))
                            H.assertSameDeclaration(originalE, H.retainInbox(direct, evidence, "e-quarantined", O.e))
                            val quarantinedE = checkNotNull(recovery.read(receivedE))
                            assertEquals(SupporterRecoveryState.QUARANTINED, quarantinedE.state)
                            assertEquals(SupporterRecoveryReason.PUBLICATION_CONFLICT, quarantinedE.reasonCode)
                            assertEquals("PUBLICATION_CONFLICT", checkNotNull(quarantinedE.alert).kind)
                            assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantinedE.alert).delivery)
                            assertEquals(1L, quarantinedE.attemptCount)
                            assertSource(inspect(evidence, "eqi", database.endpoint, provider, O.e), O.e, O.canonicalB)
                            H.assertPublic(H.get(http, context, evidence, "eq0"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "eq1", O.etagC), O.etagC)

                            // A previously unseen delayed D may map the current C at version2; it must not restore D's old name.
                            val admittedD = provider.invocation("D-delayed-unseen-hint-observes-current-C", 3) {
                                H.post(http, context, evidence, "d0", O.d)
                            }
                            assertEquals(200, admittedD.statusCode())
                            assertEquals(0, admittedD.body().size)
                            val receivedD = received(store, O.d)
                            val originalD = H.retainInbox(direct, evidence, "d-received", O.d)
                            assertEquals(2L, originalD.expectedVersion)
                            assertSource(inspect(evidence, "di", database.endpoint, provider, O.d), O.d, O.canonicalC)
                            H.assertPublic(H.get(http, context, evidence, "d1"), O.publicC, O.etagC)
                            val results = processPass(evidence, "w", database.endpoint, provider)
                            val resultD = results.single { it.get("eventId").stringValue() == O.d.event }
                            assertEquals(O.d.digest, resultD.get("rawPayloadSha256").stringValue())
                            assertTrue(resultD.get("originalIngressValidated").booleanValue())
                            assertEquals("APPLIED", resultD.get("outcome").stringValue())
                            assertEquals("APPLIED", resultD.get("recovery").get("state").stringValue())
                            assertEquals(1L, resultD.get("recovery").get("attemptCount").longValue())
                            val publishedD = checkNotNull(store.receipt(O.d.key))
                            assertEquals(receivedD.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 3, catalogVersion = 3), publishedD)
                            assertEquals(quarantinedE, recovery.read(receivedE))
                            H.assertPublic(H.get(http, context, evidence, "d2"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "d3", O.etagC), O.etagC)
                            H.retainCatalog(direct, evidence, "d", 3)

                            // Exact HTTP replay is dynamically clock/provider-free; actual child replay retains all durable fields.
                            val samplesBeforeReplay = clock.sampleCount()
                            val verifiedD = checkNotNull(verification.read(O.d.identity))
                            val appliedR1D = checkNotNull(recovery.read(publishedD))
                            for ((index, hint) in O.hints.withIndex()) {
                                val replay = provider.invocation("exact-http-replay-${hint.event.takeLast(1)}", 0) {
                                    H.post(http, context, evidence, "p$index", hint)
                                }
                                assertEquals(200, replay.statusCode())
                                assertEquals(0, replay.body().size)
                                assertEquals(samplesBeforeReplay, clock.sampleCount(), "Mapped exact HTTP replay must not sample even actual system time.")
                            }
                            recover(evidence, "dr", database.endpoint, provider, O.d, "APPLIED")
                            processPass(evidence, "n", database.endpoint, provider)
                            assertEquals(12, provider.requestCount())
                            assertEquals(4, provider.prefixCount())
                            assertEquals(samplesBeforeReplay, clock.sampleCount())
                            assertEquals(publishedA, store.receipt(O.a.key))
                            assertEquals(publishedC, store.receipt(O.c.key))
                            assertEquals(publishedD, store.receipt(O.d.key))
                            assertEquals(receivedE, store.receipt(O.e.key))
                            assertEquals(appliedR1A, recovery.read(publishedA))
                            assertEquals(quarantinedE, recovery.read(receivedE))
                            assertEquals(appliedR1D, recovery.read(publishedD))
                            assertEquals(verifiedA, verification.read(O.a.identity))
                            assertEquals(verifiedE, verification.read(O.e.identity))
                            assertEquals(verifiedD, verification.read(O.d.identity))
                            for ((hint, original) in listOf(O.a to originalA, O.e to originalE, O.c to originalC, O.d to originalD)) {
                                H.assertSameDeclaration(original, H.retainInbox(direct, evidence, "final-${hint.event.takeLast(1)}", hint))
                            }
                            assertSource(inspect(evidence, "dfi", database.endpoint, provider, O.d), O.d, O.canonicalC)
                            H.assertPublic(H.get(http, context, evidence, "f0"), O.publicC, O.etagC)
                            H.assertNotModified(H.get(http, context, evidence, "f1", O.etagC), O.etagC)
                            H.retainCatalog(direct, evidence, "final", 3)
                            provider.assertHealthy()
                            acceptance.putAll(mapOf("completedStage" to "FOUR_HINT_SEQUENCE_COMPLETE", "actualProviderRequests" to provider.requestCount(),
                                "actualPrefixPages" to provider.prefixCount(), "actualHttpClockSamplesBeforeReplay" to samplesBeforeReplay,
                                "actualHttpClockSamplesAfterReplay" to clock.sampleCount(), "actualRenewalRecognitionVersion" to publishedC.recognitionVersion,
                                "actualRenewalCatalogVersion" to publishedC.catalogVersion, "actualLateRecognitionVersion" to publishedD.recognitionVersion,
                                "actualLateCatalogVersion" to publishedD.catalogVersion, "staleVerifiedEQuarantined" to true,
                                "staleEReason" to checkNotNull(quarantinedE.reasonCode).name, "finalPublicBodySha256" to H.sha256(O.publicC.toByteArray(UTF_8)),
                                "finalEtag" to O.etagC, "originalHintDigests" to O.hints.associate { it.event to it.digest }))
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
                            H.write(evidence.resolve("latest-paid-order-acceptance.json"), acceptance)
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
        hint: O.Hint, expected: String): JsonNode {
        val result = provider.invocation("$label-real-existing-r1-no-provider", 0) {
            AfdianDurableHintCliProcess.recover(directory, label, endpoint, O.namespace, hint.event)
        }
        H.assertNaturalExit(result)
        assertEquals("RECOVERY_LOCAL", result.body.get("outcome").stringValue())
        assertEquals(expected, result.body.get("recovery").get("state").stringValue())
        assertEquals(1L, result.body.get("recovery").get("attemptCount").longValue())
        return result.body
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
    private fun assertSource(inspection: JsonNode, hint: O.Hint, canonical: String) {
        val expected = H.json.readTree("{\"schemaVersion\":1,\"policy\":\"NEWEST_VERIFIED_PAID_ORDER_PREFIX\",\"hintedOrderId\":\"${hint.event}\",\"canonicalOrderId\":\"$canonical\",\"canonicalOrderPage\":1}")
        assertEquals(expected, inspection.get("source"), "Private operator source must retain original hint and selected canonical order.")
    }
    private fun processPass(directory: Path, label: String, endpoint: URI, provider: AfdianLatestPaidOrderProviderFixture): List<JsonNode> {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val results = mutableListOf<JsonNode>()
        repeat(6) { page ->
            val result = provider.invocation("$label-normal-bounded-worker-${page + 1}", 0) {
                AfdianDurableHintCliProcess.process(directory, "$label${page + 1}", endpoint, O.namespace, cursor,
                    AfdianDurableHintCliProcess.Credentials(provider.endpoint, O.creator, O.apiToken))
            }
            H.assertNaturalExit(result)
            val body = result.body
            assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", body.get("outcome").stringValue())
            assertEquals(1, body.get("queryCount").intValue())
            assertTrue(body.get("evaluatedCount").intValue() in 0..1)
            assertEquals(body.get("results").size(), body.get("returnedCount").intValue())
            assertFalse(body.get("absenceProvesRollback").booleanValue())
            results.addAll(body.get("results").toList())
            val continuation = body.get("continuation")
            assertEquals(continuation.isNull, body.get("endOfPass").booleanValue())
            if (continuation.isNull) return results
            cursor = continuation.stringValue()
            assertTrue(seen.add(checkNotNull(cursor)), "Follow actual discovery continuation, including empty pages; never manually select D.")
        }
        error("The finite four-event namespace did not finish its normal bounded pass.")
    }
}
