package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.KofiWebhookAdmission
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryCoordinator
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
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
import tools.jackson.databind.json.JsonMapper

/** Real HTTP replay/restart/outage state; controlled admission clock only, never fake store/SDK responses. */
@Tag("local-dynamodb")
class SupporterKofiIngressReplayHttpTest {
    @Test
    fun invalidAndMissingTimestampBytesRetainReceiptsAndPublishedDatesAcrossAnOrdinaryOwnedRestart() {
        val deliveries = listOf(
            delivery("synthetic-kofi-337-replay-invalid", privateCanary + "-invalid-timestamp"),
            delivery("synthetic-kofi-337-replay-missing", null),
        )
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val snapshot = startApplication(database.endpoint, firstAt).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    for (delivery in deliveries) {
                        val response = post(context, client, delivery.payload)
                        assertEquals(200, response.statusCode())
                        assertSafe(response)
                        assertReceipt(store, delivery, SupporterReceiptState.RECEIVED)
                        val stillPrivate = publicPage(context)
                        assertEquals(empty.body(), stillPrivate.body())
                        assertEquals(empty.headers().firstValue("ETag"), stillPrivate.headers().firstValue("ETag"))
                    }
                }
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                    for (delivery in deliveries) {
                        assertNull(journal.read(assertReceipt(store, delivery, SupporterReceiptState.RECEIVED)),
                            "HTTP admission must not start recovery.")
                    }
                    val recovery = SupporterRecoveryCoordinator(store, journal,
                        Clock.fixed(firstAt.plusSeconds(60), ZoneOffset.UTC))
                    for ((index, delivery) in deliveries.withIndex()) {
                        val applied = recovery.recover(delivery.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", applied.state.name)
                        assertEquals(1L, applied.receipt.recognitionVersion)
                        assertEquals((index + 1).toLong(), applied.receipt.catalogVersion)
                        assertEquals(assertReceipt(store, delivery, SupporterReceiptState.APPLIED), applied.receipt)
                    }
                }
                val published = publicPage(context)
                assertEquals(json.readTree("""[{"platform":"kofi","id":"synthetic-kofi-337-replay-invalid","supportedAt":"2026-12-04T13:00:00.123Z","displayName":null,"avatarUrl":null},{"platform":"kofi","id":"synthetic-kofi-337-replay-missing","supportedAt":"2026-12-04T13:00:00.123Z","displayName":null,"avatarUrl":null}]"""),
                    json.readTree(published.body()).get("items"))
                assertPrivateAbsent(published.body())
                Snapshot(deliveries.associate { it.key to assertReceipt(store, it, SupporterReceiptState.APPLIED) },
                    published.body(), published.headers().firstValue("ETag").orElseThrow())
            }

            // All original contexts/clients closed. Reopen only this fixture's
            // ordinarily stopped persisted dataset; never recreate or initialize.
            database.stop()
            database.restart()
            startApplication(database.endpoint, firstAt.plusSeconds(86_400)).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                val reopened = publicPage(context)
                assertEquals(snapshot.publicBody, reopened.body())
                assertEquals(snapshot.etag, reopened.headers().firstValue("ETag").orElseThrow())
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    for (delivery in deliveries) {
                        assertEquals(snapshot.receipts.getValue(delivery.key),
                            assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                        val replayed = post(context, client, delivery.payload)
                        assertEquals(200, replayed.statusCode())
                        assertSafe(replayed)
                        assertEquals(snapshot.receipts.getValue(delivery.key),
                            assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                        val unchanged = publicPage(context)
                        assertEquals(snapshot.publicBody, unchanged.body())
                        assertEquals(snapshot.etag, unchanged.headers().firstValue("ETag").orElseThrow())
                        assertPrivateAbsent(unchanged.body())
                    }
                    // JSON whitespace remains part of the immutable raw digest.
                    // Same identity/meaning with different decoded bytes conflicts.
                    val conflict = post(context, client, deliveries.first().payload + " ")
                    assertEquals(409, conflict.statusCode())
                    assertSafe(conflict)
                    for (delivery in deliveries) {
                        assertEquals(snapshot.receipts.getValue(delivery.key),
                            assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                    }
                    val unchanged = publicPage(context)
                    assertEquals(snapshot.publicBody, unchanged.body())
                    assertEquals(snapshot.etag, unchanged.headers().firstValue("ETag").orElseThrow())
                }
                // Public/date stability proves state preservation, not absence
                // of clock/receive invocations; recording coverage owns that.
            }
        }
    }

    @Test
    fun ordinaryDatabaseOutageReturnsUnavailableThenExactRetryAdmitsOneKeyBeforeExplicitRecovery() {
        val delivery = delivery("synthetic-kofi-337-outage-retry", "2026-11-20T09:41:00Z")
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint, firstAt).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                assertNull(store.receipt(delivery.key))
                val before = publicPage(context)
                assertEquals(0, json.readTree(before.body()).get("items").size())
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    // Keep the actual Spring app and store client alive while
                    // ordinarily stopping its real owned database.
                    database.stop()
                    val unavailable = post(context, client, delivery.payload)
                    assertEquals(503, unavailable.statusCode())
                    assertSafe(unavailable)
                    // No read during outage or absence claim is used to infer
                    // rollback. This is availability, not a controlled lost ACK.
                    database.restart()
                    val admitted = post(context, client, delivery.payload)
                    assertEquals(200, admitted.statusCode())
                    assertSafe(admitted)
                    val received = assertReceipt(store, delivery, SupporterReceiptState.RECEIVED)
                    assertNull(received.recognitionVersion)
                    assertNull(received.catalogVersion)
                    val repeated = post(context, client, delivery.payload)
                    assertEquals(200, repeated.statusCode())
                    assertSafe(repeated)
                    assertEquals(received, assertReceipt(store, delivery, SupporterReceiptState.RECEIVED))
                    val receiptOnly = publicPage(context)
                    assertEquals(before.body(), receiptOnly.body())
                    assertEquals(before.headers().firstValue("ETag"), receiptOnly.headers().firstValue("ETag"))

                    LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        assertNull(journal.read(received))
                        val applied = SupporterRecoveryCoordinator(store, journal,
                            Clock.fixed(firstAt.plusSeconds(60), ZoneOffset.UTC))
                            .recover(delivery.key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", applied.state.name)
                        assertEquals(1L, applied.receipt.recognitionVersion)
                        assertEquals(1L, applied.receipt.catalogVersion)
                        assertEquals(assertReceipt(store, delivery, SupporterReceiptState.APPLIED), applied.receipt)
                    }
                    val published = publicPage(context)
                    assertEquals(json.readTree("""[{"platform":"kofi","id":"synthetic-kofi-337-outage-retry","supportedAt":"2026-11-20T09:41:00Z","displayName":null,"avatarUrl":null}]"""),
                        json.readTree(published.body()).get("items"))
                    assertPrivateAbsent(published.body())
                    val applied = assertReceipt(store, delivery, SupporterReceiptState.APPLIED)
                    val afterPublicationReplay = post(context, client, delivery.payload)
                    assertEquals(200, afterPublicationReplay.statusCode())
                    assertSafe(afterPublicationReplay)
                    assertEquals(applied, assertReceipt(store, delivery, SupporterReceiptState.APPLIED))
                    val finalPage = publicPage(context)
                    assertEquals(published.body(), finalPage.body())
                    assertEquals(published.headers().firstValue("ETag"), finalPage.headers().firstValue("ETag"))
                }
            }
        }
    }

    private data class Delivery(val key: SupporterEventKey, val payload: String)
    private data class Snapshot(
        val receipts: Map<SupporterEventKey, SupporterEventReceipt>,
        val publicBody: String,
        val etag: String,
    )

    private fun delivery(id: String, timestamp: String?): Delivery {
        val declaration = json.createObjectNode().put("verification_token", token).put("type", "Donation")
            .put("kofi_transaction_id", id).put("message_id", privateCanary + "-delivery-" + id)
            .put("is_public", false).put("from_name", privateCanary + "-submitted-name")
            .put("message", privateCanary).put("email", "replay-private@example.invalid")
            .put("amount", "337.99").put("currency", "HKD")
            .put("is_subscription_payment", false).put("is_first_subscription_payment", false)
        if (timestamp != null) declaration.put("timestamp", timestamp)
        return Delivery(SupporterEventKey(SupporterPlatform.KOFI, id), json.writeValueAsString(declaration))
    }

    private fun startApplication(endpoint: URI, instant: Instant): ConfigurableApplicationContext {
        val fixed = Clock.fixed(instant, ZoneOffset.UTC)
        return SpringApplicationBuilder(CoreApplication::class.java)
            .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                context.addBeanFactoryPostProcessor { beanFactory ->
                    // Exact @Bean method name from LocalKofiIngressConfiguration.
                    // Replace only its supplier with the same real store/token
                    // and existing Clock seam; no scanned test configuration.
                    val definition = beanFactory.getBeanDefinition("kofiWebhookAdmission")
                    check(definition is AbstractBeanDefinition)
                    definition.setInstanceSupplier(Supplier {
                        KofiWebhookAdmission(beanFactory.getBean(SharedSupporterStore::class.java), token, fixed)
                    })
                }
            }).run(
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=$endpoint",
                "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable",
                "--local.supporters-store.namespace=$namespace",
                "--local.supporters-kofi.enabled=true",
                "--local.supporters-kofi.verification-token=$token",
            )
    }

    private fun assertReceipt(
        store: SharedSupporterStore,
        delivery: Delivery,
        state: SupporterReceiptState,
    ): SupporterEventReceipt {
        val receipt = checkNotNull(store.receipt(delivery.key)) { "Expected an actual persisted exact-key receipt." }
        assertEquals(delivery.key, receipt.key)
        assertEquals(state, receipt.state)
        assertEquals(sha(delivery.payload), receipt.rawPayloadSha256)
        return receipt
    }

    private fun post(
        context: ConfigurableApplicationContext,
        client: HttpClient,
        payload: String,
    ): HttpResponse<String> {
        val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val form = "data=" + URLEncoder.encode(payload, Charsets.UTF_8)
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
            .timeout(Duration.ofSeconds(12)).header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(form, Charsets.UTF_8)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    }

    private fun assertSafe(response: HttpResponse<String>) {
        assertTrue(response.body().isEmpty(), "Private ingress returns no payload or exception body.")
        assertPrivateAbsent((listOf(response.body()) + response.headers().map().values.flatten()).joinToString("\n"))
    }

    private fun assertPrivateAbsent(text: String) {
        for (marker in listOf(token, privateCanary, "replay-private@example.invalid", "337.99", "HKD",
            "verification_token", "message_id", "rawPayload", "mappingDeclaration",
            "recognitionVersion", "catalogVersion", "writerEpoch", "attemptCount", "attemptId", "runId")) {
            assertFalse(text.contains(marker), "Private synthetic input/store metadata escaped.")
        }
    }

    private fun sha(payload: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8)))

    companion object {
        private const val token = "synthetic-only-kofi-337-token"
        private const val privateCanary = "SYNTHETIC-KOFI-REPLAY-PRIVATE"
        private val firstAt = Instant.parse("2026-12-04T13:00:00.123Z")
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val json = JsonMapper.builder().build()
    }
}