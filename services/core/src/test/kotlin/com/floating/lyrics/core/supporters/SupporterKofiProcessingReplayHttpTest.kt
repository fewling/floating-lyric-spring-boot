package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.function.Supplier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.AbstractBeanDefinition
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Actual form/CLI/cursor/replay/restart; only admission's fallback clock is controlled. */
@Tag("local-dynamodb")
class SupporterKofiProcessingReplayHttpTest {
    @Test
    fun `actual continuation crosses a filtered applied row and exact replay preserves dates and versions after restart`() {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("kofi-processing-replay"))
            val snapshot = startApplication(database.endpoint, firstAt).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    // Delivery order is deliberately B then A. R2 ordering is
                    // its existing serialized key, not provider arrival chronology.
                    for (delivery in listOf(deliveryB, deliveryA)) {
                        post(context, client, delivery)
                        assertReceipt(store, delivery, SupporterReceiptState.RECEIVED)
                        assertEquals(empty.body(), publicPage(context).body(), "Form admission must remain private before processing.")
                    }
                }

                val first = process(directory, database.endpoint)
                assertEquals(1, first.get("evaluatedCount").intValue())
                assertEquals(1, first.get("returnedCount").intValue())
                assertAppliedResult(first, deliveryA, catalogVersion = 1)
                assertFalse(first.get("endOfPass").booleanValue())
                assertTrue(first.get("continuation").isString, "A real next raw row exists; retain the actual LEK.")
                val appliedA = assertReceipt(store, deliveryA, SupporterReceiptState.APPLIED)
                assertEquals(1L, appliedA.catalogVersion)
                assertReceipt(store, deliveryB, SupporterReceiptState.RECEIVED)

                // A fresh no-cursor invocation evaluates APPLIED A but returns
                // no candidate. It must not infer end-of-pass or retry A.
                val filtered = process(directory, database.endpoint)
                assertEquals(1, filtered.get("evaluatedCount").intValue())
                assertEquals(0, filtered.get("returnedCount").intValue())
                assertEquals(0, filtered.get("results").size())
                assertFalse(filtered.get("endOfPass").booleanValue())
                val continuation = actualCursor(filtered)
                assertEquals(appliedA, assertReceipt(store, deliveryA, SupporterReceiptState.APPLIED))
                assertReceipt(store, deliveryB, SupporterReceiptState.RECEIVED)

                val second = process(directory, database.endpoint, continuation)
                assertEquals(1, second.get("evaluatedCount").intValue())
                assertEquals(1, second.get("returnedCount").intValue())
                assertAppliedResult(second, deliveryB, catalogVersion = 2)
                // A final result may itself carry a real nonnull LEK. Follow
                // actual stdout explicitly; never synthesize an end token.
                var tail = second
                val seen = mutableSetOf<String>()
                for (remainingCall in 1..2) {
                    if (tail.get("endOfPass").booleanValue()) break
                    val cursor = actualCursor(tail)
                    assertTrue(seen.add(cursor), "A finite unchanged fixture must make real cursor progress.")
                    tail = process(directory, database.endpoint, cursor)
                    assertEquals(0, tail.get("returnedCount").intValue())
                    assertEquals(0, tail.get("results").size())
                }
                assertTrue(tail.get("endOfPass").booleanValue())
                assertTrue(tail.get("continuation").isNull)
                val receipts = listOf(deliveryA, deliveryB).associate { delivery ->
                    delivery.key to assertReceipt(store, delivery, SupporterReceiptState.APPLIED)
                }
                assertEquals(1L, receipts.getValue(deliveryA.key).recognitionVersion)
                assertEquals(1L, receipts.getValue(deliveryB.key).recognitionVersion)
                assertEquals(2L, receipts.getValue(deliveryB.key).catalogVersion)
                val metadata = recoverySnapshots(database.endpoint, receipts)
                val published = publicPage(context)
                assertEquals(json.readTree(expectedItems), json.readTree(published.body()).get("items"))
                assertPrivateAbsent(published.body())
                Snapshot(receipts, metadata, published.body(), published.headers().firstValue("ETag").orElseThrow())
            }

            // No context or SDK client crosses this ordinary persisted restart.
            database.restart()
            startApplication(database.endpoint, firstAt.plusSeconds(86_400)).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                assertEquals(snapshot.publicBody, publicPage(context).body())
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    for (delivery in listOf(deliveryA, deliveryB)) {
                        assertEquals(snapshot.receipts.getValue(delivery.key), assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                        // These are the identical stored form bytes. The new
                        // admission clock cannot remap either fallback date.
                        post(context, client, delivery)
                        assertEquals(snapshot.receipts.getValue(delivery.key), assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                    }
                }
                var duplicate = process(directory, database.endpoint)
                assertEquals(1, duplicate.get("evaluatedCount").intValue())
                assertEquals(0, duplicate.get("returnedCount").intValue())
                assertEquals(0, duplicate.get("results").size())
                assertFalse(duplicate.get("endOfPass").booleanValue(), "Filtered APPLIED A is not a completed two-row pass.")
                val seen = mutableSetOf<String>()
                for (remainingCall in 1..3) {
                    if (duplicate.get("endOfPass").booleanValue()) break
                    val cursor = actualCursor(duplicate)
                    assertTrue(seen.add(cursor))
                    duplicate = process(directory, database.endpoint, cursor)
                    assertEquals(0, duplicate.get("returnedCount").intValue())
                    assertEquals(0, duplicate.get("results").size())
                }
                assertTrue(duplicate.get("endOfPass").booleanValue())
                assertTrue(duplicate.get("continuation").isNull)
                for (delivery in listOf(deliveryA, deliveryB)) {
                    assertEquals(snapshot.receipts.getValue(delivery.key), assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                }
                assertEquals(snapshot.recovery, recoverySnapshots(database.endpoint, snapshot.receipts),
                    "Replay/rescanning must retain each original APPLIED run and its one consumed attempt.")
                val unchanged = publicPage(context)
                assertEquals(snapshot.publicBody, unchanged.body())
                assertEquals(snapshot.etag, unchanged.headers().firstValue("ETag").orElseThrow())
                assertPrivateAbsent(unchanged.body())
            }
        }
    }

    private data class Delivery(val key: SupporterEventKey, val payload: String, val digest: String) {
        val form: ByteArray = ("data=" + URLEncoder.encode(payload, UTF_8)).toByteArray(UTF_8)
    }

    private data class Snapshot(
        val receipts: Map<SupporterEventKey, SupporterEventReceipt>,
        val recovery: Map<SupporterEventKey, SupporterRecoverySnapshot>,
        val publicBody: String,
        val etag: String,
    )

    private fun process(directory: Path, endpoint: URI, cursor: String? = null): JsonNode {
        val result = KofiProcessingCliTestProcess.process(directory, endpoint, namespace, cursor = cursor)
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertPrivateAbsent(result.stdout)
        assertPrivateAbsent(result.stderr)
        val body = result.body
        assertEquals("KOFI_PENDING_PROCESSED_LOCAL", body.get("outcome").stringValue())
        assertEquals("NONE_LOCAL_REHEARSAL", body.get("authorization").stringValue())
        assertTrue(body.get("synthetic").booleanValue())
        assertFalse(body.get("cloudDurabilityProven").booleanValue())
        assertFalse(body.get("paidWorkAuthorized").booleanValue())
        assertEquals("kofi", body.get("platform").stringValue())
        assertEquals(1, body.get("queryCount").intValue(), "Reported discovery counter, not physical SDK instrumentation.")
        assertTrue(body.get("evaluatedCount").intValue() in 0..1)
        assertEquals(body.get("returnedCount").intValue(), body.get("results").size())
        assertEquals(body.get("continuation").isNull, body.get("endOfPass").booleanValue())
        assertFalse(body.get("absenceProvesRollback").booleanValue())
        return body
    }

    private fun actualCursor(page: JsonNode): String {
        assertTrue(page.get("continuation").isString)
        return page.get("continuation").stringValue().also {
            assertTrue(it.isNotEmpty() && it.length <= 8192 && it.all { character -> character.code < 128 })
        }
    }

    private fun assertAppliedResult(page: JsonNode, delivery: Delivery, catalogVersion: Long) {
        val result = page.get("results").single()
        assertEquals(delivery.key.eventId, result.get("eventId").stringValue())
        assertEquals(delivery.digest, result.get("rawPayloadSha256").stringValue())
        assertTrue(result.get("originalReceiptValidated").booleanValue())
        assertEquals("APPLIED", result.get("outcome").stringValue())
        assertEquals("APPLIED", result.get("recovery").get("state").stringValue())
        assertEquals(1L, result.get("recovery").get("attemptCount").longValue())
        assertEquals(delivery.digest, result.get("receipt").get("rawPayloadSha256").stringValue())
        assertEquals("APPLIED", result.get("receipt").get("state").stringValue())
        assertEquals(1L, result.get("receipt").get("recognitionVersion").longValue())
        assertEquals(catalogVersion, result.get("receipt").get("catalogVersion").longValue())
    }

    private fun assertReceipt(store: SharedSupporterStore, delivery: Delivery, state: SupporterReceiptState): SupporterEventReceipt =
        checkNotNull(store.receipt(delivery.key)).also {
            assertEquals(delivery.key, it.key)
            assertEquals(delivery.digest, it.rawPayloadSha256)
            assertEquals(state, it.state)
            if (state == SupporterReceiptState.RECEIVED) {
                assertNull(it.recognitionVersion)
                assertNull(it.catalogVersion)
            }
        }

    private fun recoverySnapshots(endpoint: URI, receipts: Map<SupporterEventKey, SupporterEventReceipt>): Map<SupporterEventKey, SupporterRecoverySnapshot> =
        LocalSupporterDynamoClient.connect(endpoint).use { client ->
            val journal = DynamoSupporterRecoveryJournal(client, SupporterDynamoSettings(inboxTable, catalogTable, namespace))
            receipts.mapValues { (_, receipt) -> checkNotNull(journal.read(receipt)).also {
                assertEquals(SupporterRecoveryState.APPLIED, it.state)
                assertEquals(1L, it.attemptCount)
            } }
        }

    private fun post(context: ConfigurableApplicationContext, client: HttpClient, delivery: Delivery) {
        val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
            .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofByteArray(delivery.form)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8))
        assertEquals(200, response.statusCode())
        assertEquals("", response.body())
        assertPrivateAbsent(response.headers().map().values.flatten().joinToString("\n"))
    }

    private fun startApplication(endpoint: URI, instant: Instant): ConfigurableApplicationContext =
        SpringApplicationBuilder(CoreApplication::class.java)
            .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                context.addBeanFactoryPostProcessor { beanFactory ->
                    val definition = beanFactory.getBeanDefinition("kofiWebhookAdmission")
                    check(definition is AbstractBeanDefinition)
                    definition.setInstanceSupplier(Supplier {
                        KofiWebhookAdmission(beanFactory.getBean(SharedSupporterStore::class.java), token,
                            Clock.fixed(instant, ZoneOffset.UTC))
                    })
                }
            }).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=$namespace",
                "--local.supporters-kofi.enabled=true", "--local.supporters-kofi.verification-token=$token",
            )

    private fun assertPrivateAbsent(text: String) {
        for (value in listOf(token, "processing-replay-private", "processing-replay@example.invalid", "337.02", "HKD",
            "verification_token", "message_id", "\"amount\"", "\"currency\"", "\"email\"", "\"rawPayload\"", "mappingDeclaration")) {
            assertFalse(text.contains(value), "Actual public/CLI output leaked private synthetic input.")
        }
    }

    companion object {
        private const val namespace = "synthetic-kofi-processing-replay-337#supporters#v1"
        private const val token = "synthetic-only-kofi-processing-replay-337-token"
        private val firstAt = Instant.parse("2026-12-04T15:00:00.123456Z")
        private val json = JsonMapper.builder().build()
        private const val payloadA = """{"verification_token":"synthetic-only-kofi-processing-replay-337-token","type":"Donation","kofi_transaction_id":"kofi-processing-replay-a","message_id":"processing-replay-private-delivery-a","timestamp":"processing-replay-private-invalid-date","is_public":true,"from_name":"  Replay Ko-fi A  ","message":"processing-replay-private","email":"processing-replay@example.invalid","amount":"337.02","currency":"HKD","is_subscription_payment":false,"is_first_subscription_payment":false}"""
        private const val payloadB = """{"verification_token":"synthetic-only-kofi-processing-replay-337-token","type":"Donation","kofi_transaction_id":"kofi-processing-replay-b","message_id":"processing-replay-private-delivery-b","is_public":false,"from_name":"processing-replay-private-name","message":"processing-replay-private","email":"processing-replay@example.invalid","amount":"337.02","currency":"HKD","is_subscription_payment":false,"is_first_subscription_payment":false}"""
        private val deliveryA = Delivery(SupporterEventKey(SupporterPlatform.KOFI, "kofi-processing-replay-a"), payloadA, "6a1cf3407f516c8d64a6bb6f679aa6631799b1ab70b59c0e57e88d4f7d0728d8")
        private val deliveryB = Delivery(SupporterEventKey(SupporterPlatform.KOFI, "kofi-processing-replay-b"), payloadB, "fb62b47d784145420af446478a5fac98f2dffa692ffde426bf7f29ca7452e8ed")
        private const val expectedItems = """[{"platform":"kofi","id":"kofi-processing-replay-a","supportedAt":"2026-12-04T15:00:00.123Z","displayName":"Replay Ko-fi A","avatarUrl":null},{"platform":"kofi","id":"kofi-processing-replay-b","supportedAt":"2026-12-04T15:00:00.123Z","displayName":null,"avatarUrl":null}]"""
    }
}
