package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryCoordinator
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import tools.jackson.databind.json.JsonMapper

/** Stale admission must not poison the current writer; no epoch rotation or handover is exercised. */
@Tag("local-dynamodb")
class SupporterRecoveryWriterFencingHttpTest {
    @Test
    fun `rejecting a stale recovery writer leaves the same event immediately recoverable by the current writer`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "recovery-writer-fence-event-001")
        val event = SyntheticMappedSupporterEvent(
            key = key,
            rawPayload = """{"synthetic":true,"event":"recovery-writer-fence-event-001","privatePayment":"writer-fence-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"writer-fence-recognition-001","tier":"Current writer supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        // Do not advance time to escape a stale reservation or change writer authority.
        val clock = Clock.fixed(Instant.parse("2026-12-04T06:30:00Z"), ZoneOffset.UTC)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val received = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 7)
                        val receipt = events.receive(event)
                        assertEquals(key, receipt.key)
                        assertEquals("0dbcd4cd2c80f01305566e511fbd9101cead79be4430cea0bdb8cddbf68d416c", receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                        assertNull(receipt.recognitionVersion)
                        assertNull(receipt.catalogVersion)
                        assertEquals(receipt, events.receipt(key))
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())

                        val stale = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings), clock)
                        assertThrows(SupporterStoreConflictException::class.java) {
                            stale.recover(key, expectedWriterEpoch = 6)
                        }
                        assertEquals(receipt, events.receipt(key), "Rejected writer must not change the original receipt.")
                        assertEquals(receipt, events.receive(event), "The exact original declaration must still replay unchanged.")
                        val rejected = publicPage(context)
                        assertEquals(empty.body(), rejected.body())
                        assertEquals(empty.headers().firstValue("ETag"), rejected.headers().firstValue("ETag"))
                        receipt
                    }
                }

                // Reconstruct real clients/coordinator, keeping the event, epoch7
                // authority and clock unchanged. No private recovery rows are read.
                val (applied, published) = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        assertEquals(received, events.receipt(key))
                        val current = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings), clock)
                        val recovered = assertDoesNotThrow(ThrowingSupplier {
                            current.recover(key, expectedWriterEpoch = 7)
                        }, "Rejecting epoch6 must not leave metadata that blocks the current epoch7 writer.")
                        assertEquals("APPLIED", recovered.state.name)
                        assertEquals(1L, recovered.attemptCount, "A rejected stale admission must not consume the current writer's attempt.")
                        assertEquals(key, recovered.receipt.key)
                        assertEquals(received.rawPayloadSha256, recovered.receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.APPLIED, recovered.receipt.state)
                        assertEquals(1L, recovered.receipt.recognitionVersion)
                        assertEquals(1L, recovered.receipt.catalogVersion)
                        assertEquals(recovered.receipt, events.receipt(key))
                        val response = publicPage(context)
                        val items = json.readTree(response.body()).get("items")
                        assertEquals(1, items.size())
                        assertEquals(json.readTree(event.recognitionJson), items.get(0))
                        assertPublicPrivacy(response.body())
                        recovered.receipt to response
                    }
                }

                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        val duplicate = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings), clock).recover(key, expectedWriterEpoch = 7)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(1L, duplicate.attemptCount)
                        assertEquals(applied, duplicate.receipt)
                        assertEquals(applied, events.receipt(key))
                        assertEquals(received, events.receive(event))
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    private fun assertPublicPrivacy(text: String) {
        for (private in listOf("recovery-writer-fence-event-001", "writer-fence-private", "privatePayment",
            "rawPayload", "mappingDeclaration", "recognitionVersion", "catalogVersion", "writerEpoch",
            "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"")) {
            assertFalse(text.contains(private), "Public response leaked private event/recovery/store metadata.")
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
