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
import com.floating.lyrics.core.supporters.SupporterRecoveryResult
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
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
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Controlled scheduling and a real pre-send gate, not a native timeout, SDK cancellation or rollback proof. */
@Tag("local-dynamodb")
class SupporterRecoveryExpiryLastSlotHttpTest {
    @Test
    fun `an expired last reservation quarantines without a fourth admission but its held original effect can still commit`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        val event = SyntheticMappedSupporterEvent(key, rawPayload.toByteArray(UTF_8), recognition,
            expectedRecognitionVersion = 0)
        val started = Instant.parse("2026-12-04T09:00:00Z")
        val thirdAt = started.plusSeconds(37)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val traffic = PublicationTraffic()
        val thirdReady = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                // Real bookkeeping has a separate client: only catalog Put
                // transactions on the effect client encounter the labelled fault.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationRecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), traffic) { ordinal ->
                        when (ordinal) {
                            1, 2 -> {
                                traffic.withheld.incrementAndGet()
                                throw SdkClientException.create("Synthetic test: first two publication effects withheld before SDK send.")
                            }
                            3 -> {
                                thirdReady.countDown()
                                if (!releaseThird.await(60, SECONDS)) {
                                    throw AssertionError("Owned third-effect gate timed out; no publication was forwarded by the gate.")
                                }
                            }
                            else -> Unit
                        }
                    }
                    DynamoSupporterStore(probe, settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val received = events.receive(event)
                        assertEquals(key, received.key)
                        assertEquals(payloadSha256, received.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, received.state)
                        assertNull(received.recognitionVersion)
                        assertNull(received.catalogVersion)
                        assertEquals(received, events.receipt(key))
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        assertPublicPrivacy(empty.body())
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        probe.recordPublicationEffects()

                        val first = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started, ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", first.state.name)
                        assertEquals(1L, first.attemptCount)
                        assertEquals(received, first.receipt)
                        val firstDurable = checkNotNull(journal.read(received))
                        val firstHistory = attemptItem(journalClient, checkNotNull(firstDurable.attemptId))
                        assertEquals("BACKOFF", firstHistory.getValue("state").s())

                        val second = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(6), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", second.state.name)
                        assertEquals(2L, second.attemptCount)
                        assertEquals(received, second.receipt)
                        val secondDurable = checkNotNull(journal.read(received))
                        assertEquals(firstDurable.runId, secondDurable.runId)
                        assertEquals(firstDurable.attemptId, secondDurable.previousAttemptId)
                        val secondHistory = attemptItem(journalClient, checkNotNull(secondDurable.attemptId))
                        assertEquals("BACKOFF", secondHistory.getValue("state").s())
                        assertEquals(2, traffic.attempted.get())
                        assertEquals(2, traffic.withheld.get())
                        assertEquals(0, traffic.forwarded.get())
                        assertEquals(0, traffic.completed.get())

                        // This one owned executor cannot outlive its clients.
                        // Every path opens the gate and joins before their use scopes close.
                        val executor = Executors.newSingleThreadExecutor { task ->
                            Thread(task, "owned-supporter-last-slot-effect").apply { isDaemon = true }
                        }
                        try {
                            val held = executor.submit(Callable<SupporterRecoveryResult> {
                                SupporterRecoveryCoordinator(events, journal,
                                    Clock.fixed(thirdAt, ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                            })
                            assertTrue(thirdReady.await(60, SECONDS), "The real third catalog publication never reached its pre-send gate.")
                            assertFalse(held.isDone, "The third owner must remain held, not finish an invented outcome.")
                            val running = checkNotNull(journal.read(received))
                            assertEquals("RUNNING", running.state.name)
                            assertEquals(3L, running.attemptCount)
                            assertEquals(thirdAt.toEpochMilli(), running.admittedAtEpochMillis)
                            assertEquals(secondDurable.runId, running.runId)
                            assertEquals(secondDurable.attemptId, running.previousAttemptId)
                            assertEquals(received, events.receipt(key))
                            assertEquals(3, traffic.attempted.get())
                            assertEquals(0, traffic.forwarded.get())
                            assertEquals(0, traffic.completed.get())
                            assertEquals(3, traffic.requests.size)
                            val original = traffic.requests.first()
                            assertFalse(original.clientRequestToken().isNullOrBlank())
                            for (request in traffic.requests.drop(1)) {
                                assertEquals(original.clientRequestToken(), request.clientRequestToken())
                                assertTrue(original.equalsBySdkFields(request),
                                    "Recovery bookkeeping must not change any modeled field of the original publication.")
                            }

                            // New real clients/coordinators observe scheduling expiry,
                            // not a stopped/cancelled third owner. No raw metadata writes.
                            PublicationRecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), traffic).use { observerJournalClient ->
                                val observer = PublicationRecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), traffic)
                                    .apply { recordPublicationEffects() }
                                DynamoSupporterStore(observer, settings).use { fresh ->
                                    val freshJournal = DynamoSupporterRecoveryJournal(observerJournalClient, settings)
                                    val exhausted = SupporterRecoveryCoordinator(fresh, freshJournal,
                                        Clock.fixed(thirdAt.plusSeconds(301), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                                    assertEquals("QUARANTINED", exhausted.state.name)
                                    assertEquals(3L, exhausted.attemptCount, "Expiry must consume no fourth automatic admission.")
                                    assertEquals(received, exhausted.receipt)
                                    val quarantined = checkNotNull(freshJournal.read(received))
                                    assertEquals("QUARANTINED", quarantined.state.name)
                                    assertEquals(3L, quarantined.attemptCount)
                                    assertEquals(running.runId, quarantined.runId)
                                    assertEquals(running.attemptId, quarantined.attemptId)
                                    assertEquals(running.previousAttemptId, quarantined.previousAttemptId)
                                    assertEquals(running.admittedAtEpochMillis, quarantined.admittedAtEpochMillis)
                                    assertEquals("PUBLICATION_UNCONFIRMED", checkNotNull(quarantined.reasonCode).name)
                                    assertEquals("RETRY_EXHAUSTED_UNCONFIRMED", checkNotNull(quarantined.alert).kind)
                                    assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantined.alert).delivery)
                                    assertEquals(thirdAt.plusSeconds(301).toEpochMilli(), quarantined.quarantinedAtEpochMillis)
                                    assertEquals(3, traffic.attempted.get(), "Quarantine must not construct a fourth publication.")
                                    assertEquals(0, traffic.forwarded.get())
                                    assertEquals(0, traffic.completed.get())
                                    val writesAfterQuarantine = observerJournalClient.writes.get() + observer.writes.get()
                                    val repeated = SupporterRecoveryCoordinator(fresh, freshJournal,
                                        Clock.fixed(thirdAt.plusSeconds(302), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                                    assertEquals(exhausted, repeated)
                                    val inspection = SupporterRecoveryCoordinator(fresh, freshJournal,
                                        Clock.fixed(thirdAt.plusSeconds(302), ZoneOffset.UTC)).inspect(key)
                                    assertEquals(received, inspection.receipt)
                                    assertEquals(quarantined, inspection.snapshot)
                                    assertEquals(writesAfterQuarantine, observerJournalClient.writes.get() + observer.writes.get(),
                                        "Late quarantine observation/inspection must not admit, reschedule or rewrite history.")
                                    assertEquals(quarantined, freshJournal.read(received))
                                    assertEquals(firstHistory, attemptItem(observerJournalClient, checkNotNull(firstDurable.attemptId)))
                                    assertEquals(secondHistory, attemptItem(observerJournalClient, checkNotNull(secondDurable.attemptId)))
                                    assertEquals(3, traffic.attempted.get())
                                    assertEquals(3, traffic.requests.size)
                                    val stillEmpty = publicPage(context)
                                    assertEquals(empty.body(), stillEmpty.body())
                                    assertEquals(empty.headers().firstValue("ETag"), stillEmpty.headers().firstValue("ETag"))
                                    assertPublicPrivacy(stillEmpty.body())

                                    // Deliberately release the same third request. Quarantine
                                    // does not cancel its sender or prove business rollback.
                                    releaseThird.countDown()
                                    val oldCaller = try {
                                        held.get(60, SECONDS)
                                    } catch (failure: ExecutionException) {
                                        assertTrue(failure.cause is SupporterStoreUnconfirmedException,
                                            "A stale completion may be unconfirmed, not an unrelated failure: ${failure.cause}")
                                        null
                                    }
                                    if (oldCaller != null) {
                                        assertTrue(oldCaller.state.name in setOf("APPLIED", "UNCONFIRMED"),
                                            "The old caller may acknowledge the confirmed effect or report uncertainty, never assert rollback/quarantine after confirmation.")
                                        assertEquals(3L, oldCaller.attemptCount)
                                        assertEquals(key, oldCaller.receipt.key)
                                        assertEquals(payloadSha256, oldCaller.receipt.rawPayloadSha256)
                                        if (oldCaller.state.name == "APPLIED") assertAppliedReceipt(received, oldCaller.receipt)
                                    }
                                    assertEquals(3, traffic.attempted.get())
                                    assertEquals(2, traffic.withheld.get())
                                    assertEquals(1, traffic.forwarded.get())
                                    assertEquals(1, traffic.completed.get(), "Exactly the held third effect must actually reach and complete the real SDK.")
                                    assertEquals(3, traffic.requests.size)
                                    assertEquals(original.clientRequestToken(), traffic.requests.last().clientRequestToken())
                                    assertTrue(original.equalsBySdkFields(traffic.requests.last()))

                                    val confirmed = SupporterRecoveryCoordinator(fresh, freshJournal,
                                        Clock.fixed(thirdAt.plusSeconds(303), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                                    assertEquals("APPLIED", confirmed.state.name)
                                    assertEquals(3L, confirmed.attemptCount)
                                    assertAppliedReceipt(received, confirmed.receipt)
                                    assertEquals(confirmed.receipt, fresh.receipt(key))
                                    val applied = checkNotNull(freshJournal.read(confirmed.receipt))
                                    assertEquals("APPLIED", applied.state.name)
                                    assertTrue(applied.revision > quarantined.revision)
                                    assertEquals(quarantined.copy(state = applied.state, revision = applied.revision,
                                        recognitionVersion = 1L, catalogVersion = 1L), applied,
                                        "APPLIED promotion must retain the exhausted local alert and original run/attempt/history bindings.")
                                    assertEquals(firstHistory, attemptItem(observerJournalClient, checkNotNull(firstDurable.attemptId)))
                                    assertEquals(secondHistory, attemptItem(observerJournalClient, checkNotNull(secondDurable.attemptId)))
                                    assertEquals(received, fresh.receive(event), "The original raw declaration and received acknowledgement are never repaired.")
                                    val published = publicPage(context)
                                    val body = json.readTree(published.body())
                                    assertEquals(setOf("schemaVersion", "revision", "items", "nextCursor"), body.properties().map { it.key }.toSet())
                                    assertEquals(1, body.get("items").size())
                                    assertEquals(json.readTree(recognition), body.get("items").get(0))
                                    assertPublicPrivacy(published.body())
                                    val writesAfterConfirmation = observerJournalClient.writes.get() + observer.writes.get()
                                    val duplicate = SupporterRecoveryCoordinator(fresh, freshJournal,
                                        Clock.fixed(thirdAt.plusSeconds(304), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                                    assertEquals(confirmed, duplicate)
                                    assertEquals(applied, freshJournal.read(duplicate.receipt))
                                    assertEquals(writesAfterConfirmation, observerJournalClient.writes.get() + observer.writes.get())
                                    assertEquals(3, traffic.attempted.get())
                                    assertEquals(3, traffic.requests.size)
                                    assertEquals(1, traffic.forwarded.get())
                                    assertEquals(1, traffic.completed.get())
                                    val duplicatePage = publicPage(context)
                                    assertEquals(published.body(), duplicatePage.body())
                                    assertEquals(published.headers().firstValue("ETag"), duplicatePage.headers().firstValue("ETag"))
                                    assertPublicPrivacy(duplicatePage.body())
                                }
                            }
                        } finally {
                            releaseThird.countDown()
                            executor.shutdown()
                            if (!executor.awaitTermination(60, SECONDS)) {
                                executor.shutdownNow()
                                assertTrue(executor.awaitTermination(10, SECONDS), "Owned publication executor did not terminate before client cleanup.")
                            }
                            assertTrue(executor.isTerminated, "The held producer must be joined before its clients close.")
                        }
                    }
                }
            }
        }
    }

    private class PublicationTraffic {
        val requests = CopyOnWriteArrayList<TransactWriteItemsRequest>()
        val attempted = AtomicInteger()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    /** Counts actual calls; the optional pre-send test hook never invents an SDK response. */
    private class PublicationRecordingClient(
        private val delegate: DynamoDbClient,
        private val traffic: PublicationTraffic,
        private val beforeEffect: (Int) -> Unit = {},
    ) : DynamoDbClient by delegate {
        private val recording = AtomicBoolean(false)
        val writes = AtomicInteger()
        fun recordPublicationEffects() = recording.set(true)

        // AWS service methods are Java defaults; Kotlin `by` alone does not
        // forward these calls. Every returned response is the actual delegate's.
        override fun putItem(request: PutItemRequest): PutItemResponse {
            writes.incrementAndGet(); return delegate.putItem(request)
        }
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse {
            writes.incrementAndGet(); return delegate.updateItem(request)
        }
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse = delegate.transactGetItems(request)
        override fun close() = delegate.close()
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            writes.incrementAndGet()
            val effect = recording.get() && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                traffic.requests.add(request)
                beforeEffect(traffic.attempted.incrementAndGet())
                traffic.forwarded.incrementAndGet()
            }
            val response = delegate.transactWriteItems(request)
            if (effect) traffic.completed.incrementAndGet()
            return response
        }
    }

    /** Read only two known owned UUID records: no Query/Scan, adoption, mutation or repair. */
    private fun attemptItem(client: DynamoDbClient, id: String): Map<String, AttributeValue> = client.getItem(
        GetItemRequest.builder().tableName(inboxTable).consistentRead(true).key(mapOf(
            "pk" to AttributeValue.builder().s(namespace).build(),
            "sk" to AttributeValue.builder().s("retry-attempt#$id").build(),
        )).build(),
    ).item().also { assertEquals("supporter-recovery-attempt-v1", it.getValue("kind").s()) }

    private fun assertAppliedReceipt(received: SupporterEventReceipt, applied: SupporterEventReceipt) {
        assertEquals(received.key, applied.key)
        assertEquals(received.rawPayloadSha256, applied.rawPayloadSha256)
        assertEquals(SupporterReceiptState.APPLIED, applied.state)
        assertEquals(1L, applied.recognitionVersion)
        assertEquals(1L, applied.catalogVersion)
    }

    private fun assertPublicPrivacy(text: String) {
        for (private in listOf(eventId, payloadSha256, "last-slot-private-sentinel", "last-slot-not-an-account",
            "privatePayment", "applicationUuid", "rawPayload", "mappingDeclaration", "recognitionVersion", "catalogVersion",
            "writerEpoch", "\"recovery\"", "\"attemptCount\"", "\"attemptId\"", "\"runId\"", "alertKind", "alertDelivery")) {
            assertFalse(text.contains(private), "Public response leaked private event/recovery/store metadata.")
        }
    }

    companion object {
        private const val eventId = "recovery-expiry-last-slot-event-001"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-expiry-last-slot-event-001","privatePayment":"last-slot-private-sentinel","applicationUuid":"last-slot-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"expiry-last-slot-recognition-001","tier":"Synthetic last-slot supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "b54ce08cfc0478ace9e736f7e663052c0ca6c23a799c9d0779a71c449488973d"
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
