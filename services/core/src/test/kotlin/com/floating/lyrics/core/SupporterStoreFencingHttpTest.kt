package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Local fixed-epoch/version rejection and legitimate recovery; no epoch rotation is claimed. */
@Tag("local-dynamodb")
class SupporterStoreFencingHttpTest {
    @Test
    fun `writer and recognition fences reject stale publication without poisoning a legitimate later update`() {
        val first = SyntheticMappedSupporterEvent(
            key = SupporterEventKey(SupporterPlatform.AFDIAN, "fenced-first-001"),
            rawPayload = """{"synthetic":true,"event":"fenced-first-001","privatePayment":"fenced-first-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"fenced-recognition-001","tier":"Initial supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val stale = SyntheticMappedSupporterEvent(
            key = SupporterEventKey(SupporterPlatform.AFDIAN, "fenced-stale-001"),
            rawPayload = """{"synthetic":true,"event":"fenced-stale-001","privatePayment":"fenced-stale-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"fenced-recognition-001","tier":"Stale timestamp claimant","rank":99,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-12-03T08:09:10Z","active":true,"displayName":"Stale claimant","avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val next = SyntheticMappedSupporterEvent(
            key = SupporterEventKey(SupporterPlatform.AFDIAN, "fenced-next-001"),
            rawPayload = """{"synthetic":true,"event":"fenced-next-001","privatePayment":"fenced-next-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"fenced-recognition-001","tier":"Legitimate updated supporter","rank":20,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-21T08:09:10Z","active":true,"displayName":"Synthetic updated supporter","avatarUrl":null}""",
            expectedRecognitionVersion = 1,
        )
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 7)
                val firstReceived = store.receive(first)
                assertEquals(SupporterReceiptState.RECEIVED, firstReceived.state)
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())

                assertThrows(SupporterStoreConflictException::class.java) {
                    store.publish(first.key, expectedWriterEpoch = 6)
                }
                assertEquals(firstReceived, store.receipt(first.key))
                val afterEpochRejection = publicPage(context)
                assertEquals(empty.body(), afterEpochRejection.body())
                assertEquals(empty.headers().firstValue("ETag"), afterEpochRejection.headers().firstValue("ETag"))

                // Same received event, same desired value: a correct-epoch
                // retry must succeed after the earlier writer rejection.
                val firstApplied = store.publish(first.key, expectedWriterEpoch = 7)
                assertEquals(SupporterReceiptState.APPLIED, firstApplied.state)
                assertEquals(firstReceived.rawPayloadSha256, firstApplied.rawPayloadSha256)
                assertEquals(1L, firstApplied.recognitionVersion)
                assertEquals(1L, firstApplied.catalogVersion)
                assertEquals(firstApplied, store.receipt(first.key))
                val initialPage = publicPage(context)
                val initialItems = json.readTree(initialPage.body()).get("items")
                assertEquals(1, initialItems.size())
                assertEquals(json.readTree(first.recognitionJson), initialItems.get(0))

                val staleReceived = store.receive(stale)
                assertEquals(SupporterReceiptState.RECEIVED, staleReceived.state)
                // Its later-looking timestamp is not authority to replace an
                // already-versioned recognition with expected version0.
                assertThrows(SupporterStoreConflictException::class.java) {
                    store.publish(stale.key, expectedWriterEpoch = 7)
                }
                assertEquals(staleReceived, store.receipt(stale.key))
                assertEquals(firstApplied, store.receipt(first.key))
                val afterVersionRejection = publicPage(context)
                assertEquals(initialPage.body(), afterVersionRejection.body())
                assertEquals(initialPage.headers().firstValue("ETag"), afterVersionRejection.headers().firstValue("ETag"))

                val nextReceived = store.receive(next)
                assertEquals(SupporterReceiptState.RECEIVED, nextReceived.state)
                val nextApplied = store.publish(next.key, expectedWriterEpoch = 7)
                assertEquals(SupporterReceiptState.APPLIED, nextApplied.state)
                assertEquals(nextReceived.rawPayloadSha256, nextApplied.rawPayloadSha256)
                assertEquals(2L, nextApplied.recognitionVersion)
                assertEquals(2L, nextApplied.catalogVersion)
                assertEquals(nextApplied, store.receipt(next.key))
                assertEquals(firstApplied, store.receipt(first.key), "A later recognition update must not rewrite an earlier event receipt.")
                assertEquals(staleReceived, store.receipt(stale.key), "The stale declaration must remain pending, not be silently applied or discarded.")
                val updatedPage = publicPage(context)
                val updatedItems = json.readTree(updatedPage.body()).get("items")
                assertEquals(1, updatedItems.size(), "Updating one recognition must replace it rather than append a duplicate.")
                assertEquals(json.readTree(next.recognitionJson), updatedItems.get(0))
                for (private in listOf("fenced-first-001", "fenced-stale-001", "fenced-next-001", "privatePayment",
                    "fenced-first-private", "fenced-stale-private", "fenced-next-private", "Stale timestamp claimant",
                    "recognitionVersion", "catalogVersion", "writerEpoch")) {
                    assertFalse(updatedPage.body().contains(private), "Public response leaked private or rejected event/store data.")
                }
            }
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
