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
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.URI
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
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
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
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

/** Actual local SDK commits/CAS races, with labelled acknowledgement loss and scheduling controls only. */
@Tag("local-dynamodb")
class SupporterRecoveryReplayFaultHttpTest {
    @Test
    fun `a committed replay with discarded SDK acknowledgement survives fresh exact replay and preserves history`() {
        val effects = ConcurrentLinkedQueue<TransactWriteItemsRequest>()
        val traffic = PublicationTraffic()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val prepared = quarantine(database.endpoint, context, effects, traffic)
                val accepted = PostCommitAckLossClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { metadata ->
                    val effectClient = PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                        .apply { recordRealEffects() }
                    DynamoSupporterStore(effectClient, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(metadata, settings)
                        metadata.arm()
                        val replay = SupporterRecoveryCoordinator(events, journal, clock(60))
                            .replay(prepared.key, prepared.revision, requestA)
                        // Actual SDK completion precedes the injected exception;
                        // every subsequent acknowledgement read remains real.
                        assertEquals(1, metadata.forwarded.get())
                        assertEquals(1, metadata.completed.get())
                        assertEquals(1, metadata.discardedAcknowledgements.get())
                        assertEquals(prepared.receipt, replay.receipt)
                        val acknowledgement = replay.acknowledgement
                        assertEquals(requestA, acknowledgement.requestId)
                        assertEquals(prepared.revision, acknowledgement.fromRevision)
                        assertTrue(acknowledgement.toRevision > prepared.revision)
                        assertTrue(uuidPattern.matches(acknowledgement.newRunId))
                        assertFalse(acknowledgement.newRunId == prepared.runId)
                        assertPending(checkNotNull(journal.read(prepared.receipt)), prepared,
                            acknowledgement.newRunId, acknowledgement.toRevision)
                        assertEquals(prepared.receipt, events.receipt(prepared.key))
                        assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                        assertEmpty(context, prepared)
                        assertEquals(0, traffic.forwarded.get(), "Replaying is bookkeeping, not publication.")
                        replay
                    }
                }

                // Both previous SDK clients are closed. Exact lookup must use
                // the stored acknowledgement, not the previous caller's memory.
                LocalSupporterDynamoClient.connect(database.endpoint).use { metadata ->
                    val effectClient = PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                        .apply { recordRealEffects() }
                    DynamoSupporterStore(effectClient, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(metadata, settings)
                        val before = checkNotNull(journal.read(prepared.receipt))
                        val duplicate = SupporterRecoveryCoordinator(events, journal, clock(61))
                            .replay(prepared.key, prepared.revision, requestA)
                        assertEquals(accepted.acknowledgement, duplicate.acknowledgement)
                        assertEquals(prepared.receipt, duplicate.receipt)
                        assertEquals(before, journal.read(prepared.receipt))
                        assertPending(before, prepared, accepted.acknowledgement.newRunId,
                            accepted.acknowledgement.toRevision)
                        assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                        assertEmpty(context, prepared)

                        val recovered = SupporterRecoveryCoordinator(events, journal, clock(3600))
                            .recover(prepared.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", recovered.state.name)
                        assertEquals(1L, recovered.attemptCount)
                        assertApplied(recovered.receipt, prepared)
                        assertEquals(prepared.receipt, events.receive(prepared.event))
                        assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                        val published = assertOneOriginalPublication(context, prepared, effects, traffic)
                        val appliedSnapshot = checkNotNull(journal.read(recovered.receipt))
                        val replayAgain = SupporterRecoveryCoordinator(events, journal, clock(3601))
                            .replay(prepared.key, prepared.revision, requestA)
                        assertEquals(accepted.acknowledgement, replayAgain.acknowledgement)
                        assertEquals(recovered.receipt, replayAgain.receipt)
                        assertEquals(appliedSnapshot, journal.read(recovered.receipt))
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    @Test
    fun `competing replay declarations and pending claims admit one new run and one original effect`() {
        val effects = ConcurrentLinkedQueue<TransactWriteItemsRequest>()
        val traffic = PublicationTraffic()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val prepared = quarantine(database.endpoint, context, effects, traffic)
                val replayGate = MetadataGate()
                val replayOutcomes = GatedMetadataClient(LocalSupporterDynamoClient.connect(database.endpoint), replayGate).use { metadataA ->
                    GatedMetadataClient(LocalSupporterDynamoClient.connect(database.endpoint), replayGate).use { metadataB ->
                        DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                            .apply { recordRealEffects() }, settings).use { eventsA ->
                            DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                                .apply { recordRealEffects() }, settings).use { eventsB ->
                                race(replayGate,
                                    { SupporterRecoveryCoordinator(eventsA, DynamoSupporterRecoveryJournal(metadataA, settings), clock(60))
                                        .replay(prepared.key, prepared.revision, requestA) },
                                    { SupporterRecoveryCoordinator(eventsB, DynamoSupporterRecoveryJournal(metadataB, settings), clock(60))
                                        .replay(prepared.key, prepared.revision, requestB) })
                            }
                        }
                    }
                }
                assertEquals(2, replayGate.forwarded.get(), "Both real replay CAS requests must execute after the scheduling gate.")
                assertEquals(1, replayGate.completed.get(), "Only one competing actual metadata transaction may commit.")
                val replayResults = listOf(replayOutcomes.first, replayOutcomes.second)
                val accepted = replayResults.mapNotNull { it.getOrNull() }
                assertEquals(1, accepted.size, "Distinct requests at the same old revision cannot each receive a new budget.")
                val rejected = replayResults.mapNotNull { it.exceptionOrNull() }
                assertEquals(1, rejected.size)
                assertSafeFailure(rejected.single())
                val winner = accepted.single()
                assertEquals(prepared.receipt, winner.receipt)
                val acknowledgement = winner.acknowledgement
                assertTrue(acknowledgement.requestId in setOf(requestA, requestB))
                assertEquals(prepared.revision, acknowledgement.fromRevision)
                assertTrue(acknowledgement.toRevision > prepared.revision)
                assertTrue(uuidPattern.matches(acknowledgement.newRunId))
                assertFalse(acknowledgement.newRunId == prepared.runId)
                LocalSupporterDynamoClient.connect(database.endpoint).use { metadata ->
                    assertPending(checkNotNull(DynamoSupporterRecoveryJournal(metadata, settings).read(prepared.receipt)),
                        prepared, acknowledgement.newRunId, acknowledgement.toRevision)
                    assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                }
                assertEmpty(context, prepared)
                assertEquals(3, effects.size)
                assertEquals(0, traffic.forwarded.get())

                // A second real overlap targets first admission of that one
                // PENDING run. This is SDK scheduling control, not fake claims.
                val claimGate = MetadataGate()
                val claims = GatedMetadataClient(LocalSupporterDynamoClient.connect(database.endpoint), claimGate).use { metadataA ->
                    GatedMetadataClient(LocalSupporterDynamoClient.connect(database.endpoint), claimGate).use { metadataB ->
                        DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                            .apply { recordRealEffects() }, settings).use { eventsA ->
                            DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                                .apply { recordRealEffects() }, settings).use { eventsB ->
                                race(claimGate,
                                    { SupporterRecoveryCoordinator(eventsA, DynamoSupporterRecoveryJournal(metadataA, settings), clock(3600))
                                        .recover(prepared.key, expectedWriterEpoch = 1) },
                                    { SupporterRecoveryCoordinator(eventsB, DynamoSupporterRecoveryJournal(metadataB, settings), clock(3600))
                                        .recover(prepared.key, expectedWriterEpoch = 1) })
                            }
                        }
                    }
                }
                assertEquals(2, claimGate.forwarded.get())
                assertEquals(1, claimGate.completed.get(), "Only one first-attempt admission is owned.")
                for (outcome in listOf(claims.first, claims.second)) {
                    val error = outcome.exceptionOrNull()
                    if (error != null) assertSafeFailure(error)
                    else {
                        val observation = outcome.getOrThrow()
                        assertTrue(observation.state.name in setOf("RUNNING", "APPLIED", "UNCONFIRMED"))
                        assertEquals(1L, observation.attemptCount)
                    }
                }

                // Join both actors and close their clients before fresh
                // observation. No captured request authorizes this recovery.
                LocalSupporterDynamoClient.connect(database.endpoint).use { metadata ->
                    DynamoSupporterStore(PublicationClient(LocalSupporterDynamoClient.connect(database.endpoint), effects, traffic)
                        .apply { recordRealEffects() }, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(metadata, settings)
                        val confirmed = SupporterRecoveryCoordinator(events, journal, clock(3601))
                            .recover(prepared.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", confirmed.state.name)
                        assertEquals(1L, confirmed.attemptCount)
                        assertApplied(confirmed.receipt, prepared)
                        val snapshot = checkNotNull(journal.read(confirmed.receipt))
                        assertEquals(acknowledgement.newRunId, snapshot.runId)
                        assertEquals(1L, snapshot.attemptCount)
                        assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                        assertEquals(prepared.receipt, events.receive(prepared.event))
                        val published = assertOneOriginalPublication(context, prepared, effects, traffic)
                        val duplicate = SupporterRecoveryCoordinator(events, journal, clock(3602))
                            .replay(prepared.key, prepared.revision, acknowledgement.requestId)
                        assertEquals(acknowledgement, duplicate.acknowledgement)
                        assertEquals(confirmed.receipt, duplicate.receipt)
                        assertEquals(snapshot, journal.read(confirmed.receipt))
                        assertEquals(prepared.history, readHistory(metadata, prepared.history.keys))
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    private data class Prepared(
        val key: SupporterEventKey,
        val event: SyntheticMappedSupporterEvent,
        val receipt: SupporterEventReceipt,
        val runId: String,
        val revision: Long,
        val publication: TransactWriteItemsRequest,
        val history: Map<String, Map<String, AttributeValue>>,
        val emptyBody: String,
        val emptyETag: String,
    )

    private fun quarantine(
        endpoint: URI,
        context: ConfigurableApplicationContext,
        effects: ConcurrentLinkedQueue<TransactWriteItemsRequest>,
        traffic: PublicationTraffic,
    ): Prepared = LocalSupporterDynamoClient.connect(endpoint).use { metadata ->
        val probe = PublicationClient(LocalSupporterDynamoClient.connect(endpoint), effects, traffic)
        DynamoSupporterStore(probe, settings).use { events ->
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
            val journal = DynamoSupporterRecoveryJournal(metadata, settings)
            val attemptIds = mutableListOf<String>()
            for ((offset, count, state) in listOf(Triple(0L, 1L, "BACKOFF"), Triple(6L, 2L, "BACKOFF"),
                Triple(37L, 3L, "QUARANTINED"))) {
                probe.recordAndWithholdNextEffect()
                val result = SupporterRecoveryCoordinator(events, journal, clock(offset)).recover(key, expectedWriterEpoch = 1)
                assertEquals(state, result.state.name)
                assertEquals(count, result.attemptCount)
                assertEquals(received, result.receipt)
                val durable = checkNotNull(journal.read(received))
                assertEquals(state, durable.state.name)
                assertEquals(count, durable.attemptCount)
                attemptIds.add(checkNotNull(durable.attemptId))
            }
            val old = checkNotNull(journal.read(received))
            assertEquals("QUARANTINED", old.state.name)
            assertEquals(3L, old.attemptCount)
            assertTrue(old.revision > 0L)
            assertEquals(3, attemptIds.distinct().size)
            assertEquals(3, effects.size)
            assertEquals(3, traffic.withheld.get())
            assertEquals(0, traffic.forwarded.get())
            assertEquals(0, traffic.completed.get())
            val original = effects.first()
            assertFalse(original.clientRequestToken().isNullOrBlank())
            for (request in effects.drop(1)) {
                assertEquals(original.clientRequestToken(), request.clientRequestToken())
                assertTrue(original.equalsBySdkFields(request))
            }
            // Explicitly authorized read-only audit of four known exact keys.
            // Compare observed old values, never mirror the metadata codec.
            val keys = listOf("retry-run#${old.runId}") + attemptIds.map { "retry-attempt#$it" }
            Prepared(key, event, received, old.runId, old.revision, original,
                readHistory(metadata, keys), empty.body(), empty.headers().firstValue("ETag").orElseThrow())
        }
    }

    private fun readHistory(client: DynamoDbClient, sortKeys: Collection<String>): Map<String, Map<String, AttributeValue>> =
        sortKeys.associateWith { sortKey ->
            val key = mapOf("pk" to AttributeValue.builder().s(namespace).build(),
                "sk" to AttributeValue.builder().s(sortKey).build())
            client.getItem(GetItemRequest.builder().tableName(inboxTable).key(key).consistentRead(true).build())
                .item().also { assertFalse(it.isEmpty(), "The known old history row must remain present.") }.toMap()
        }

    private fun assertPending(snapshot: SupporterRecoverySnapshot, old: Prepared, runId: String, revision: Long) {
        assertEquals("PENDING", snapshot.state.name)
        assertEquals(0L, snapshot.attemptCount)
        assertEquals(runId, snapshot.runId)
        assertEquals(revision, snapshot.revision)
        assertFalse(snapshot.runId == old.runId)
        assertEquals(1L, snapshot.expectedWriterEpoch)
    }

    private fun assertApplied(receipt: SupporterEventReceipt, prepared: Prepared) {
        assertEquals(prepared.key, receipt.key)
        assertEquals(payloadSha256, receipt.rawPayloadSha256)
        assertEquals(SupporterReceiptState.APPLIED, receipt.state)
        assertEquals(1L, receipt.recognitionVersion)
        assertEquals(1L, receipt.catalogVersion)
    }

    private fun assertEmpty(context: ConfigurableApplicationContext, prepared: Prepared) {
        val response = publicPage(context)
        assertEquals(prepared.emptyBody, response.body())
        assertEquals(prepared.emptyETag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals(0, json.readTree(response.body()).get("items").size())
        assertPublicPrivacy(response.body())
    }

    private fun assertOneOriginalPublication(
        context: ConfigurableApplicationContext,
        prepared: Prepared,
        effects: ConcurrentLinkedQueue<TransactWriteItemsRequest>,
        traffic: PublicationTraffic,
    ): HttpResponse<String> {
        assertEquals(4, effects.size)
        assertEquals(4, traffic.attempted.get())
        assertEquals(3, traffic.withheld.get())
        assertEquals(1, traffic.forwarded.get())
        assertEquals(1, traffic.completed.get())
        val published = effects.last()
        assertEquals(prepared.publication.clientRequestToken(), published.clientRequestToken())
        assertTrue(prepared.publication.equalsBySdkFields(published), "Replay/claim metadata must not alter publication identity.")
        return publicPage(context).also { response ->
            val items = json.readTree(response.body()).get("items")
            assertEquals(1, items.size())
            assertEquals(json.readTree(recognition), items.get(0))
            assertPublicPrivacy(response.body())
        }
    }

    private fun assertSafeFailure(error: Throwable) {
        assertTrue(error is SupporterStoreConflictException || error is SupporterStoreUnconfirmedException,
            "Only an explicit safe conflict/unconfirmed outcome is accepted: ${error.javaClass.name}")
    }

    /** Both actors have completed their real reads and reached their next metadata transaction. */
    private class MetadataGate {
        val reached = CountDownLatch(2)
        val release = CountDownLatch(1)
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    private fun <T> race(gate: MetadataGate, first: () -> T, second: () -> T): Pair<Result<T>, Result<T>> {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val a = executor.submit(Callable { runCatching { first() } })
            val b = executor.submit(Callable { runCatching { second() } })
            assertTrue(gate.reached.await(10, SECONDS), "Both real requests must reach the SDK scheduling boundary.")
            gate.release.countDown()
            return a.get(20, SECONDS) to b.get(20, SECONDS)
        } finally {
            gate.release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, SECONDS), "Both owned actors must terminate before their clients close.")
        }
    }

    /** Java default SDK operations must be forwarded explicitly, not only Kotlin `by`. */
    private open class ForwardingClient(protected val delegate: DynamoDbClient) : DynamoDbClient by delegate {
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse = delegate.transactGetItems(request)
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse = delegate.transactWriteItems(request)
        override fun close() = delegate.close()
    }

    /** One real metadata commit completes before only its SDK acknowledgement is discarded. */
    private class PostCommitAckLossClient(delegate: DynamoDbClient) : ForwardingClient(delegate) {
        private val armed = AtomicBoolean(false)
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
        val discardedAcknowledgements = AtomicInteger()

        fun arm() = armed.set(true)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val selected = request.transactItems().any { it.put()?.tableName() == inboxTable } && armed.compareAndSet(true, false)
            if (selected) forwarded.incrementAndGet()
            val response = super.transactWriteItems(request)
            if (selected) {
                completed.incrementAndGet()
                discardedAcknowledgements.incrementAndGet()
                throw SdkClientException.create("Synthetic test: actual replay commit completed; its SDK acknowledgement was discarded.")
            }
            return response
        }
    }

    /** One-shot SDK scheduling seam; every released request and response is the actual SDK's. */
    private class GatedMetadataClient(delegate: DynamoDbClient, private val gate: MetadataGate) : ForwardingClient(delegate) {
        private val armed = AtomicBoolean(true)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val selected = request.transactItems().any { it.put()?.tableName() == inboxTable } && armed.compareAndSet(true, false)
            if (selected) {
                gate.reached.countDown()
                check(gate.release.await(10, SECONDS)) { "Synthetic SDK scheduling gate did not release." }
                gate.forwarded.incrementAndGet()
            }
            val response = super.transactWriteItems(request)
            if (selected) gate.completed.incrementAndGet()
            return response
        }
    }

    private class PublicationTraffic {
        val attempted = AtomicInteger()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    /** Pre-send fault is distinct from post-commit ACK loss and never reaches metadata writes. */
    private class PublicationClient(
        delegate: DynamoDbClient,
        private val captured: ConcurrentLinkedQueue<TransactWriteItemsRequest>,
        private val traffic: PublicationTraffic,
    ) : ForwardingClient(delegate) {
        private val tracking = AtomicBoolean(false)
        private val withholdNext = AtomicBoolean(false)

        fun recordAndWithholdNextEffect() {
            tracking.set(true)
            withholdNext.set(true)
        }

        fun recordRealEffects() = tracking.set(true)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val effect = tracking.get() && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                captured.add(request)
                traffic.attempted.incrementAndGet()
                if (withholdNext.compareAndSet(true, false)) {
                    traffic.withheld.incrementAndGet()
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
        for (marker in listOf(eventId, "replay-fault-private-sentinel", "replay-fault-not-an-account", "privatePayment",
            "applicationUuid", "rawPayload", "mappingDeclaration", "recognitionVersion", "catalogVersion",
            "writerEpoch", "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"", "\"replay\"", requestA, requestB)) {
            assertFalse(text.contains(marker), "Public response exposed private original event/replay/store metadata.")
        }
    }

    private fun clock(offset: Long): Clock = Clock.fixed(started.plusSeconds(offset), ZoneOffset.UTC)

    companion object {
        private const val eventId = "recovery-replay-fault-event-001"
        private const val requestA = "02883825-0482-483c-8e87-aa7d641723fd"
        private const val requestB = "60d107c6-2125-4ed5-b10e-7e6fe37b8115"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-replay-fault-event-001","privatePayment":"replay-fault-private-sentinel","applicationUuid":"replay-fault-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"replay-fault-recognition-001","tier":"Synthetic replay fault supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "19391e5123222b5407febff4edd9d857752079ed2b1fd9a5b649ef922cb328b2"
        private val started = Instant.parse("2026-12-04T06:00:00Z")
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val json = JsonMapper.builder().build()
    }
}
