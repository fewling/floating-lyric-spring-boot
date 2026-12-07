package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderHttpSupport as H
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderOracle as O
import com.floating.lyrics.core.supporters.AfdianLatestPaidOrderProviderFixture
import com.floating.lyrics.core.supporters.AfdianOrderPageBoundaryOracle as P
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterIngressRecord
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterVerificationState
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Added acceptance coverage, not a new selection policy: real signed HTTP, durable handoff, child R1 and public read. */
@Tag("local-dynamodb")
class SupporterAfdianOrderPageBoundaryHttpTest {
    @Test
    fun `first paid target on the second order page reaches the same public wall and exact replay is provider free`() {
        val now = Instant.now()
        assertTrue(!now.isBefore(Instant.parse("2026-12-01T00:00:00Z")) && now.isBefore(Instant.parse("2027-05-01T00:00:00Z")),
            "PREREQUISITE_ACTUAL_CLOCK_WINDOW: retained public B is active for December1,2026<=now<May1,2027; never override business time.")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, O.namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("op2"))
            Files.writeString(evidence.resolve("original-callback.json"), O.a.callback, UTF_8, CREATE_NEW)
            assertEquals(O.a.digest, H.sha256(O.a.callback.toByteArray(UTF_8)))
            val providerDirectory = Files.createDirectory(evidence.resolve("v"))
            AfdianLatestPaidOrderProviderFixture(providerDirectory, P.pages).use { provider ->
                val direct = LocalSupporterDynamoClient.connect(database.endpoint)
                DynamoSupporterStore(direct, settings).use { store ->
                    val clock = H.ObservingSystemClock()
                    val context = provider.invocation("page2-real-http-start", 0) { H.open(database.endpoint, provider.endpoint, clock) }
                    val acceptance = linkedMapOf<String, Any?>("synthetic" to true, "startedUtc" to now.toString(),
                        "businessClockOverride" to false, "completedStage" to "START", "behaviorChecksPassed" to false,
                        "qualification" to "LOCAL_REAL_SIGNED_HTTP_TWO_ORDER_PAGES_DYNAMO_CHILD_CLI_PUBLIC_READ_NOT_PROVIDER_OR_CLOUD")
                    try {
                        store.initializeSynthetic(writerEpoch = 1)
                        assertNull(store.ingress(O.a.key))
                        assertNull(store.receipt(O.a.key))
                        H.client().use { http ->
                            val empty = H.get(http, context, evidence, "e0")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, H.json.readTree(empty.body()).get("items").size())

                            val admitted = provider.invocation("page2-authenticated-hint-two-prefix-pages-sponsor", 4) {
                                H.post(http, context, evidence, "a0", O.a)
                            }
                            assertEquals(200, admitted.statusCode())
                            assertEquals(0, admitted.body().size)
                            assertEquals(4, provider.requestCount())
                            assertEquals(1, provider.prefixCount()) // First-page requests only; page2 is checked independently below.
                            assertArrayEquals(P.firstPage.toByteArray(UTF_8), H.retainedResponse(providerDirectory, 2, "/api/open/query-order"))
                            assertArrayEquals(P.secondPage.toByteArray(UTF_8), H.retainedResponse(providerDirectory, 3, "/api/open/query-order"))
                            assertEquals("{\"page\":1}", H.json.readTree(Files.readAllBytes(providerDirectory.resolve("2-request.json"))).get("params").stringValue())
                            assertEquals("{\"page\":2}", H.json.readTree(Files.readAllBytes(providerDirectory.resolve("3-request.json"))).get("params").stringValue())
                            assertEquals("/api/open/query-sponsor", H.json.readTree(Files.readAllBytes(providerDirectory.resolve("4-request.json"))).get("target").stringValue())

                            val mapped = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, store.ingress(O.a.key))
                            val received = checkNotNull(store.receipt(O.a.key))
                            assertEquals(SupporterReceiptState.RECEIVED, received.state)
                            assertEquals(O.a.digest, received.rawPayloadSha256)
                            assertNull(received.recognitionVersion)
                            assertNull(received.catalogVersion)
                            val verified = checkNotNull(store.verificationJournal().read(O.a.identity))
                            assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                            assertEquals(1L, verified.attemptCount)
                            assertEquals(mapped.mappingDeclarationSha256, verified.mappingDeclarationSha256)
                            val original = H.retainInbox(direct, evidence, "received", O.a)
                            assertEquals(0L, original.expectedVersion)
                            assertArrayEquals(empty.body(), H.get(http, context, evidence, "a1").body(),
                                "A mapped VERIFIED hint is not an APPLIED public publication.")

                            val inspected = provider.invocation("page2-private-inspection-no-provider", 0) {
                                AfdianDurableHintCliProcess.inspect(evidence, "ai", database.endpoint, O.namespace, O.a.event)
                            }
                            H.assertNaturalExit(inspected)
                            assertEquals("AFDIAN_VERIFICATION_LOCAL", inspected.body.get("outcome").stringValue())
                            val expectedSource = H.json.readTree("{\"schemaVersion\":1,\"policy\":\"NEWEST_VERIFIED_PAID_ORDER_PREFIX\",\"hintedOrderId\":\"${O.a.event}\",\"canonicalOrderId\":\"${O.canonicalB}\",\"canonicalOrderPage\":2}")
                            assertEquals(expectedSource, inspected.body.get("source"))
                            acceptance["completedStage"] = "PAGE2_DURABLE_MAPPING_INSPECTED"

                            val recovered = provider.invocation("page2-real-existing-r1-no-provider", 0) {
                                AfdianDurableHintCliProcess.recover(evidence, "ar", database.endpoint, O.namespace, O.a.event)
                            }
                            H.assertNaturalExit(recovered)
                            assertEquals("RECOVERY_LOCAL", recovered.body.get("outcome").stringValue())
                            assertEquals("APPLIED", recovered.body.get("recovery").get("state").stringValue())
                            assertEquals(1L, recovered.body.get("recovery").get("attemptCount").longValue())
                            assertEquals(received.copy(state = SupporterReceiptState.APPLIED, recognitionVersion = 1, catalogVersion = 1), store.receipt(O.a.key))
                            H.assertPublic(H.get(http, context, evidence, "a2"), O.publicB, O.etagB)
                            H.assertNotModified(H.get(http, context, evidence, "a3", O.etagB), O.etagB)
                            H.retainCatalog(direct, evidence, "published", 1)

                            val samples = clock.sampleCount()
                            val replay = provider.invocation("page2-exact-mapped-http-replay-no-provider", 0) {
                                H.post(http, context, evidence, "a4", O.a)
                            }
                            assertEquals(200, replay.statusCode())
                            assertEquals(0, replay.body().size)
                            assertEquals(samples, clock.sampleCount(), "Mapped exact replay must not sample time or verify the provider again.")
                            assertEquals(4, provider.requestCount())
                            H.assertSameDeclaration(original, H.retainInbox(direct, evidence, "replayed", O.a))
                            assertEquals(verified, store.verificationJournal().read(O.a.identity))
                            H.assertPublic(H.get(http, context, evidence, "a5"), O.publicB, O.etagB)
                            acceptance["completedStage"] = "PAGE2_PUBLIC_B_AND_EXACT_REPLAY_COMPLETE"
                            acceptance["actualProviderRequests"] = provider.requestCount()
                            acceptance["canonicalOrderPage"] = 2
                            acceptance["behaviorChecksPassed"] = true
                        }
                    } finally {
                        try { context.close() }
                        finally {
                            acceptance["contextActiveAfterClose"] = context.isActive
                            acceptance["endedUtc"] = Instant.now().toString()
                            H.write(evidence.resolve("order-page2-acceptance.json"), acceptance)
                            assertFalse(context.isActive)
                        }
                    }
                }
            }
        }
    }
}
