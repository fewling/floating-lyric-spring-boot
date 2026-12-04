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
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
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

/** Actual delegated write/read ACK loss, not TCP failure, invented responses or rollback proof. */
@Tag("local-dynamodb")
class SupporterRecoveryUnconfirmedHttpTest {
    @Test
    fun `discarded admission and readback acknowledgements stay unconfirmed without refunding the durable slot`() {
        val requests = ConcurrentLinkedQueue<TransactWriteItemsRequest>()
        val traffic = PublicationTraffic()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val seeded = LostWriteAndReadAckClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { metadata ->
                    val effects = PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), requests, traffic)
                    DynamoSupporterStore(effects, settings).use { events ->
                        val original = seed(events, context)
                        effects.recordRealEffects()
                        metadata.arm()
                        val outcome = runCatching {
                            SupporterRecoveryCoordinator(events, DynamoSupporterRecoveryJournal(metadata, settings), clock(0))
                                .recover(original.key, expectedWriterEpoch = 1)
                        }
                        assertActualAcknowledgementsDiscarded(metadata)
                        assertEquals(0, requests.size)
                        assertEquals(0, traffic.attempted.get(), "An unconfirmed admission cannot authorize publication.")
                        assertEquals(0, traffic.forwarded.get())
                        assertEquals(0, traffic.completed.get())
                        assertEquals(original.receipt, events.receipt(original.key))
                        assertEmpty(context, original)
                        // Prerequisites above prove the selected actual write
                        // and actual nonempty read both completed before loss.
                        assertUnconfirmed(outcome.exceptionOrNull())
                        original
                    }
                }

                // Close both faulted clients. Fresh real readback proves that
                // the first durable admission consumed its slot despite loss.
                LocalSupporterDynamoClient.connect(database.endpoint).use { metadata ->
                    DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), requests, traffic)
                        .apply { recordRealEffects() }, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(metadata, settings)
                        val durable = checkNotNull(journal.read(seeded.receipt))
                        assertEquals("RUNNING", durable.state.name)
                        assertEquals(1L, durable.attemptCount)
                        assertEquals(seeded.receipt, events.receipt(seeded.key))
                        val early = SupporterRecoveryCoordinator(events, journal, clock(1))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("RUNNING", early.state.name)
                        assertEquals(1L, early.attemptCount)
                        assertEquals(seeded.receipt, early.receipt)
                        assertEquals(durable, journal.read(seeded.receipt))
                        assertEquals(0, requests.size)
                        assertEquals(0, traffic.forwarded.get())
                        assertEmpty(context, seeded)

                        // Fixed +301s follows the already-declared five-minute
                        // scheduling reservation; no private expiry field/API.
                        val due = SupporterRecoveryCoordinator(events, journal, clock(301))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", due.state.name)
                        assertEquals(2L, due.attemptCount, "The legitimate later attempt is slot2, not a refunded slot1.")
                        assertApplied(due.receipt, seeded)
                        assertEquals(due.receipt, events.receipt(seeded.key))
                        assertEquals(seeded.receipt, events.receive(seeded.event))
                        assertEquals(1, requests.size)
                        assertEquals(1, traffic.attempted.get())
                        assertEquals(0, traffic.withheld.get())
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        val published = publicPage(context)
                        assertLiteralPublicRow(published.body())
                        val duplicate = SupporterRecoveryCoordinator(events, journal, clock(302))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(2L, duplicate.attemptCount)
                        assertEquals(due.receipt, duplicate.receipt)
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertEquals(1, requests.size)
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    @Test
    fun `discarded backoff and readback acknowledgements stay unconfirmed while durable backoff retains publication identity`() {
        val requests = ConcurrentLinkedQueue<TransactWriteItemsRequest>()
        val traffic = PublicationTraffic()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val seeded = LostWriteAndReadAckClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { metadata ->
                    // Arm only from the actual constructed publication fault.
                    // Initial admission/readback has already completed normally;
                    // the next metadata write is the scheduling BACKOFF outcome.
                    val effects = PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), requests, traffic,
                        onWithheld = { metadata.arm() })
                    DynamoSupporterStore(effects, settings).use { events ->
                        val original = seed(events, context)
                        effects.recordAndWithholdNextEffect()
                        val outcome = runCatching {
                            SupporterRecoveryCoordinator(events, DynamoSupporterRecoveryJournal(metadata, settings), clock(0))
                                .recover(original.key, expectedWriterEpoch = 1)
                        }
                        assertActualAcknowledgementsDiscarded(metadata)
                        assertEquals(1, requests.size)
                        assertFalse(requests.first().clientRequestToken().isNullOrBlank())
                        assertEquals(1, traffic.attempted.get())
                        assertEquals(1, traffic.withheld.get())
                        assertEquals(0, traffic.forwarded.get())
                        assertEquals(0, traffic.completed.get())
                        assertEquals(original.receipt, events.receipt(original.key))
                        assertEmpty(context, original)
                        assertUnconfirmed(outcome.exceptionOrNull())
                        original
                    }
                }

                LocalSupporterDynamoClient.connect(database.endpoint).use { metadata ->
                    DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), requests, traffic)
                        .apply { recordRealEffects() }, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(metadata, settings)
                        val durable = checkNotNull(journal.read(seeded.receipt))
                        assertEquals("BACKOFF", durable.state.name)
                        assertEquals(1L, durable.attemptCount)
                        assertEquals(seeded.receipt, events.receipt(seeded.key))
                        val early = SupporterRecoveryCoordinator(events, journal, clock(1))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", early.state.name)
                        assertEquals(1L, early.attemptCount)
                        assertEquals(seeded.receipt, early.receipt)
                        assertEquals(durable, journal.read(seeded.receipt))
                        assertEquals(1, requests.size)
                        assertEquals(0, traffic.forwarded.get())
                        assertEmpty(context, seeded)

                        val due = SupporterRecoveryCoordinator(events, journal, clock(6))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", due.state.name)
                        assertEquals(2L, due.attemptCount)
                        assertApplied(due.receipt, seeded)
                        assertEquals(due.receipt, events.receipt(seeded.key))
                        assertEquals(seeded.receipt, events.receive(seeded.event))
                        assertEquals(2, requests.size)
                        val original = requests.first()
                        val retried = requests.last()
                        assertEquals(original.clientRequestToken(), retried.clientRequestToken())
                        assertTrue(original.equalsBySdkFields(retried),
                            "Lost outcome acknowledgements may not rewrite the original durable publication request.")
                        assertEquals(2, traffic.attempted.get())
                        assertEquals(1, traffic.withheld.get())
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        val published = publicPage(context)
                        assertLiteralPublicRow(published.body())
                        val duplicate = SupporterRecoveryCoordinator(events, journal, clock(7))
                            .recover(seeded.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(2L, duplicate.attemptCount)
                        assertEquals(due.receipt, duplicate.receipt)
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertEquals(2, requests.size)
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    private data class Seeded(
        val key: SupporterEventKey,
        val event: SyntheticMappedSupporterEvent,
        val receipt: SupporterEventReceipt,
        val emptyBody: String,
        val emptyETag: String,
    )

    private fun seed(events: DynamoSupporterStore, context: ConfigurableApplicationContext): Seeded {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        val event = SyntheticMappedSupporterEvent(key, rawPayload.toByteArray(Charsets.UTF_8), recognition,
            expectedRecognitionVersion = 0)
        events.initializeSynthetic(writerEpoch = 1)
        val received = events.receive(event)
        assertEquals(key, received.key)
        assertEquals(payloadSha256, received.rawPayloadSha256)
        assertEquals(SupporterReceiptState.RECEIVED, received.state)
        assertNull(received.recognitionVersion)
        assertNull(received.catalogVersion)
        val empty = publicPage(context)
        assertEquals(0, json.readTree(empty.body()).get("items").size())
        assertPublicPrivacy(empty.body())
        return Seeded(key, event, received, empty.body(), empty.headers().firstValue("ETag").orElseThrow())
    }

    private fun assertActualAcknowledgementsDiscarded(client: LostWriteAndReadAckClient) {
        assertEquals(1, client.writeForwarded.get())
        assertEquals(1, client.writeCompleted.get())
        assertEquals(1, client.writeAcknowledgementsDiscarded.get())
        assertEquals(1, client.readForwarded.get())
        assertEquals(1, client.readCompleted.get())
        assertEquals(1, client.readAcknowledgementsDiscarded.get())
        assertTrue(client.actualReadHadItem.get(), "The discarded read must have returned an actual nonempty SDK item.")
    }

    private fun assertUnconfirmed(error: Throwable?) {
        assertTrue(error is SupporterStoreUnconfirmedException,
            "Lost claim/outcome readback must throw SupporterStoreUnconfirmedException; observed " +
                (error?.javaClass?.name ?: "a normal return"))
    }

    private fun assertEmpty(context: ConfigurableApplicationContext, seeded: Seeded) {
        val response = publicPage(context)
        assertEquals(seeded.emptyBody, response.body())
        assertEquals(seeded.emptyETag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals(0, json.readTree(response.body()).get("items").size())
        assertPublicPrivacy(response.body())
    }

    private fun assertApplied(receipt: SupporterEventReceipt, seeded: Seeded) {
        assertEquals(seeded.key, receipt.key)
        assertEquals(payloadSha256, receipt.rawPayloadSha256)
        assertEquals(SupporterReceiptState.APPLIED, receipt.state)
        assertEquals(1L, receipt.recognitionVersion)
        assertEquals(1L, receipt.catalogVersion)
    }

    private fun assertLiteralPublicRow(body: String) {
        val items = json.readTree(body).get("items")
        assertEquals(1, items.size())
        assertEquals(json.readTree(recognition), items.get(0))
        assertPublicPrivacy(body)
    }

    /** Kotlin `by` alone does not forward the Java-default SDK service methods. */
    private open class ForwardingClient(protected val delegate: DynamoDbClient) : DynamoDbClient by delegate {
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse = delegate.transactGetItems(request)
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse = delegate.transactWriteItems(request)
        override fun close() = delegate.close()
    }

    /** Faults are only acknowledgement loss after real delegate completion, never fake DB state. */
    private class LostWriteAndReadAckClient(delegate: DynamoDbClient) : ForwardingClient(delegate) {
        private val writeArmed = AtomicBoolean(false)
        private val readArmed = AtomicBoolean(false)
        val writeForwarded = AtomicInteger()
        val writeCompleted = AtomicInteger()
        val writeAcknowledgementsDiscarded = AtomicInteger()
        val readForwarded = AtomicInteger()
        val readCompleted = AtomicInteger()
        val readAcknowledgementsDiscarded = AtomicInteger()
        val actualReadHadItem = AtomicBoolean(false)

        fun arm() = writeArmed.set(true)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val selected = request.transactItems().any { it.put()?.tableName() == inboxTable } &&
                writeArmed.compareAndSet(true, false)
            if (selected) writeForwarded.incrementAndGet()
            val response = super.transactWriteItems(request)
            if (selected) {
                writeCompleted.incrementAndGet()
                writeAcknowledgementsDiscarded.incrementAndGet()
                readArmed.set(true)
                throw SdkClientException.create("Synthetic test: actual metadata commit completed; write acknowledgement discarded.")
            }
            return response
        }

        override fun getItem(request: GetItemRequest): GetItemResponse {
            val selected = request.tableName() == inboxTable && request.consistentRead() == true &&
                readArmed.compareAndSet(true, false)
            if (selected) readForwarded.incrementAndGet()
            val response = super.getItem(request)
            discardReadAcknowledgement(selected, response.item().isNotEmpty())
            return response
        }

        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse {
            val selected = request.transactItems().any { it.get()?.tableName() == inboxTable } &&
                readArmed.compareAndSet(true, false)
            if (selected) readForwarded.incrementAndGet()
            val response = super.transactGetItems(request)
            discardReadAcknowledgement(selected, response.responses().any { it.item().isNotEmpty() })
            return response
        }

        private fun discardReadAcknowledgement(selected: Boolean, hadItem: Boolean) {
            if (selected) {
                readCompleted.incrementAndGet()
                actualReadHadItem.set(hadItem)
                readAcknowledgementsDiscarded.incrementAndGet()
                throw SdkClientException.create("Synthetic test: actual consistent metadata read completed; read acknowledgement discarded.")
            }
        }
    }

    private class PublicationTraffic {
        val attempted = AtomicInteger()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    private class PublicationClient(
        delegate: DynamoDbClient,
        private val captured: ConcurrentLinkedQueue<TransactWriteItemsRequest>,
        private val traffic: PublicationTraffic,
        private val onWithheld: () -> Unit = {},
    ) : ForwardingClient(delegate) {
        private val tracking = AtomicBoolean(false)
        private val withholdNext = AtomicBoolean(false)

        fun recordRealEffects() = tracking.set(true)

        fun recordAndWithholdNextEffect() {
            tracking.set(true)
            withholdNext.set(true)
        }

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val effect = tracking.get() && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                captured.add(request)
                traffic.attempted.incrementAndGet()
                if (withholdNext.compareAndSet(true, false)) {
                    traffic.withheld.incrementAndGet()
                    onWithheld()
                    throw SdkClientException.create("Synthetic test: publication effect withheld before SDK send.")
                }
                traffic.forwarded.incrementAndGet()
            }
            val response = super.transactWriteItems(request)
            if (effect) traffic.completed.incrementAndGet()
            return response
        }
    }

    private fun assertPublicPrivacy(text: String) {
        for (marker in listOf(eventId, "unconfirmed-private-sentinel", "unconfirmed-not-an-account", "privatePayment",
            "applicationUuid", "rawPayload", "mappingDeclaration", "recognitionVersion", "catalogVersion", "writerEpoch",
            "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"", "\"replay\"")) {
            assertFalse(text.contains(marker), "Public response leaked private original event/recovery metadata.")
        }
    }

    private fun clock(offset: Long): Clock = Clock.fixed(started.plusSeconds(offset), ZoneOffset.UTC)

    companion object {
        private const val eventId = "recovery-unconfirmed-event-001"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-unconfirmed-event-001","privatePayment":"unconfirmed-private-sentinel","applicationUuid":"unconfirmed-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"unconfirmed-recognition-001","tier":"Synthetic unconfirmed supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "655d364e8bec2eacca661eb880a6f9284a35bca2895c524f087368cfd88c283e"
        private val started = Instant.parse("2026-12-04T06:00:00Z")
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val json = JsonMapper.builder().build()
    }
}
