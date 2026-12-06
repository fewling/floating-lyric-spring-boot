package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianDurableHintCliProcess
import com.floating.lyrics.core.supporters.AfdianDurableHintOracle
import com.floating.lyrics.core.supporters.AfdianDurableHintProviderFixture
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Existing mapped-inbox compatibility only; no authenticated grant, actual provider or cloud claim. */
@Tag("local-dynamodb")
class SupporterAfdianLegacyMappedHintHttpTest {
    @Test
    fun `legacy mapped event at the original key limit remains inspectable and publishable without provider verification`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "x".repeat(758))
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key.eventId.toByteArray(UTF_8))
        assertEquals(1024, "event#afdian#$encoded".toByteArray(UTF_8).size)
        assertEquals(1024, "retry#afdian#$encoded".toByteArray(UTF_8).size)
        assertEquals(1025, "verify#afdian#$encoded".toByteArray(UTF_8).size)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val event = SyntheticMappedSupporterEvent(key, rawJson.toByteArray(UTF_8), recognition,
            expectedRecognitionVersion = 0L)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-legacy-mapped-hint"))
            AfdianDurableHintProviderFixture(Files.createDirectory(evidence.resolve("provider"))).use { provider ->
                DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { store ->
                    store.initializeSynthetic(writerEpoch = 1)
                    // An explicit legacy mapped fixture through the existing receipt seam.
                    // This is not new authenticated work, a raw-row seed, or a provider-derived grant.
                    val received = store.receive(event)
                    assertEquals(key, received.key)
                    assertEquals(rawDigest, received.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.RECEIVED, received.state)
                    assertNull(received.recognitionVersion)
                    assertNull(received.catalogVersion)
                    assertEquals(received, store.receipt(key))

                    startApplication(database.endpoint).use { context ->
                        val before = publicPage(context)
                        assertEquals(0, json.readTree(before.body()).get("items").size())
                        Files.writeString(evidence.resolve("public-before.json"), before.body(), UTF_8, CREATE_NEW)

                        val inspection = provider.invocation("legacy-mapped-inspection", 0) {
                            AfdianDurableHintCliProcess.inspect(evidence, "inspect-legacy-mapped", database.endpoint,
                                namespace, key.eventId)
                        }
                        assertEquals(0, inspection.exit,
                            "LEGACY_MAPPED_HINT_INSPECTION: an original mapped key must not require a longer verification key. " +
                                inspection.stdout + inspection.stderr)
                        assertScope(inspection.body)
                        assertEquals("AFDIAN_VERIFICATION_LOCAL", inspection.body.get("outcome").stringValue())
                        assertEquals("RECEIVED", inspection.body.get("ingressState").stringValue())
                        assertIdentity(inspection.body.get("event"), key)
                        assertTrue(inspection.body.get("verification").isNull,
                            "A legacy mapped event has no verification admission, not a fabricated zero-attempt journal.")
                        val original = inspection.body.get("mappedReceipt")
                        assertIdentity(original, key)
                        assertEquals("RECEIVED", original.get("state").stringValue())
                        assertTrue(original.get("recognitionVersion").isNull)
                        assertTrue(original.get("catalogVersion").isNull)
                        assertEquals(received, store.receipt(key))

                        val nonReplayable = provider.invocation("legacy-mapped-replay-conflict", 0) {
                            AfdianDurableHintCliProcess.replay(evidence, "replay-legacy-mapped", database.endpoint,
                                namespace, key.eventId, 1L, "33800000-0014-4000-8000-000000000003")
                        }
                        assertEquals(3, nonReplayable.exit,
                            "NON_REPLAYABLE_LEGACY_VERIFICATION_CONFLICT: an unrepresentable verification key cannot have a replay declaration. " +
                                nonReplayable.stdout + nonReplayable.stderr)
                        assertScope(nonReplayable.body)
                        assertEquals("OPERATION_CONFLICT", nonReplayable.body.get("outcome").stringValue())
                        assertFalse(nonReplayable.body.has("replay"), "A structurally absent verification journal cannot acknowledge replay.")
                        val unchangedReceipt = checkNotNull(store.receipt(key))
                        assertEquals(received, unchangedReceipt)
                        assertEquals(SupporterReceiptState.RECEIVED, unchangedReceipt.state)
                        assertNull(unchangedReceipt.recognitionVersion)
                        assertNull(unchangedReceipt.catalogVersion)
                        val afterRejection = publicPage(context)
                        assertEquals(before.body(), afterRejection.body())
                        assertEquals(before.headers().firstValue("ETag").orElseThrow(), afterRejection.headers().firstValue("ETag").orElseThrow())
                        Files.writeString(evidence.resolve("public-after-replay-rejection.json"), afterRejection.body(), UTF_8, CREATE_NEW)

                        val credentials = AfdianDurableHintCliProcess.Credentials(provider.endpoint,
                            AfdianDurableHintOracle.creator, AfdianDurableHintOracle.apiToken)
                        val processed = provider.invocation("legacy-mapped-processing", 0) {
                            AfdianDurableHintCliProcess.process(evidence, "process-legacy-mapped", database.endpoint,
                                namespace, null, credentials)
                        }
                        assertEquals(0, processed.exit, processed.stdout + processed.stderr)
                        assertScope(processed.body)
                        assertEquals("AFDIAN_PENDING_PROCESSING_LOCAL", processed.body.get("outcome").stringValue())
                        assertEquals("afdian", processed.body.get("platform").stringValue())
                        assertEquals(1, processed.body.get("queryCount").intValue())
                        assertEquals(1, processed.body.get("evaluatedCount").intValue())
                        assertEquals(1, processed.body.get("returnedCount").intValue())
                        assertEquals(processed.body.get("continuation").isNull, processed.body.get("endOfPass").booleanValue())
                        // The only mapped row is on the first real bounded page. No key-based selection is supplied.
                        val results = processed.body.get("results")
                        assertEquals(1, results.size())
                        val result = results.get(0)
                        assertIdentity(result, key)
                        assertTrue(result.get("originalIngressValidated").booleanValue())
                        assertEquals("APPLIED", result.get("outcome").stringValue())
                        assertTrue(result.get("verification").isNull)
                        assertEquals("APPLIED", result.get("recovery").get("state").stringValue())
                        assertEquals(1L, result.get("recovery").get("attemptCount").longValue())
                        val receipt = result.get("receipt")
                        assertIdentity(receipt, key)
                        assertEquals("APPLIED", receipt.get("state").stringValue())
                        assertEquals(1L, receipt.get("recognitionVersion").longValue())
                        assertEquals(1L, receipt.get("catalogVersion").longValue())
                        assertEquals(received.copy(state = SupporterReceiptState.APPLIED,
                            recognitionVersion = 1L, catalogVersion = 1L), store.receipt(key))

                        val published = publicPage(context)
                        Files.writeString(evidence.resolve("public-after.json"), published.body(), UTF_8, CREATE_NEW)
                        val items = json.readTree(published.body()).get("items")
                        assertEquals(1, items.size())
                        assertEquals(json.readTree(recognition), items.get(0), "The exact legacy mapping must reach the real public API.")
                        assertNotEquals(before.headers().firstValue("ETag").orElseThrow(), published.headers().firstValue("ETag").orElseThrow())
                        for (private in listOf(key.eventId, rawDigest, "privatePayment", "PRIVATE_", "rawPayload",
                            "mappingDeclaration", "verification", "recognitionVersion", "catalogVersion", "attemptCount",
                            "runId", AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.creator)) {
                            assertFalse(published.body().contains(private), "The public wall must not disclose private fixture or journal fields.")
                        }
                        provider.assertHealthy()
                        assertEquals(0, provider.requestCount(), "Legacy mapped work uses existing R1, never a provider lookup.")
                    }
                }
            }
        }
    }

    private fun assertIdentity(value: JsonNode, key: SupporterEventKey) {
        assertEquals("afdian", value.get("platform").stringValue())
        assertEquals(key.eventId, value.get("eventId").stringValue())
        assertEquals(rawDigest, value.get("rawPayloadSha256").stringValue())
    }

    private fun assertScope(value: JsonNode) {
        assertTrue(value.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", value.get("authorization").stringValue())
        assertFalse(value.get("cloudDurabilityProven").booleanValue())
        assertFalse(value.get("paidWorkAuthorized").booleanValue())
    }

    companion object {
        private const val rawJson = """{"synthetic":true,"legacyFixture":"mapped-key-338","privatePayment":"PRIVATE_LEGACY_HINT"}"""
        private const val rawDigest = "83c62bef235bf551be7f6fc33d478ab3e51c0d5737c6bde98e12d86dfdf0a8f1"
        private const val recognition = """{"platform":"afdian","userId":"synthetic-legacy-key-user-338","tier":"Synthetic legacy supporter","rank":30,"supporterSince":"2024-01-02T03:04:05Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":"Legacy mapped fixture","avatarUrl":null}"""
        private val json = JsonMapper.builder().build()
    }
}
