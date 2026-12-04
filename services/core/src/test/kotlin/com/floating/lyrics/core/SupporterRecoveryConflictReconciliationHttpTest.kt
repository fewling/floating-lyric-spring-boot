package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryCoordinator
import com.floating.lyrics.core.supporters.SupporterRecoverySnapshot
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Manual synthetic business advancement, not a second automatic claim, data repair or provider-chronology proof. */
@Tag("local-dynamodb")
class SupporterRecoveryConflictReconciliationHttpTest {
    @Test
    fun `fresh recovery promotes an unchanged manually applied conflict quarantine without losing its one-attempt history`() {
        val keyA = SupporterEventKey(SupporterPlatform.AFDIAN, eventIdA)
        val keyB = SupporterEventKey(SupporterPlatform.AFDIAN, eventIdB)
        val eventA = SyntheticMappedSupporterEvent(keyA, rawA.toByteArray(UTF_8), recognitionA,
            expectedRecognitionVersion = 0)
        val eventB = SyntheticMappedSupporterEvent(keyB, rawB.toByteArray(UTF_8), recognitionB,
            expectedRecognitionVersion = 1)
        assertEquals(json.readTree(recognitionA).get("userId"), json.readTree(recognitionB).get("userId"))
        assertNotEquals(json.readTree(recognitionA), json.readTree(recognitionB))
        val at = Instant.parse("2026-12-04T10:00:00Z")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val before = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val receivedB = events.receive(eventB)
                        assertEquals(keyB, receivedB.key)
                        assertEquals(digestB, receivedB.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receivedB.state)
                        assertNull(receivedB.recognitionVersion)
                        assertNull(receivedB.catalogVersion)
                        assertEquals(receivedB, events.receipt(keyB))
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        assertPublicPrivacy(empty.body())

                        // B legitimately expects version1 while this recognition
                        // is absent (version0). No SDK fault or fabricated response.
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val conflict = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(at, ZoneOffset.UTC)).recover(keyB, expectedWriterEpoch = 1)
                        assertEquals("QUARANTINED", conflict.state.name)
                        assertEquals(1L, conflict.attemptCount)
                        assertEquals(receivedB, conflict.receipt)
                        val quarantined = checkNotNull(journal.read(receivedB))
                        assertEquals("QUARANTINED", quarantined.state.name)
                        assertEquals(1L, quarantined.attemptCount)
                        assertEquals("PUBLICATION_CONFLICT", checkNotNull(quarantined.reasonCode).name)
                        assertEquals("PUBLICATION_CONFLICT", checkNotNull(quarantined.alert).kind)
                        assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantined.alert).delivery)
                        assertEquals(at.toEpochMilli(), quarantined.quarantinedAtEpochMillis)
                        assertTrue(quarantined.revision > 0L)
                        assertFalse(quarantined.runId.isBlank())
                        assertFalse(checkNotNull(quarantined.attemptId).isBlank())
                        assertEquals(receivedB, events.receive(eventB))
                        assertEquals(receivedB, events.receipt(keyB))
                        val afterConflict = publicPage(context)
                        assertEquals(empty.body(), afterConflict.body())
                        assertEquals(empty.headers().firstValue("ETag"), afterConflict.headers().firstValue("ETag"))

                        // A is a distinct legitimate immutable event for the same
                        // recognition. Its version0 precondition really advances
                        // business state; it does not repair B's version1 input.
                        val receivedA = events.receive(eventA)
                        assertEquals(keyA, receivedA.key)
                        assertEquals(digestA, receivedA.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receivedA.state)
                        val appliedA = events.publish(keyA, expectedWriterEpoch = 1)
                        assertApplied(receivedA, appliedA, 1L)
                        assertNull(journal.read(appliedA), "Manual A publication creates no recovery admission.")
                        assertEquals(quarantined, journal.read(receivedB))
                        assertEquals(receivedB, events.receipt(keyB))
                        val prerequisite = publicPage(context)
                        val prerequisiteItems = json.readTree(prerequisite.body()).get("items")
                        assertEquals(1, prerequisiteItems.size())
                        assertEquals(json.readTree(recognitionA), prerequisiteItems.get(0))
                        assertPublicPrivacy(prerequisite.body())

                        // This existing manual local probe is separate from the
                        // bounded coordinator. Same B object/key/epoch/expected1,
                        // no replay/reset or original journal/data mutation.
                        assertEquals(1L, eventB.expectedRecognitionVersion)
                        assertEquals(receivedB, events.receive(eventB))
                        val manualB = events.publish(keyB, expectedWriterEpoch = 1)
                        assertApplied(receivedB, manualB, 2L)
                        assertEquals(manualB, events.receipt(keyB))
                        assertEquals(appliedA, events.receipt(keyA))
                        assertEquals(quarantined, journal.read(manualB),
                            "Manual business confirmation must not itself rewrite the conflict scheduling history.")
                        assertEquals(receivedB, events.receive(eventB))
                        val published = publicPage(context)
                        assertNotEquals(prerequisite.headers().firstValue("ETag"), published.headers().firstValue("ETag"))
                        assertPublicRecognition(published.body())
                        ConflictObservation(receivedB, manualB, appliedA, quarantined)
                    }
                }

                // Both original SDK clients are closed. Only fresh real clients
                // reconstruct and reconcile B's original APPLIED receipt.
                val manuallyPublished = publicPage(context)
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { fresh ->
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        assertEquals(before.applied, fresh.receipt(keyB))
                        assertEquals(before.quarantined, journal.read(before.applied))
                        val confirmed = SupporterRecoveryCoordinator(fresh, journal,
                            Clock.fixed(at.plusSeconds(1), ZoneOffset.UTC)).recover(keyB, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", confirmed.state.name)
                        assertEquals(1L, confirmed.attemptCount, "Confirmation must not consume another automatic attempt.")
                        assertEquals(before.applied, confirmed.receipt)
                        assertApplied(before.received, confirmed.receipt, 2L)
                        val applied = checkNotNull(journal.read(confirmed.receipt))
                        assertEquals("APPLIED", applied.state.name)
                        assertTrue(applied.revision > before.quarantined.revision,
                            "Reconciliation must durably advance, without pinning a particular revision number.")
                        assertEquals(before.quarantined.copy(state = applied.state, revision = applied.revision,
                            recognitionVersion = 2L, catalogVersion = 2L), applied,
                            "Keep the original conflict reason/alert/time, run/attempt and every other history binding.")
                        assertEquals(before.received, fresh.receive(eventB))
                        assertEquals(1L, eventB.expectedRecognitionVersion)
                        assertEquals(before.appliedA, fresh.receipt(keyA))
                        val afterConfirmation = publicPage(context)
                        assertEquals(manuallyPublished.body(), afterConfirmation.body())
                        assertEquals(manuallyPublished.headers().firstValue("ETag"), afterConfirmation.headers().firstValue("ETag"))
                        assertPublicRecognition(afterConfirmation.body())

                        val duplicate = SupporterRecoveryCoordinator(fresh, journal,
                            Clock.fixed(at.plusSeconds(2), ZoneOffset.UTC)).recover(keyB, expectedWriterEpoch = 1)
                        assertEquals(confirmed, duplicate)
                        val inspection = SupporterRecoveryCoordinator(fresh, journal,
                            Clock.fixed(at.plusSeconds(3), ZoneOffset.UTC)).inspect(keyB)
                        assertEquals(before.applied, inspection.receipt)
                        assertEquals(applied, inspection.snapshot)
                        assertEquals(applied, journal.read(before.applied))
                        assertEquals(before.applied, fresh.publish(keyB, expectedWriterEpoch = 1),
                            "An explicit manual duplicate is also original receipt readback, not another effect.")
                        assertEquals(before.received, fresh.receive(eventB))
                        assertEquals(before.appliedA, fresh.receipt(keyA))
                        val repeated = publicPage(context)
                        assertEquals(afterConfirmation.body(), repeated.body())
                        assertEquals(afterConfirmation.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertPublicRecognition(repeated.body())
                    }
                }
            }
        }
    }

    private data class ConflictObservation(
        val received: SupporterEventReceipt,
        val applied: SupporterEventReceipt,
        val appliedA: SupporterEventReceipt,
        val quarantined: SupporterRecoverySnapshot,
    )

    private fun assertApplied(received: SupporterEventReceipt, applied: SupporterEventReceipt, version: Long) {
        assertEquals(received.key, applied.key)
        assertEquals(received.rawPayloadSha256, applied.rawPayloadSha256)
        assertEquals(SupporterReceiptState.APPLIED, applied.state)
        assertEquals(version, applied.recognitionVersion)
        assertEquals(version, applied.catalogVersion)
    }

    private fun assertPublicRecognition(text: String) {
        val body = json.readTree(text)
        assertEquals(setOf("schemaVersion", "revision", "items", "nextCursor"), body.properties().map { it.key }.toSet())
        assertEquals(1, body.get("items").size())
        assertEquals(json.readTree(recognitionB), body.get("items").get(0))
        assertPublicPrivacy(text)
    }

    private fun assertPublicPrivacy(text: String) {
        for (private in listOf(eventIdA, eventIdB, digestA, digestB, "conflict-reconciliation-a-private",
            "conflict-reconciliation-b-private", "privatePayment", "rawPayload", "mappingDeclaration", "recognitionVersion",
            "catalogVersion", "writerEpoch", "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"",
            "reasonCode", "alertKind", "alertDelivery", "quarantinedAtEpochMillis")) {
            assertFalse(text.contains(private), "Public response leaked private event/recovery/store metadata.")
        }
    }

    companion object {
        private const val eventIdA = "conflict-reconciliation-event-a"
        private const val eventIdB = "conflict-reconciliation-event-b"
        private const val rawA = """{"synthetic":true,"event":"conflict-reconciliation-event-a","privatePayment":"conflict-reconciliation-a-private"}"""
        private const val rawB = """{"synthetic":true,"event":"conflict-reconciliation-event-b","privatePayment":"conflict-reconciliation-b-private"}"""
        private const val digestA = "9e0c3ad5f04074c29d95235199eca06b64587032afa3481d78ac4764074f453e"
        private const val digestB = "dcf8949ffe72f99ebdd351d3ca8d38e7f55817b7b89a87ba5eb7e229b343aabc"
        private const val recognitionA = """{"platform":"afdian","userId":"conflict-reconciliation-recognition-001","tier":"Synthetic prerequisite supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val recognitionB = """{"platform":"afdian","userId":"conflict-reconciliation-recognition-001","tier":"Synthetic reconciled supporter","rank":20,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-21T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
