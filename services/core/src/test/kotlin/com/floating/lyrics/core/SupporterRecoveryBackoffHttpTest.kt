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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse
import tools.jackson.databind.json.JsonMapper

/** Real ordinary restart and controlled scheduling clocks; the one pre-send fault is not TCP/AWS timing proof. */
@Tag("local-dynamodb")
class SupporterRecoveryBackoffHttpTest {
    @Test
    fun `a withheld recovery publication survives ordinary restart and retries its identical request only after backoff`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "recovery-backoff-event-001")
        val event = SyntheticMappedSupporterEvent(
            key = key,
            rawPayload = """{"synthetic":true,"event":"recovery-backoff-event-001","privatePayment":"recovery-backoff-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"backoff-recognition-001","tier":"Synthetic backoff supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val started = Instant.parse("2026-12-04T06:00:00Z")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val firstCaptured = AtomicReference<TransactWriteItemsRequest?>()
        val retryCaptured = AtomicReference<TransactWriteItemsRequest?>()
        val firstTraffic = PublicationTraffic()
        val laterTraffic = PublicationTraffic()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val received = startApplication(database.endpoint).use { context ->
                // Metadata uses its own real client: it cannot consume the
                // publication-effect fault or be mistaken for an effect send.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(
                        LocalSupporterDynamoClient.connect(database.endpoint), firstCaptured, firstTraffic,
                    )
                    DynamoSupporterStore(probe, settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val receipt = events.receive(event)
                        assertEquals(key, receipt.key)
                        assertEquals("abdee14bf7fd5be3d139a5ce867a660bed99d0d6840970ab1f7e2245c3524995", receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                        assertNull(receipt.recognitionVersion)
                        assertNull(receipt.catalogVersion)
                        assertEquals(receipt, events.receipt(key))
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())

                        val recovery = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings), Clock.fixed(started, ZoneOffset.UTC))
                        probe.recordAndWithholdNextEffect()
                        val first = recovery.recover(key, expectedWriterEpoch = 1)
                        assertEquals(1L, first.attemptCount)
                        assertEquals(receipt, first.receipt)
                        assertEquals(receipt, events.receipt(key))
                        assertTrue(firstCaptured.get() != null, "The intended actual publication request must be constructed.")
                        assertEquals(1, firstTraffic.attempted.get())
                        assertEquals(1, firstTraffic.withheld.get())
                        assertEquals(0, firstTraffic.forwarded.get(), "The labelled fault withholds the effect before SDK send.")
                        assertEquals(0, firstTraffic.completed.get())

                        // Current code returns UNCONFIRMED/count1 here. Keep the
                        // desired state a string so this is a behavioral RED,
                        // not a reference to an enum constant that does not exist.
                        assertEquals("BACKOFF", first.state.name,
                            "An unconfirmed publication must establish durable backoff before another admission.")
                        val stillPending = publicPage(context)
                        assertEquals(empty.body(), stillPending.body())
                        assertEquals(empty.headers().firstValue("ETag"), stillPending.headers().firstValue("ETag"))
                        receipt
                    }
                }
            }

            // Match the existing restart fixture: every writer/journal SDK client
            // and Spring context is closed before ordinary owned DB stop/resume.
            // No table creation, initialization or raw record repair runs again.
            database.stop()
            database.restart()

            startApplication(database.endpoint).use { context ->
                val (applied, published) = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(
                        LocalSupporterDynamoClient.connect(database.endpoint), retryCaptured, laterTraffic,
                    ).apply { recordRealEffects() }
                    DynamoSupporterStore(probe, settings).use { events ->
                        assertEquals(received, events.receipt(key), "The original pending journal must survive reopening.")
                        assertEquals(received, events.receive(event), "The exact original declaration must still replay unchanged.")
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val notDue = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(1), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", notDue.state.name)
                        assertEquals(1L, notDue.attemptCount)
                        assertEquals(received, notDue.receipt)
                        assertEquals(0, laterTraffic.attempted.get(), "A fresh not-due coordinator must not attempt publication.")
                        assertEquals(0, laterTraffic.forwarded.get())
                        assertEquals(0, laterTraffic.completed.get())
                        assertNull(retryCaptured.get())
                        assertEquals(0, json.readTree(publicPage(context).body()).get("items").size())

                        val due = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(6), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", due.state.name)
                        assertEquals(2L, due.attemptCount)
                        assertEquals(key, due.receipt.key)
                        assertEquals(received.rawPayloadSha256, due.receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.APPLIED, due.receipt.state)
                        assertEquals(1L, due.receipt.recognitionVersion)
                        assertEquals(1L, due.receipt.catalogVersion)
                        assertEquals(due.receipt, events.receipt(key))

                        val originalRequest = checkNotNull(firstCaptured.get())
                        val retriedRequest = checkNotNull(retryCaptured.get())
                        assertFalse(originalRequest.clientRequestToken().isNullOrBlank())
                        assertEquals(originalRequest.clientRequestToken(), retriedRequest.clientRequestToken(),
                            "Backoff bookkeeping and restart must retain the same-head publication token.")
                        assertTrue(originalRequest.equalsBySdkFields(retriedRequest),
                            "Every modeled publication field must remain identical after metadata changes.")
                        assertEquals(1, laterTraffic.attempted.get())
                        assertEquals(0, laterTraffic.withheld.get())
                        assertEquals(1, laterTraffic.forwarded.get())
                        assertEquals(1, laterTraffic.completed.get(), "Exactly one forwarded actual publication must complete.")

                        val response = publicPage(context)
                        val items = json.readTree(response.body()).get("items")
                        assertEquals(1, items.size())
                        assertEquals(json.readTree(event.recognitionJson), items.get(0))
                        assertPublicPrivacy(response.body())
                        due.receipt to response
                    }
                }

                // Close both prior SDK clients and reconstruct another real
                // coordinator/client pair; captured requests are assertion-only.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(
                        LocalSupporterDynamoClient.connect(database.endpoint), retryCaptured, laterTraffic,
                    ).apply { recordRealEffects() }
                    DynamoSupporterStore(probe, settings).use { events ->
                        val duplicate = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings),
                            Clock.fixed(started.plusSeconds(7), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(2L, duplicate.attemptCount, "An already-applied fresh recovery cannot admit a third attempt.")
                        assertEquals(applied, duplicate.receipt)
                        assertEquals(applied, events.receipt(key))
                        assertEquals(received, events.receive(event), "Receive replay retains the original durable acknowledgement.")
                        assertEquals(1, laterTraffic.attempted.get())
                        assertEquals(1, laterTraffic.forwarded.get())
                        assertEquals(1, laterTraffic.completed.get())
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    private class PublicationTraffic {
        val attempted = AtomicInteger()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    /**
     * Labelled pre-send fault only. Exactly one armed catalog-effect transaction
     * is withheld, never a metadata write. No SDK response is fabricated. Every
     * other request is forwarded unchanged and returns the actual SDK response.
     */
    private class PublicationEffectClient(
        private val delegate: DynamoDbClient,
        private val captured: AtomicReference<TransactWriteItemsRequest?>,
        private val traffic: PublicationTraffic,
    ) : DynamoDbClient by delegate {
        private val tracking = AtomicBoolean(false)
        private val withholdNext = AtomicBoolean(false)

        fun recordAndWithholdNextEffect() {
            tracking.set(true)
            withholdNext.set(true)
        }

        fun recordRealEffects() = tracking.set(true)

        // SDK service operations are Java defaults. Kotlin `by` alone does not
        // forward them; keep every actual operation used by the store explicit.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)
        override fun close() = delegate.close()

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            // Initialization is unarmed; plan CAS has no catalog Put. The
            // separate real journal client cannot encounter this boundary.
            val effect = tracking.get() && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                captured.compareAndSet(null, request)
                traffic.attempted.incrementAndGet()
                if (withholdNext.compareAndSet(true, false)) {
                    traffic.withheld.incrementAndGet()
                    throw SdkClientException.create("Synthetic test: publication effect withheld before SDK send.")
                }
                traffic.forwarded.incrementAndGet()
            }
            val response = delegate.transactWriteItems(request)
            if (effect) traffic.completed.incrementAndGet()
            return response
        }
    }

    private fun assertPublicPrivacy(text: String) {
        for (private in listOf("recovery-backoff-event-001", "recovery-backoff-private", "privatePayment",
            "rawPayload", "rawPayloadSha256", "mappingDeclaration", "recognitionVersion", "catalogVersion",
            "writerEpoch", "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"")) {
            assertFalse(text.contains(private), "Public response leaked private event/recovery/store metadata.")
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
