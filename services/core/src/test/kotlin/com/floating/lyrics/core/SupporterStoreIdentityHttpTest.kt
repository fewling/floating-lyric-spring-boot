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

/** Exact cross-platform tuples and conflicting payload replay at real local store/HTTP boundaries. */
@Tag("local-dynamodb")
class SupporterStoreIdentityHttpTest {
    @Test
    fun `equal provider key text stays independent while a conflicting event replay cannot overwrite either supporter`() {
        val afdianKey = SupporterEventKey(SupporterPlatform.AFDIAN, "same-event-id")
        val kofiKey = SupporterEventKey(SupporterPlatform.KOFI, "same-event-id")
        val afdian = SyntheticMappedSupporterEvent(
            key = afdianKey,
            rawPayload = """{"synthetic":true,"provider":"afdian","event":"same-event-id","privatePayment":"afdian-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"shared-provider-recognition","tier":"Synthetic recurring supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        val kofi = SyntheticMappedSupporterEvent(
            key = kofiKey,
            rawPayload = """{"synthetic":true,"provider":"kofi","event":"same-event-id","privatePayment":"kofi-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"kofi","id":"shared-provider-recognition","supportedAt":"2026-12-01T02:03:04.123456Z","displayName":"Synthetic Ko-fi supporter","avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val afdianReceived = store.receive(afdian)
                val kofiReceived = store.receive(kofi)
                assertEquals(afdianKey, afdianReceived.key)
                assertEquals(kofiKey, kofiReceived.key)
                assertEquals("d96037be92347db080d18b7c48d26cac6a5a15e2c325eb5980858f218a58f6c8", afdianReceived.rawPayloadSha256)
                assertEquals("1000edf45853564e43ab98a659e3761084b188f4f6b5d8df50ffb7009d87fd0c", kofiReceived.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, afdianReceived.state)
                assertEquals(SupporterReceiptState.RECEIVED, kofiReceived.state)
                assertEquals(afdianReceived, store.receipt(afdianKey))
                assertEquals(kofiReceived, store.receipt(kofiKey))

                val afdianApplied = store.publish(afdianKey, expectedWriterEpoch = 1)
                val kofiApplied = store.publish(kofiKey, expectedWriterEpoch = 1)
                assertEquals(SupporterReceiptState.APPLIED, afdianApplied.state)
                assertEquals(SupporterReceiptState.APPLIED, kofiApplied.state)
                assertEquals(1L, afdianApplied.recognitionVersion)
                assertEquals(1L, kofiApplied.recognitionVersion)
                assertEquals(1L, afdianApplied.catalogVersion)
                assertEquals(2L, kofiApplied.catalogVersion)
                assertEquals(afdianReceived.rawPayloadSha256, afdianApplied.rawPayloadSha256)
                assertEquals(kofiReceived.rawPayloadSha256, kofiApplied.rawPayloadSha256)
                val published = publicPage(context)
                val items = json.readTree(published.body()).get("items")
                assertEquals(2, items.size(), "The platform is part of both event and recognition identity.")
                assertEquals(json.readTree(afdian.recognitionJson), items.get(0))
                assertEquals(json.readTree(kofi.recognitionJson), items.get(1))
                for (private in listOf("same-event-id", "privatePayment", "afdian-private", "kofi-private",
                    "recognitionVersion", "catalogVersion", "writerEpoch")) {
                    assertFalse(published.body().contains(private), "Public response leaked private inbox/store data.")
                }

                val conflictingAfdian = SyntheticMappedSupporterEvent(
                    key = afdianKey,
                    rawPayload = """{"synthetic":true,"provider":"afdian","event":"same-event-id","privatePayment":"changed-private"}"""
                        .toByteArray(Charsets.UTF_8),
                    recognitionJson = afdian.recognitionJson,
                    expectedRecognitionVersion = 0,
                )
                assertThrows(SupporterStoreConflictException::class.java) { store.receive(conflictingAfdian) }
                assertEquals(afdianApplied, store.receipt(afdianKey), "Conflicting raw bytes must not overwrite the original receipt.")
                assertEquals(kofiApplied, store.receipt(kofiKey), "An Afdian replay must not mutate the equal-text Ko-fi identity.")
                val afterConflict = publicPage(context)
                assertEquals(published.body(), afterConflict.body())
                assertEquals(published.headers().firstValue("ETag"), afterConflict.headers().firstValue("ETag"))

                // A rejected declaration must not poison later legitimate exact
                // retries. Receive keeps the original acknowledgement contract.
                assertEquals(afdianReceived, store.receive(afdian))
                assertEquals(kofiReceived, store.receive(kofi))
                assertEquals(afdianApplied, store.publish(afdianKey, expectedWriterEpoch = 1))
                assertEquals(kofiApplied, store.publish(kofiKey, expectedWriterEpoch = 1))
                assertEquals(afdianApplied, store.receipt(afdianKey))
                assertEquals(kofiApplied, store.receipt(kofiKey))
                val afterReplay = publicPage(context)
                assertEquals(published.body(), afterReplay.body())
                assertEquals(published.headers().firstValue("ETag"), afterReplay.headers().firstValue("ETag"))
            }
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
