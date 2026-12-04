package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.json.JsonMapper

/** Real synthetic transport/receipt tracer; later R1 publication is an explicit separate effect. */
@Tag("local-dynamodb")
class SupporterKofiIngressHttpTest {
    @Test
    fun `authenticated synthetic Ko-fi form is durably received before explicit recovery publishes its public recognition`() {
        val transactionId = "synthetic-kofi-337-transaction-001"
        val key = SupporterEventKey(SupporterPlatform.KOFI, transactionId)
        // Exact decoded data UTF-8 bytes are the immutable receipt digest input.
        // Every value is synthetic, including the server-held verification token.
        val payload = """{"verification_token":"synthetic-only-kofi-337-token","message_id":"synthetic-kofi-337-message-001","timestamp":"2026-11-20T09:41:00Z","type":"Donation","is_public":true,"from_name":"  Synthetic Ko-fi Supporter  ","message":"kofi-337-private-message","amount":"337.99","currency":"HKD","email":"kofi-337-private@example.invalid","is_subscription_payment":false,"is_first_subscription_payment":false,"kofi_transaction_id":"synthetic-kofi-337-transaction-001","tier_name":null,"shop_items":null,"shipping":null}"""
        val form = "data=" + URLEncoder.encode(payload, Charsets.UTF_8)
        val expectedDigest = "9da367255fc507e1e6344fdd832d07eed86ac5cc13452064e1a5962b16f22759"
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            // The shared helper intentionally has no arbitrary property hooks.
            // Keep its actual local startup shape, adding only this draft's opt-in.
            SpringApplicationBuilder(CoreApplication::class.java).run(
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=${database.endpoint}",
                "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable",
                "--local.supporters-store.namespace=$namespace",
                "--local.supporters-kofi.enabled=true",
                "--local.supporters-kofi.verification-token=synthetic-only-kofi-337-token",
            ).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                assertNull(store.receipt(key))
                val empty = publicPage(context)
                assertEquals(0, json.readTree(empty.body()).get("items").size())

                val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(form, Charsets.UTF_8)).build()
                val acknowledged = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    client.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
                }
                assertEquals(200, acknowledged.statusCode(),
                    "The real local route must acknowledge a valid authenticated form after durable receipt.")
                for (private in listOf("synthetic-only-kofi-337-token", "kofi-337-private-message",
                    "kofi-337-private@example.invalid", "337.99")) {
                    assertFalse(acknowledged.body().contains(private), "Ingress acknowledgement leaked private input.")
                }

                val durable = store.receipt(key)
                assertNotNull(durable, "HTTP 200 must have a real shared durable receipt, not an accepted-but-lost event.")
                val received = checkNotNull(durable)
                assertEquals(key, received.key)
                assertEquals(expectedDigest, received.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, received.state)
                assertNull(received.recognitionVersion)
                assertNull(received.catalogVersion)
                val afterReceipt = publicPage(context)
                assertEquals(empty.body(), afterReceipt.body(), "Ingress receipt is not automatic publication.")
                assertEquals(empty.headers().firstValue("ETag"), afterReceipt.headers().firstValue("ETag"))

                // Existing R1 coordinator is invoked separately, with explicit
                // writer authority. An empty catalog makes expected version0
                // observable without reading or editing raw metadata items.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val recovered = SupporterRecoveryCoordinator(store,
                        DynamoSupporterRecoveryJournal(journalClient, settings),
                        Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneOffset.UTC))
                        .recover(key, expectedWriterEpoch = 1)
                    assertEquals("APPLIED", recovered.state.name)
                    assertEquals(1L, recovered.attemptCount)
                    assertEquals(key, recovered.receipt.key)
                    assertEquals(expectedDigest, recovered.receipt.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.APPLIED, recovered.receipt.state)
                    assertEquals(1L, recovered.receipt.recognitionVersion)
                    assertEquals(1L, recovered.receipt.catalogVersion)
                    assertEquals(recovered.receipt, store.receipt(key))
                }

                val published = publicPage(context)
                val body = json.readTree(published.body())
                assertEquals(setOf("schemaVersion", "revision", "items", "nextCursor"),
                    body.properties().map { it.key }.toSet())
                // Legacy Firestore document keys have a kofi: prefix, but the
                // public id field is the exact unprefixed transaction value.
                assertEquals(json.readTree("""[{"platform":"kofi","id":"synthetic-kofi-337-transaction-001","supportedAt":"2026-11-20T09:41:00Z","displayName":"Synthetic Ko-fi Supporter","avatarUrl":null}]"""),
                    body.get("items"))
                assertEquals("no-cache", published.headers().firstValue("Cache-Control").orElseThrow())
                for (private in listOf("synthetic-only-kofi-337-token", "synthetic-kofi-337-message-001",
                    "kofi-337-private-message", "kofi-337-private@example.invalid", "337.99", "HKD",
                    "verification_token", "message_id", "amount", "currency", "email", "rawPayload",
                    "mappingDeclaration", "expectedRecognitionVersion", "recognitionVersion", "catalogVersion",
                    "writerEpoch", "attemptCount", "attemptId", "runId")) {
                    assertFalse(published.body().contains(private), "Public supporter response leaked private ingress/store metadata.")
                }
            }
        }
    }

    companion object {
        private val json = JsonMapper.builder().build()
    }
}
