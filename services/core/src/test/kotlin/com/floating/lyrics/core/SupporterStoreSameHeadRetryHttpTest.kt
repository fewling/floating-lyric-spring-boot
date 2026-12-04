package com.floating.lyrics.core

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
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

/** Deliberately withheld SDK send and durable same-head retry; not real TCP loss or in-flight cloud timing. */
@Tag("local-dynamodb")
class SupporterStoreSameHeadRetryHttpTest {
    @Test
    fun `a fresh writer retries an unconfirmed same-head publication with its identical durable request identity`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "same-head-retry-event-001")
        val event = SyntheticMappedSupporterEvent(
            key = key,
            rawPayload = """{"synthetic":true,"event":"same-head-retry-event-001","privatePayment":"same-head-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"same-head-recognition-001","tier":"Synthetic retry supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val firstCaptured = AtomicReference<TransactWriteItemsRequest?>()
        val retryCaptured = AtomicReference<TransactWriteItemsRequest?>()
        val traffic = PublicationTraffic()
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val withheld = PublicationRecordingClient(
                    LocalSupporterDynamoClient.connect(database.endpoint), firstCaptured, traffic,
                )
                val received = DynamoSupporterStore(withheld, settings).use { writer ->
                    writer.initializeSynthetic(writerEpoch = 1)
                    val receipt = writer.receive(event)
                    assertEquals(key, receipt.key)
                    assertEquals("4a84a97983b0d01c3fc3d6e5ae9da968e1350287f020f3acbb74f6f8e65677d8", receipt.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                    assertEquals(receipt, writer.receipt(key))
                    withheld.recordAndWithholdNextPublication()

                    assertThrows(SupporterStoreUnconfirmedException::class.java) {
                        writer.publish(key, expectedWriterEpoch = 1)
                    }
                    checkNotNull(firstCaptured.get()) { "The intended actual publication request was never constructed." }
                    assertEquals(1, withheld.withheldPublications.get())
                    assertEquals(0, traffic.forwarded.get(), "The test deliberately withheld, rather than sent, the first publication request.")
                    assertEquals(0, traffic.completed.get())
                    assertEquals(receipt, writer.receipt(key))
                    assertEquals(0, json.readTree(publicPage(context).body()).get("items").size())
                    // The empty public read is an observation, not evidence that
                    // an arbitrary in-flight/unknown write has rolled back.
                    receipt
                }

                // Old store/client closed. The fresh writer is not given the
                // captured request/token/plan; those are assertion-only values.
                // All state reconstruction comes through its new real SDK client.
                val retrying = PublicationRecordingClient(
                    LocalSupporterDynamoClient.connect(database.endpoint), retryCaptured, traffic,
                ).apply { recordRealPublications() }
                DynamoSupporterStore(retrying, settings).use { fresh ->
                    assertEquals(received, fresh.receipt(key))
                    assertEquals(received, fresh.receive(event))
                    val applied = fresh.publish(key, expectedWriterEpoch = 1)
                    assertEquals(SupporterReceiptState.APPLIED, applied.state)
                    assertEquals(received.rawPayloadSha256, applied.rawPayloadSha256)
                    assertEquals(1L, applied.recognitionVersion)
                    assertEquals(1L, applied.catalogVersion)
                    assertEquals(applied, fresh.receipt(key))

                    val originalRequest = checkNotNull(firstCaptured.get())
                    val retriedRequest = checkNotNull(retryCaptured.get())
                    assertFalse(originalRequest.clientRequestToken().isNullOrBlank())
                    assertEquals(originalRequest.clientRequestToken(), retriedRequest.clientRequestToken(),
                        "Same-head uncertainty must reuse the persisted publication token.")
                    assertEquals(originalRequest.transactItems(), retriedRequest.transactItems(),
                        "A fresh writer must reconstruct the exact same transaction payload.")
                    assertTrue(originalRequest.equalsBySdkFields(retriedRequest),
                        "Every modeled request field must stay identical, not only the token.")
                    assertEquals(1, traffic.forwarded.get())
                    assertEquals(1, traffic.completed.get(), "Exactly one actual forwarded publication must have completed successfully.")

                    val published = publicPage(context)
                    val items = json.readTree(published.body()).get("items")
                    assertEquals(1, items.size())
                    assertEquals(json.readTree(event.recognitionJson), items.get(0))
                    for (private in listOf("same-head-retry-event-001", "privatePayment", "same-head-private",
                        "recognitionVersion", "catalogVersion", "writerEpoch")) {
                        assertFalse(published.body().contains(private), "Public response leaked private event/store data.")
                    }
                    assertEquals(received, fresh.receive(event))
                    assertEquals(applied, fresh.publish(key, expectedWriterEpoch = 1))
                    assertEquals(applied, fresh.receipt(key))
                    assertEquals(1, traffic.forwarded.get())
                    assertEquals(1, traffic.completed.get())
                    val repeated = publicPage(context)
                    assertEquals(published.body(), repeated.body())
                    assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                }
            }
        }
    }

    private class PublicationTraffic {
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    /**
     * Test-owned pre-send fault. Only the first armed publication is withheld;
     * no synthetic response is returned. All plan/read operations and the later
     * retry are forwarded to the real SDK/database unchanged.
     */
    private class PublicationRecordingClient(
        private val delegate: DynamoDbClient,
        private val captured: AtomicReference<TransactWriteItemsRequest?>,
        private val traffic: PublicationTraffic,
    ) : DynamoDbClient by delegate {
        private val tracking = AtomicBoolean(false)
        private val withholdNext = AtomicBoolean(false)
        val withheldPublications = AtomicInteger()

        fun recordAndWithholdNextPublication() {
            tracking.set(true)
            withholdNext.set(true)
        }

        fun recordRealPublications() = tracking.set(true)

        // These are Java default SDK operations; Kotlin `by` alone does not
        // forward them. The response for every forwarded call is actual SDK data.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            // Initialization is unarmed; ConditionCheck/Update-only plan CAS
            // transactions are real calls, not this publication fault target.
            val publication = tracking.get() && request.transactItems().any { it.put() != null }
            if (publication) {
                captured.compareAndSet(null, request)
                if (withholdNext.compareAndSet(true, false)) {
                    withheldPublications.incrementAndGet()
                    throw SdkClientException.create("Synthetic test: publication request withheld before SDK send.")
                }
                traffic.forwarded.incrementAndGet()
            }
            val response = delegate.transactWriteItems(request)
            if (publication) traffic.completed.incrementAndGet()
            return response
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
