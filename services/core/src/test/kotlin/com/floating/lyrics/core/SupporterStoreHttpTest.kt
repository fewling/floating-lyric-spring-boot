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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** One real local database -> shared receipt/publication -> existing HTTP tracer. */
@Tag("local-dynamodb")
class SupporterStoreHttpTest {
    @Test
    fun `one synthetic mapped event is durably receipted and fenced into the existing public supporter read`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                // Writer authority is established explicitly on a new synthetic
                // store, not inferred from a provider timestamp or first event.
                store.initializeSynthetic(writerEpoch = 1)
                val key = SupporterEventKey(SupporterPlatform.AFDIAN, "synthetic-event-001")
                val event = SyntheticMappedSupporterEvent(
                    key = key,
                    rawPayload = """{"synthetic":true,"provider":"afdian","event":"synthetic-event-001","amount":"synthetic-private-amount","applicationUuid":"synthetic-not-an-account-link"}"""
                        .toByteArray(Charsets.UTF_8),
                    recognitionJson = """{"platform":"afdian","userId":"synthetic-recognition-001","tier":"Synthetic recurring supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
                    expectedRecognitionVersion = 0,
                )
                val received = store.receive(event)
                assertEquals(key, received.key)
                assertEquals("71b672b5373cee10de537a981a185ebe440664e581cf188564d01c913dfae80f", received.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, received.state)
                assertEquals(received, store.receipt(key), "An acknowledgement requires exact durable receipt readback.")
                val applied = store.publish(key, expectedWriterEpoch = 1)
                assertEquals(SupporterReceiptState.APPLIED, applied.state)
                assertEquals(1L, applied.recognitionVersion)
                assertEquals(1L, applied.catalogVersion)
                assertEquals(applied, store.receipt(key), "Applied receipt and public effect must commit together.")

                val response = publicPage(context)
                assertEquals(200, response.statusCode())
                val body = JsonMapper.builder().build().readTree(response.body())
                assertEquals(1, body.get("schemaVersion").intValue())
                assertTrue(Regex("[0-9a-f]{64}").matches(body.get("revision").stringValue()))
                assertTrue(body.get("nextCursor").isNull)
                assertEquals(1, body.get("items").size())
                val supporter = body.get("items").get(0)
                assertEquals(setOf("platform", "userId", "tier", "rank", "supporterSince", "lastSupportAt",
                    "active", "displayName", "avatarUrl"), supporter.properties().map { it.key }.toSet())
                assertEquals("afdian", supporter.get("platform").stringValue())
                assertEquals("synthetic-recognition-001", supporter.get("userId").stringValue())
                assertEquals("Synthetic recurring supporter", supporter.get("tier").stringValue())
                assertEquals(30L, supporter.get("rank").longValue())
                assertEquals("2024-01-02T03:04:05.123456Z", supporter.get("supporterSince").stringValue())
                assertEquals("2026-11-20T08:09:10Z", supporter.get("lastSupportAt").stringValue())
                assertFalse(supporter.get("active").booleanValue())
                assertTrue(supporter.get("displayName").isNull)
                assertTrue(supporter.get("avatarUrl").isNull)
                assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
                assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
                assertTrue(Regex("\"[0-9a-f]{64}\"").matches(response.headers().firstValue("ETag").orElseThrow()))
                for (private in listOf("synthetic-private-amount", "synthetic-not-an-account-link", "amount",
                    "applicationUuid", "synthetic-event-001", "recognitionVersion", "writerEpoch")) {
                    assertFalse(response.body().contains(private), "Public response leaked a private inbox/store field.")
                }
            }
        }
    }

}
