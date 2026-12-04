package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

/** Labelled SDK write/read acknowledgement loss after actual local completion, not real packet loss or AWS parity. */
@Tag("local-dynamodb")
class SupporterStoreUnknownAcknowledgementHttpTest {
    @Test
    fun `lost publication and readback acknowledgements stay unconfirmed until a fresh writer confirms the one durable effect`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "unknown-ack-event-001")
        val event = SyntheticMappedSupporterEvent(
            key = key,
            rawPayload = """{"synthetic":true,"event":"unknown-ack-event-001","privatePayment":"unknown-ack-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"unknown-ack-recognition-001","tier":"Synthetic acknowledged supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val expectedApplied = SupporterEventReceipt(key,
            "a9a8664ad17d79c9cb2be8b185d55dc9ae38ba7f272353b7002bbb147c16c136",
            SupporterReceiptState.APPLIED, recognitionVersion = 1L, catalogVersion = 1L)
        val forwardedPublications = AtomicInteger()
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val faults = PublicationAcknowledgementClient(
                    LocalSupporterDynamoClient.connect(database.endpoint), forwardedPublications,
                )
                val (received, published) = DynamoSupporterStore(faults, settings).use { writer ->
                    writer.initializeSynthetic(writerEpoch = 1)
                    val receipt = writer.receive(event)
                    assertEquals(key, receipt.key)
                    assertEquals(expectedApplied.rawPayloadSha256, receipt.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                    assertEquals(receipt, writer.receipt(key))
                    faults.armOnePublicationAndReadbackLoss()

                    assertThrows(SupporterStoreUnconfirmedException::class.java) {
                        writer.publish(key, expectedWriterEpoch = 1)
                    }
                    assertEquals(1, forwardedPublications.get(), "One real publication request must have reached the SDK.")
                    assertEquals(1, faults.completedWriteAcknowledgementsDiscarded.get(),
                        "The injected write failure must occur after the actual SDK transaction returned successfully.")
                    assertEquals(1, faults.completedReadAcknowledgementsDiscarded.get(),
                        "The injected readback failure must occur after an actual SDK read completed.")

                    // The ordinary Spring reader uses a different real client,
                    // so it must see the committed row despite the caller's
                    // unconfirmed acknowledgement. No rollback is inferred.
                    val response = publicPage(context)
                    val items = json.readTree(response.body()).get("items")
                    assertEquals(1, items.size())
                    assertEquals(json.readTree(event.recognitionJson), items.get(0))
                    for (private in listOf("unknown-ack-event-001", "privatePayment", "unknown-ack-private",
                        "recognitionVersion", "catalogVersion", "writerEpoch")) {
                        assertFalse(response.body().contains(private), "Public response leaked private inbox/store data.")
                    }
                    receipt to response
                }

                // The faulted writer/client is now closed. Reconstruct a fresh
                // actual client/store against the same database, with no table
                // recreation, initialization or out-of-band inbox repair.
                val freshClient = PublicationAcknowledgementClient(
                    LocalSupporterDynamoClient.connect(database.endpoint), forwardedPublications,
                ).apply { recordPublicationsWithoutFaults() }
                DynamoSupporterStore(freshClient, settings).use { fresh ->
                    val confirmed = checkNotNull(fresh.receipt(key))
                    assertEquals(expectedApplied, confirmed, "Fresh durable state must match the one literal applied receipt.")
                    assertEquals(confirmed, fresh.publish(key, expectedWriterEpoch = 1))
                    assertEquals(received, fresh.receive(event), "Exact receive replay returns the original acknowledgement.")
                    assertEquals(confirmed, fresh.receipt(key))
                    assertEquals(confirmed, fresh.publish(key, expectedWriterEpoch = 1))
                    assertEquals(1, forwardedPublications.get(),
                        "Fresh exact retries must not submit another publication transaction.")
                    val replayed = publicPage(context)
                    assertEquals(published.body(), replayed.body())
                    assertEquals(published.headers().firstValue("ETag"), replayed.headers().firstValue("ETag"))
                }
            }
        }
    }

    /**
     * Test-owned SDK-boundary fault injection only. Every response first comes
     * from the real client; exactly one completed publication response and its
     * following completed inbox read response are then deliberately discarded.
     */
    private class PublicationAcknowledgementClient(
        private val delegate: DynamoDbClient,
        private val forwardedPublications: AtomicInteger,
    ) : DynamoDbClient by delegate {
        private val tracking = AtomicBoolean(false)
        private val discardNextPublicationAck = AtomicBoolean(false)
        private val discardNextReadAck = AtomicBoolean(false)
        val completedWriteAcknowledgementsDiscarded = AtomicInteger()
        val completedReadAcknowledgementsDiscarded = AtomicInteger()

        fun armOnePublicationAndReadbackLoss() {
            tracking.set(true)
            discardNextPublicationAck.set(true)
        }

        fun recordPublicationsWithoutFaults() = tracking.set(true)

        // AWS service operations are Java defaults: Kotlin `by` alone does not
        // forward them. Keep every real store call explicit, including Update.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)

        override fun getItem(request: GetItemRequest): GetItemResponse {
            val response = delegate.getItem(request)
            if (discardNextReadAck.compareAndSet(true, false)) {
                completedReadAcknowledgementsDiscarded.incrementAndGet()
                throw SdkClientException.create("Synthetic test: completed inbox read acknowledgement discarded.")
            }
            return response
        }

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            // Plan-CAS ConditionCheck/Update-only transactions are forwarded but
            // are not the publication fault target. Initialization is unarmed.
            val publication = tracking.get() && request.transactItems().any { it.put() != null }
            if (publication) forwardedPublications.incrementAndGet()
            val response = delegate.transactWriteItems(request)
            if (publication && discardNextPublicationAck.compareAndSet(true, false)) {
                completedWriteAcknowledgementsDiscarded.incrementAndGet()
                discardNextReadAck.set(true)
                throw SdkClientException.create("Synthetic test: committed publication acknowledgement discarded.")
            }
            return response
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
