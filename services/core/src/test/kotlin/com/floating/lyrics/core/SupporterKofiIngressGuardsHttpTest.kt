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
import java.io.ByteArrayInputStream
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Real HTTP admission guards and explicit R1 effects; no mocked transport or store. */
@Tag("local-dynamodb")
class SupporterKofiIngressGuardsHttpTest {
    @Test
    fun rejectsMalformedOrUnauthenticatedAndIgnoresAuthenticatedUnsupportedDeliveriesWithoutWrites() {
        val attempts = listOf(
            declaration("missing-token", 401) { it.remove("verification_token") },
            declaration("empty-token", 401) { it.put("verification_token", "") },
            declaration("wrong-token", 401) { it.put("verification_token", "synthetic-only-wrong-kofi-337-token") },
            declaration("unsupported-wrong-token", 401) {
                it.put("type", "Shop Order")
                it.put("verification_token", "synthetic-only-wrong-kofi-337-token")
            },
            declaration("missing-transaction", 400) { it.remove("kofi_transaction_id") },
            declaration("blank-transaction", 400) { it.put("kofi_transaction_id", "   ") },
            declaration("numeric-transaction", 400) { it.put("kofi_transaction_id", 337) },
            declaration("missing-subscription", 400) { it.remove("is_subscription_payment") },
            declaration("missing-first-subscription", 400) { it.remove("is_first_subscription_payment") },
            declaration("contradictory-subscription", 400) { it.put("is_first_subscription_payment", true) },
            declaration("first-without-parent", 400) {
                it.remove("is_subscription_payment")
                it.put("is_first_subscription_payment", true)
            },
            declaration("string-subscription", 400) { it.put("is_subscription_payment", "false") },
            declaration("string-privacy", 400) { it.put("is_public", "true") },
            declaration("numeric-timestamp", 400) { it.put("timestamp", 337) },
            declaration("numeric-type", 400) { it.put("type", 337) },
            wire("duplicate-form", 400) { payload -> (form(payload) + "&" + form(payload)).toByteArray(Charsets.UTF_8) },
            wire("extra-form", 400) { payload -> (form(payload) + "&extra=" + privateCanary).toByteArray(Charsets.UTF_8) },
            wire("duplicate-json", 400) { payload ->
                form(payload.dropLast(1) + ""","type":"Donation"}""").toByteArray(Charsets.UTF_8)
            },
            wire("trailing-json", 400) { payload -> form(payload + "{}").toByteArray(Charsets.UTF_8) },
            wire("invalid-percent", 400) { _ -> "data=%GG".toByteArray(Charsets.UTF_8) },
            wire("invalid-utf8", 400) { _ -> "data=%C3%28".toByteArray(Charsets.UTF_8) },
            wire("raw-json-media", 415, contentType = "application/json") { it.toByteArray(Charsets.UTF_8) },
            wire("wrong-charset", 415, contentType = "application/x-www-form-urlencoded; charset=ISO-8859-1") {
                form(it).toByteArray(Charsets.UTF_8)
            },
            wire("missing-media", 415, contentType = null) { form(it).toByteArray(Charsets.UTF_8) },
            declaration("oversized-known-length", 413) { it.put("message", privateCanary + "x".repeat(65_536)) },
            declaration("oversized-chunked", 413, chunked = true) { it.put("message", privateCanary + "x".repeat(65_536)) },
            declaration("ignored-unsupported", 200) {
                it.put("type", "Shop Order")
                it.remove("kofi_transaction_id")
            },
            declaration("ignored-first-subscription", 200) {
                it.put("is_subscription_payment", true)
                it.put("is_first_subscription_payment", true)
            },
            declaration("ignored-recurring-subscription", 200) { it.put("is_subscription_payment", true) },
        )
        assertEquals(29, attempts.size, "Keep this real HTTP guard matrix deliberately bounded.")

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val before = publicPage(context)
                assertEquals(0, json.readTree(before.body()).get("items").size())
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    for (attempt in attempts) {
                        val publisher = if (attempt.chunked) {
                            HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(attempt.body) }
                        } else HttpRequest.BodyPublishers.ofByteArray(attempt.body)
                        if (attempt.status == 413) {
                            assertTrue(attempt.body.size > 65_536)
                            assertEquals(if (attempt.chunked) -1L else attempt.body.size.toLong(), publisher.contentLength(),
                                "Exercise both known Content-Length and unknown-length HTTP/1.1 streaming bodies.")
                        }
                        val response = post(context, client, publisher, attempt.contentType)
                        assertEquals(attempt.status, response.statusCode(), "Unexpected status for ${attempt.label}.")
                        assertSafeIngressResponse(response)
                        assertNull(store.receipt(key(attempt.transactionId)),
                            "Rejected/ignored delivery must not admit its transaction: ${attempt.label}.")
                        assertNull(store.receipt(key(messageId(attempt.transactionId))),
                            "A delivery ID must not become fallback receipt identity: ${attempt.label}.")
                        val after = publicPage(context)
                        assertEquals(before.body(), after.body(), "Guard/ignore cannot change public recognition: ${attempt.label}.")
                        assertEquals(before.headers().firstValue("ETag"), after.headers().firstValue("ETag"),
                            "Guard/ignore cannot advance the public representation: ${attempt.label}.")
                        assertPrivateAbsent(after.body())
                    }
                }
            }
        }
    }

    @Test
    fun privateNamesStayAnonymousAndDifferentTransactionsPublishBySupportedDateNotArrivalOrder() {
        val newestId = "synthetic-kofi-337-order-newest"
        val oldestId = "synthetic-kofi-337-order-oldest"
        val middleId = "synthetic-kofi-337-order-middle"
        val deliveries = linkedMapOf(
            newestId to donation(newestId).put("timestamp", "2026-12-03T12:34:56.123456+08:00")
                .put("from_name", "  Synthetic visible supporter  "),
            oldestId to donation(oldestId).put("timestamp", "2026-11-01T00:00:00Z")
                .put("is_public", false).put("from_name", privateCanary + "-anonymous-name"),
            middleId to donation(middleId).put("timestamp", "2026-12-01T01:02:03Z")
                .put("from_name", "   "),
        )
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val store = context.getBean(SharedSupporterStore::class.java)
                store.initializeSynthetic(writerEpoch = 1)
                val before = publicPage(context)
                val received = linkedMapOf<SupporterEventKey, String>()
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    // Newest first is intentional; publication below uses a third order.
                    for ((id, declaration) in deliveries) {
                        val payload = json.writeValueAsString(declaration)
                        val response = post(context, client,
                            HttpRequest.BodyPublishers.ofString(form(payload), Charsets.UTF_8), formContentType)
                        assertEquals(200, response.statusCode())
                        assertSafeIngressResponse(response)
                        val receipt = checkNotNull(store.receipt(key(id)))
                        assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                        assertEquals(sha(payload), receipt.rawPayloadSha256)
                        received[receipt.key] = receipt.rawPayloadSha256
                        val stillPrivate = publicPage(context)
                        assertEquals(before.body(), stillPrivate.body(), "Receipt admission must not publish.")
                        assertEquals(before.headers().firstValue("ETag"), stillPrivate.headers().firstValue("ETag"))
                    }
                }
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val recovery = SupporterRecoveryCoordinator(store,
                        DynamoSupporterRecoveryJournal(journalClient, settings),
                        Clock.fixed(Instant.parse("2026-12-04T14:00:00Z"), ZoneOffset.UTC))
                    for ((index, id) in listOf(oldestId, newestId, middleId).withIndex()) {
                        val applied = recovery.recover(key(id), expectedWriterEpoch = 1)
                        assertEquals("APPLIED", applied.state.name)
                        assertEquals(SupporterReceiptState.APPLIED, applied.receipt.state)
                        assertEquals(received.getValue(key(id)), applied.receipt.rawPayloadSha256)
                        assertEquals(1L, applied.receipt.recognitionVersion)
                        assertEquals((index + 1).toLong(), applied.receipt.catalogVersion)
                        assertEquals(applied.receipt, store.receipt(key(id)))
                    }
                }
                val published = publicPage(context)
                assertEquals(json.readTree("""[{"platform":"kofi","id":"synthetic-kofi-337-order-newest","supportedAt":"2026-12-03T04:34:56.123456Z","displayName":"Synthetic visible supporter","avatarUrl":null},{"platform":"kofi","id":"synthetic-kofi-337-order-middle","supportedAt":"2026-12-01T01:02:03Z","displayName":null,"avatarUrl":null},{"platform":"kofi","id":"synthetic-kofi-337-order-oldest","supportedAt":"2026-11-01T00:00:00Z","displayName":null,"avatarUrl":null}]"""),
                    json.readTree(published.body()).get("items"))
                assertPrivateAbsent(published.body())
                for (digest in received.values) assertFalse(published.body().contains(digest))
            }
        }
    }

    private data class Attempt(
        val label: String,
        val status: Int,
        val transactionId: String,
        val body: ByteArray,
        val contentType: String? = formContentType,
        val chunked: Boolean = false,
    )

    private fun declaration(label: String, status: Int, chunked: Boolean = false, edit: (ObjectNode) -> Unit): Attempt {
        val id = "synthetic-kofi-337-guard-$label"
        val declaration = donation(id)
        edit(declaration)
        return Attempt(label, status, id, form(json.writeValueAsString(declaration)).toByteArray(Charsets.UTF_8),
            chunked = chunked)
    }

    private fun wire(
        label: String,
        status: Int,
        contentType: String? = formContentType,
        transform: (String) -> ByteArray,
    ): Attempt {
        val id = "synthetic-kofi-337-guard-$label"
        return Attempt(label, status, id, transform(json.writeValueAsString(donation(id))), contentType)
    }

    private fun donation(id: String): ObjectNode = json.createObjectNode()
        .put("verification_token", token).put("type", "Donation").put("kofi_transaction_id", id)
        .put("message_id", messageId(id)).put("timestamp", "2026-12-02T04:00:00Z")
        .put("is_public", true).put("from_name", privateCanary + "-submitted-name")
        .put("message", privateCanary).put("email", "guards-private@example.invalid")
        .put("amount", "337.99").put("currency", "HKD")
        .put("is_subscription_payment", false).put("is_first_subscription_payment", false)

    private fun startApplication(endpoint: URI): ConfigurableApplicationContext =
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1",
            "--spring.profiles.active=local-supporter-store",
            "--local.supporters-store.endpoint=$endpoint",
            "--local.supporters-store.inbox-table=$inboxTable",
            "--local.supporters-store.catalog-table=$catalogTable",
            "--local.supporters-store.namespace=$namespace",
            "--local.supporters-kofi.enabled=true",
            "--local.supporters-kofi.verification-token=$token",
        )

    private fun post(
        context: ConfigurableApplicationContext,
        client: HttpClient,
        publisher: HttpRequest.BodyPublisher,
        contentType: String?,
    ): HttpResponse<String> {
        val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
            .timeout(Duration.ofSeconds(12))
        contentType?.let { request.header("Content-Type", it) }
        return client.send(request.POST(publisher).build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    }

    private fun assertSafeIngressResponse(response: HttpResponse<String>) {
        assertTrue(response.body().isEmpty(), "Private ingress returns no payload or exception body.")
        assertPrivateAbsent((listOf(response.body()) + response.headers().map().values.flatten()).joinToString("\n"))
    }

    private fun assertPrivateAbsent(text: String) {
        for (marker in listOf(token, privateCanary, "guards-private@example.invalid", "337.99", "HKD",
            "SYNTHETIC-KOFI-GUARDS-DELIVERY-", "verification_token", "message_id", "rawPayload",
            "mappingDeclaration", "recognitionVersion", "catalogVersion", "writerEpoch", "attemptCount")) {
            assertFalse(text.contains(marker), "Private synthetic input/store metadata escaped.")
        }
    }

    private fun key(id: String): SupporterEventKey = SupporterEventKey(SupporterPlatform.KOFI, id)
    private fun messageId(id: String): String = "SYNTHETIC-KOFI-GUARDS-DELIVERY-$id"
    private fun form(payload: String): String = "data=" + URLEncoder.encode(payload, Charsets.UTF_8)
    private fun sha(payload: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8)))

    companion object {
        private const val token = "synthetic-only-kofi-337-token"
        private const val privateCanary = "SYNTHETIC-KOFI-GUARDS-PRIVATE"
        private const val formContentType = "application/x-www-form-urlencoded; charset=UTF-8"
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val json = JsonMapper.builder().build()
    }
}