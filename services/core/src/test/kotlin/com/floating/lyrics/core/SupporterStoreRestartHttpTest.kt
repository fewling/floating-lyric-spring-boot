package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Ordinary local persistence/replay sequence, not crash or AWS durability parity. */
@Tag("local-dynamodb")
class SupporterStoreRestartHttpTest {
    @Test
    fun `a pending receipt survives ordinary database and Spring restart then publishes exactly once`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "restart-event-001")
        val event = SyntheticMappedSupporterEvent(
            key = key,
            rawPayload = """{"synthetic":true,"event":"restart-event-001","privatePayment":"not-public"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"restart-recognition-001","tier":"Restart supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val received = startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())

                val receipt = store.receive(event)
                assertEquals(key, receipt.key)
                assertEquals("b514dc2cb96a4d614bbc75e3b4aec46706aed430677ae10c8caab078e5d8a806", receipt.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                assertNull(receipt.recognitionVersion)
                assertNull(receipt.catalogVersion)
                assertEquals(receipt, store.receipt(key))
                val stillPending = publicPage(context)
                assertEquals(empty.body(), stillPending.body(), "Receiving is not publication.")
                assertEquals(empty.headers().firstValue("ETag"), stillPending.headers().firstValue("ETag"))
                receipt
            }

            // Spring and its SDK client are closed before the owned database is
            // ordinarily stopped. No table creation or initialization runs again.
            database.stop()
            database.restart()

            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                assertEquals(received, store.receipt(key), "The original pending receipt must survive reopening.")
                assertEquals(received, store.receive(event), "Exact replay returns the original durable acknowledgement.")
                assertEquals(received, store.receipt(key))
                assertEquals(0, json.readTree(publicPage(context).body()).get("items").size(),
                    "Neither restart nor receive replay may implicitly apply the event.")

                val applied = store.publish(key, expectedWriterEpoch = 1)
                assertEquals(SupporterReceiptState.APPLIED, applied.state)
                assertEquals(received.rawPayloadSha256, applied.rawPayloadSha256)
                assertEquals(1L, applied.recognitionVersion)
                assertEquals(1L, applied.catalogVersion)
                assertEquals(applied, store.receipt(key))

                val published = publicPage(context)
                val body = json.readTree(published.body())
                assertEquals(1, body.get("items").size())
                assertEquals(json.readTree(event.recognitionJson), body.get("items").get(0))
                for (private in listOf("restart-event-001", "privatePayment", "not-public", "recognitionVersion", "catalogVersion", "writerEpoch")) {
                    assertFalse(published.body().contains(private), "Public response leaked private event/store data.")
                }

                // Receive retains its original acknowledgement contract; the
                // separate current receipt remains APPLIED after both replays.
                assertEquals(received, store.receive(event))
                assertEquals(applied, store.receipt(key))
                assertEquals(applied, store.publish(key, expectedWriterEpoch = 1))
                val replayed = publicPage(context)
                assertEquals(published.body(), replayed.body(), "Exact replay must not create another public effect.")
                assertEquals(published.headers().firstValue("ETag"), replayed.headers().firstValue("ETag"))
                assertEquals(applied, store.receipt(key), "Exact replay must not advance either durable version.")
            }
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
