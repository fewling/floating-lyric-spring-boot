package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Large local public catalog plus one raw-size rejection/recovery, not complete encoded-limit coverage. */
@Tag("local-dynamodb")
class SupporterStoreLargeCatalogHttpTest {
    @Test
    fun `a catalog larger than one item survives oversized raw event rejection and a legitimate same-key retry`() {
        val a = SupporterFixture("large-recognition-a", 10, "Large supporter a: " + "A".repeat(90_000))
        val b = SupporterFixture("large-recognition-b", 50, "Large supporter b: " + "B".repeat(90_000))
        val c = SupporterFixture("large-recognition-c", 30, "Large supporter c: " + "C".repeat(90_000))
        val d = SupporterFixture("large-recognition-d", 20, "Large supporter d: " + "D".repeat(90_000))
        val e = SupporterFixture("large-recognition-e", 40, "Large supporter e: " + "E".repeat(90_000))
        // Literal expected rank order intentionally differs from both insertion
        // and recognition-key order; no production sorting helper is used.
        val expected = listOf(b, e, c, d, a)
        val insertionOrder = listOf(c, a, e, b, d)
        val recoveryFixture = SupporterFixture("large-recognition-f", 60, "Recovered bounded supporter")
        val recovery = recoveryFixture.event()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val appliedByKey = linkedMapOf<SupporterEventKey, SupporterEventReceipt>()
                for ((index, fixture) in insertionOrder.withIndex()) {
                    val event = fixture.event()
                    assertTrue(event.recognitionJson.toByteArray(Charsets.UTF_8).size < 131_072,
                        "Each fixed mapping must individually fit the admitted mapping bound.")
                    val received = store.receive(event)
                    assertEquals(SupporterReceiptState.RECEIVED, received.state)
                    val applied = store.publish(event.key, expectedWriterEpoch = 1)
                    assertEquals(SupporterReceiptState.APPLIED, applied.state)
                    assertEquals(received.rawPayloadSha256, applied.rawPayloadSha256)
                    assertEquals(1L, applied.recognitionVersion)
                    assertEquals(index.toLong() + 1L, applied.catalogVersion)
                    assertEquals(applied, store.receipt(event.key))
                    appliedByKey[event.key] = applied
                }
                val published = publicPage(context)
                assertLargeCatalog(published, expected)
                for ((key, receipt) in appliedByKey) assertEquals(receipt, store.receipt(key))

                // This is valid opaque raw JSON, exactly one byte beyond the
                // declared 65,536-byte raw payload cap. The public mapping and
                // fresh event identity are otherwise the same as the good retry.
                val oversizedRaw = ("{\"synthetic\":true,\"padding\":\"" + "x".repeat(65_506) + "\"}")
                    .toByteArray(Charsets.UTF_8)
                assertEquals(65_537, oversizedRaw.size)
                val oversized = SyntheticMappedSupporterEvent(recovery.key, oversizedRaw,
                    recovery.recognitionJson, expectedRecognitionVersion = 0)
                assertNull(store.receipt(recovery.key))
                assertThrows(SupportersUnavailableException::class.java) { store.receive(oversized) }
                assertNull(store.receipt(recovery.key), "An oversized input must not leave a durable receipt that poisons the good retry.")
                for ((key, receipt) in appliedByKey) assertEquals(receipt, store.receipt(key))
                val afterRejection = publicPage(context)
                assertTrue(published.body() == afterRejection.body(), "Oversized receive changed the complete public catalog bytes.")
                assertEquals(published.headers().firstValue("ETag"), afterRejection.headers().firstValue("ETag"))

                // Same exact key and expected version, with the legitimate small
                // raw payload. All five large recognitions must remain intact.
                val recoveredReceived = store.receive(recovery)
                assertEquals(SupporterReceiptState.RECEIVED, recoveredReceived.state)
                val recoveredApplied = store.publish(recovery.key, expectedWriterEpoch = 1)
                assertEquals(SupporterReceiptState.APPLIED, recoveredApplied.state)
                assertEquals(recoveredReceived.rawPayloadSha256, recoveredApplied.rawPayloadSha256)
                assertEquals(1L, recoveredApplied.recognitionVersion)
                assertEquals(6L, recoveredApplied.catalogVersion)
                assertEquals(recoveredApplied, store.receipt(recovery.key))
                for ((key, receipt) in appliedByKey) assertEquals(receipt, store.receipt(key))
                val recoveredPage = publicPage(context)
                assertLargeCatalog(recoveredPage, listOf(recoveryFixture) + expected)
                assertEquals(recoveredReceived, store.receive(recovery))
                assertEquals(recoveredApplied, store.publish(recovery.key, expectedWriterEpoch = 1))
                assertEquals(recoveredApplied, store.receipt(recovery.key), "Exact retries must not advance the applied versions.")
            }
        }
    }

    private data class SupporterFixture(val key: String, val rank: Long, val displayName: String) {
        fun event(): SyntheticMappedSupporterEvent = SyntheticMappedSupporterEvent(
            key = SupporterEventKey(SupporterPlatform.AFDIAN, "large-event-$key"),
            rawPayload = """{"synthetic":true,"event":"large-event-$key","privatePayment":"large-private"}"""
                .toByteArray(Charsets.UTF_8),
            recognitionJson = """{"platform":"afdian","userId":"$key","tier":"Synthetic size supporter","rank":$rank,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":"$displayName","avatarUrl":null}""",
            expectedRecognitionVersion = 0,
        )
    }

    private fun assertLargeCatalog(response: HttpResponse<String>, expected: List<SupporterFixture>) {
        val responseBytes = response.body().toByteArray(Charsets.UTF_8).size
        assertTrue(responseBytes > 400 * 1024, "The actual HTTP representation must exceed one 400 KiB item.")
        assertTrue(responseBytes < 1024 * 1024, "The fixture must stay below the public 1 MiB cap.")
        val items = json.readTree(response.body()).get("items")
        assertEquals(expected.size, items.size())
        for ((index, fixture) in expected.withIndex()) {
            val item = items.get(index)
            assertEquals(setOf("platform", "userId", "tier", "rank", "supporterSince", "lastSupportAt",
                "active", "displayName", "avatarUrl"), item.properties().map { it.key }.toSet())
            assertEquals("afdian", item.get("platform").stringValue())
            assertEquals(fixture.key, item.get("userId").stringValue(), "Wrong complete key/order at index $index.")
            assertEquals(fixture.rank, item.get("rank").longValue())
            // Boolean comparison avoids dumping a 90 KiB value into a failing
            // assertion log while still comparing every exact UTF-8-backed char.
            assertTrue(fixture.displayName == item.get("displayName").stringValue(),
                "Full display name differs/truncates for ${fixture.key}.")
            assertEquals("Synthetic size supporter", item.get("tier").stringValue())
            assertEquals("2024-01-02T03:04:05.123456Z", item.get("supporterSince").stringValue())
            assertEquals("2026-11-20T08:09:10Z", item.get("lastSupportAt").stringValue())
            assertFalse(item.get("active").booleanValue())
            assertTrue(item.get("avatarUrl").isNull)
        }
        for (private in listOf("large-event-", "privatePayment", "large-private", "recognitionVersion", "catalogVersion", "writerEpoch")) {
            assertFalse(response.body().contains(private), "Public response leaked private event/store data.")
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
