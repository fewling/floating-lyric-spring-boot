package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse
import tools.jackson.databind.json.JsonMapper

/** Scheduling-controlled real local CAS loss/recovery, not simulated SDK results or cloud contention parity. */
@Tag("local-dynamodb")
class SupporterStoreCompetingRetryHttpTest {
    @Test
    fun `a losing publication retries a different recognition without erasing the winning supporter`() {
        val eventA = event("competing-event-a", "competing-recognition-a", 30)
        val eventB = event("competing-event-b", "competing-recognition-b", 20)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val writerA = context.getBean(SharedSupporterStore::class.java)
                writerA.initializeSynthetic(writerEpoch = 1)
                val receivedA = writerA.receive(eventA)
                assertEquals(SupporterReceiptState.RECEIVED, receivedA.state)
                val scheduled = OneShotPublicationBarrier(LocalSupporterDynamoClient.connect(database.endpoint))
                DynamoSupporterStore(scheduled, SupporterDynamoSettings(inboxTable, catalogTable, namespace)).use { writerB ->
                    val receivedB = writerB.receive(eventB)
                    assertEquals(SupporterReceiptState.RECEIVED, receivedB.state)
                    val executor = Executors.newSingleThreadExecutor { task ->
                        Thread(task, "supporter-losing-writer").apply { isDaemon = true }
                    }
                    try {
                        val firstB = executor.submit(Callable {
                            try {
                                writerB.publish(eventB.key, expectedWriterEpoch = 1)
                            } catch (_: SupporterStoreConflictException) {
                                // Known stale-CAS rejection is permitted once;
                                // a later normal retry must actually recover.
                                null
                            }
                        })
                        assertTrue(scheduled.awaitBlocked(), "Writer B did not reach its real publication request.")

                        val appliedA = writerA.publish(eventA.key, expectedWriterEpoch = 1)
                        assertEquals(SupporterReceiptState.APPLIED, appliedA.state)
                        assertEquals(1L, appliedA.recognitionVersion)
                        assertEquals(1L, appliedA.catalogVersion)
                        assertEquals(appliedA, writerA.receipt(eventA.key))
                        val winnerPage = publicPage(context)
                        val winnerItems = json.readTree(winnerPage.body()).get("items")
                        assertEquals(1, winnerItems.size())
                        assertEquals(json.readTree(eventA.recognitionJson), winnerItems.get(0))
                        assertEquals(receivedB, writerB.receipt(eventB.key))

                        scheduled.release()
                        val initialBResult = firstB.get(20, SECONDS)
                        assertTrue(scheduled.conditionalCancellationObserved.get(),
                            "The scheduled stale request must really reach DynamoDB and be conditionally rejected.")
                        // Automatic safe rebase/recovery within the first call
                        // is also allowed; never demand failure for its own sake.
                        if (initialBResult != null) {
                            assertEquals(SupporterReceiptState.APPLIED, initialBResult.state)
                            assertEquals(1L, initialBResult.recognitionVersion)
                            assertEquals(2L, initialBResult.catalogVersion)
                        } else {
                            assertEquals(receivedB, writerB.receipt(eventB.key))
                            val afterLoss = publicPage(context)
                            assertEquals(winnerPage.body(), afterLoss.body(), "A rejected stale publication must not erase A.")
                            assertEquals(winnerPage.headers().firstValue("ETag"), afterLoss.headers().firstValue("ETag"))
                        }
                        assertEquals(appliedA, writerA.receipt(eventA.key), "The losing request must not change A's receipt.")

                        // No raw inbox edit, reinitialization, new event key or
                        // expected-version change is allowed to repair the loss.
                        val appliedB = writerB.publish(eventB.key, expectedWriterEpoch = 1)
                        assertEquals(SupporterReceiptState.APPLIED, appliedB.state)
                        assertEquals(receivedB.rawPayloadSha256, appliedB.rawPayloadSha256)
                        assertEquals(1L, appliedB.recognitionVersion)
                        assertEquals(2L, appliedB.catalogVersion)
                        assertEquals(appliedB, writerB.receipt(eventB.key))
                        assertEquals(appliedA, writerA.receipt(eventA.key))
                        val published = publicPage(context)
                        val items = json.readTree(published.body()).get("items")
                        assertEquals(2, items.size(), "Recovery must retain both different recognition keys.")
                        assertEquals(json.readTree(eventA.recognitionJson), items.get(0))
                        assertEquals(json.readTree(eventB.recognitionJson), items.get(1))
                        for (private in listOf("competing-event-a", "competing-event-b", "privatePayment", "not-public",
                            "recognitionVersion", "catalogVersion", "writerEpoch")) {
                            assertFalse(published.body().contains(private), "Public response leaked private inbox/store data.")
                        }

                        assertEquals(receivedB, writerB.receive(eventB))
                        assertEquals(appliedB, writerB.publish(eventB.key, expectedWriterEpoch = 1))
                        assertEquals(appliedA, writerA.receipt(eventA.key))
                        assertEquals(appliedB, writerB.receipt(eventB.key))
                        val duplicate = publicPage(context)
                        assertEquals(published.body(), duplicate.body())
                        assertEquals(published.headers().firstValue("ETag"), duplicate.headers().firstValue("ETag"))
                    } finally {
                        scheduled.release()
                        executor.shutdown()
                        if (!executor.awaitTermination(20, SECONDS)) {
                            executor.shutdownNow()
                            assertTrue(executor.awaitTermination(10, SECONDS), "Owned writer executor did not stop.")
                        }
                    }
                }
            }
        }
    }

    /**
     * Test-owned scheduling only: pause the first armed transaction containing a
     * Put (publication), not a possible ConditionCheck/Update-only plan CAS. Every
     * operation/response is the actual SDK/database's; the single blocked request
     * is forwarded unchanged after the release. No item keys/values are asserted.
     */
    private class OneShotPublicationBarrier(private val delegate: DynamoDbClient) : DynamoDbClient by delegate {
        private val first = AtomicBoolean(true)
        private val blocked = CountDownLatch(1)
        private val released = CountDownLatch(1)
        val conditionalCancellationObserved = AtomicBoolean(false)

        fun awaitBlocked(): Boolean = blocked.await(15, SECONDS)
        fun release() = released.countDown()

        // These SDK operations are Java default methods. Kotlin's `by` forwards
        // abstract methods only; explicitly forward the real calls used here.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val scheduled = request.transactItems().any { it.put() != null } && first.compareAndSet(true, false)
            if (scheduled) {
                blocked.countDown()
                check(released.await(20, SECONDS)) { "Scheduling barrier was not released in time." }
            }
            return try {
                delegate.transactWriteItems(request)
            } catch (error: TransactionCanceledException) {
                if (scheduled && error.cancellationReasons().any { it.code() == "ConditionalCheckFailed" }) {
                    conditionalCancellationObserved.set(true)
                }
                throw error
            }
        }
    }

    private fun event(eventId: String, recognitionId: String, rank: Int): SyntheticMappedSupporterEvent =
        SyntheticMappedSupporterEvent(
            key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId),
            rawPayload = """{"synthetic":true,"event":"$eventId","privatePayment":"not-public"}""".toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"$recognitionId","tier":"Competing supporter","rank":$rank,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":true,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
