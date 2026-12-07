package com.floating.lyrics.core

import com.floating.lyrics.core.SupporterAfdianIngressHttpTest.ProviderFixture
import com.floating.lyrics.core.supporters.AfdianIngressTestClock
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** RECEIVED callback replay and rejection, through actual local HTTP and durable receipt/public reads. */
@Tag("local-dynamodb")
class SupporterAfdianIngressReplayHttpTest {
    @Test
    fun `authenticated exact Afdian callback replays its received receipt without provider work or clock sampling`() =
        replayJourney("afdian-received-replay", verificationToken, 200)

    @Test
    fun `wrong token cannot replay an exact received Afdian callback or trigger provider work`() {
        assertEquals(verificationToken.length, wrongVerificationToken.length, "The rejected token must retain the supported token length.")
        replayJourney("afdian-received-wrong-token", wrongVerificationToken, 401)
    }

    private fun replayJourney(evidenceDirectory: String, replayToken: String, expectedReplayStatus: Int) {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve(evidenceDirectory))
            val callbackBytes = callback.toByteArray(UTF_8)
            Files.write(evidence.resolve("callback.json"), callbackBytes, CREATE_NEW)
            ProviderFixture(Files.createDirectory(evidence.resolve("provider"))).use { provider ->
                val clock = AfdianIngressTestClock(Instant.parse("2026-06-18T00:00:00Z"))
                val context = SpringApplicationBuilder(CoreApplication::class.java)
                    .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { application ->
                        application.beanFactory.registerSingleton("afdianReplayClock", clock)
                    }).run(
                        "--server.port=0", "--server.address=127.0.0.1",
                        "--spring.profiles.active=local-supporter-store",
                        "--local.supporters-store.endpoint=${database.endpoint}",
                        "--local.supporters-store.inbox-table=$inboxTable",
                        "--local.supporters-store.catalog-table=$catalogTable",
                        "--local.supporters-store.namespace=$namespace",
                        "--local.supporters-kofi.enabled=false",
                        "--local.supporters-afdian.enabled=true",
                        "--local.supporters-afdian.verification-token=$verificationToken",
                        "--local.supporters-afdian.creator-user-id=synthetic-creator-338",
                        "--local.supporters-afdian.api-token=synthetic-only-api-338",
                        "--local.supporters-afdian.provider-endpoint=${provider.endpoint}",
                    )
                try {
                    assertEquals(clock, context.getBean(Clock::class.java))
                    val store = context.getBean(SharedSupporterStore::class.java)
                    store.initializeSynthetic(writerEpoch = 1) // Existing head prerequisite only; no event/projection seed.
                    assertNull(store.receipt(key))
                    val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                    val base = URI("http://127.0.0.1:$port")
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(noProxy).build().use { client ->
                            val empty = get(client, base, evidence, "before-ingress")
                            assertEquals(200, empty.statusCode())
                            assertEquals(0, json.readTree(empty.body()).get("items").size())
                            val emptyEtag = empty.headers().firstValue("ETag").orElseThrow()
                            val request = HttpRequest.newBuilder(base.resolve("/internal/local/supporters/afdian?token=$verificationToken"))
                                .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
                                .POST(HttpRequest.BodyPublishers.ofByteArray(callbackBytes)).build()
                            val first = exchange(client, request, evidence, "first-ingress")
                            val firstProviderRequests = provider.snapshot("after-first-ingress")
                            writeJson(evidence.resolve("clock-after-first-ingress.json"), clock.observation())
                            assertEquals(200, first.statusCode())
                            assertEquals(0, first.body().size)
                            provider.assertHealthy()
                            assertEquals(3, firstProviderRequests.size)
                            val received = checkNotNull(store.receipt(key))
                            retainReceipt(evidence.resolve("receipt-before-replay.json"), received)
                            assertEquals(key, received.key)
                            assertEquals(callbackSha256, received.rawPayloadSha256)
                            assertEquals(SupporterReceiptState.RECEIVED, received.state)
                            assertNull(received.recognitionVersion)
                            assertNull(received.catalogVersion)
                            assertNoRecoveryJournal(evidence.resolve("recovery-before-replay.json"), database.endpoint, received)
                            val pending = get(client, base, evidence, "before-replay")
                            assertEquals(200, pending.statusCode())
                            assertArrayEquals(empty.body(), pending.body())
                            assertEquals(emptyEtag, pending.headers().firstValue("ETag").orElseThrow())

                            // After an actual durable RECEIVED/readback, every further clock sample throws.
                            clock.forbidSamples()
                            provider.forbidFurtherRequests()
                            writeJson(evidence.resolve("clock-replay-guard-armed.json"), clock.observation())
                            // Only the second request may use the case's wrong token; callback bytes remain identical.
                            val replayRequest = if (replayToken == verificationToken) request else
                                HttpRequest.newBuilder(base.resolve("/internal/local/supporters/afdian?token=$replayToken"))
                                    .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
                                    .POST(HttpRequest.BodyPublishers.ofByteArray(callbackBytes)).build()
                            val replay = exchange(client, replayRequest, evidence, "duplicate-ingress")
                            val replayProviderRequests = provider.snapshot("after-duplicate-ingress")
                            writeJson(evidence.resolve("clock-after-duplicate-ingress.json"), clock.observation())
                            val after = checkNotNull(store.receipt(key))
                            retainReceipt(evidence.resolve("receipt-after-replay.json"), after)
                            assertNoRecoveryJournal(evidence.resolve("recovery-after-replay.json"), database.endpoint, after)
                            val publicAfter = get(client, base, evidence, "after-replay")
                            assertEquals(expectedReplayStatus, replay.statusCode(), "Exact RECEIVED replay must enforce authentication before its receipt fast path.")
                            assertEquals(0, replay.body().size)
                            provider.assertHealthy()
                            assertEquals(3, replayProviderRequests.size, "Replay must not require another provider response.")
                            provider.assertNoFurtherRequests()
                            clock.assertNoResample()
                            assertEquals(received, after, "Replay must retain the exact durable receipt/digest and null publication versions.")
                            assertEquals(SupporterReceiptState.RECEIVED, after.state)
                            assertNull(after.recognitionVersion)
                            assertNull(after.catalogVersion)
                            assertEquals(200, publicAfter.statusCode())
                            assertArrayEquals(pending.body(), publicAfter.body(), "Replay must not implicitly reconcile or publish.")
                            assertEquals(emptyEtag, publicAfter.headers().firstValue("ETag").orElseThrow())
                            assertEquals(0, json.readTree(publicAfter.body()).get("items").size())

                            // Join the actual fixture handle before the final contact assertion, sealing its observations.
                            provider.close()
                            provider.snapshot("after-provider-close")
                            provider.assertNoFurtherRequests()
                            clock.assertNoResample()
                        }
                } finally {
                    try { context.close() } finally {
                        writeJson(evidence.resolve("application-stop.json"), mapOf("contextActive" to context.isActive))
                        writeJson(evidence.resolve("clock-final.json"), clock.observation())
                        check(!context.isActive) { "Owned replay Spring context did not close." }
                    }
                }
                clock.assertNoResample()
            }
        }
    }

    private fun get(client: HttpClient, base: URI, evidence: Path, label: String): HttpResponse<ByteArray> =
        exchange(client, HttpRequest.newBuilder(base.resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache").GET().build(), evidence, label)

    private fun exchange(client: HttpClient, request: HttpRequest, evidence: Path, label: String): HttpResponse<ByteArray> {
        val started = System.nanoTime()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(evidence.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        writeJson(evidence.resolve("$label-http.json"), mapOf("method" to request.method(), "uri" to request.uri().toString(),
            "status" to response.statusCode(), "headers" to response.headers().map(), "bodyBytes" to response.body().size,
            "bodySha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(response.body())),
            "elapsedNanos" to System.nanoTime() - started, "observedUtc" to Instant.now().toString()))
        return response
    }

    private fun retainReceipt(path: Path, receipt: SupporterEventReceipt) = writeJson(path, mapOf(
        "platform" to receipt.key.platform.wireName, "eventId" to receipt.key.eventId,
        "rawPayloadSha256" to receipt.rawPayloadSha256, "state" to receipt.state.name,
        "recognitionVersion" to receipt.recognitionVersion, "catalogVersion" to receipt.catalogVersion))

    private fun assertNoRecoveryJournal(path: Path, endpoint: URI, receipt: SupporterEventReceipt) {
        LocalSupporterDynamoClient.connect(endpoint).use { client ->
            val snapshot = DynamoSupporterRecoveryJournal(client,
                SupporterDynamoSettings(inboxTable, catalogTable, namespace)).read(receipt)
            writeJson(path, mapOf("platform" to receipt.key.platform.wireName, "eventId" to receipt.key.eventId,
                "rawPayloadSha256" to receipt.rawPayloadSha256, "recoveryPresent" to (snapshot != null),
                "recoveryState" to snapshot?.state?.name, "recoveryRevision" to snapshot?.revision))
            assertNull(snapshot, "Ingress must not admit or schedule exact-key recovery before or during receipt replay.")
        }
    }

    companion object {
        private const val namespace = "synthetic-afdian-338-tracer#supporters#v1"
        private const val eventId = "synthetic-order-338-01"
        private const val verificationToken = "synthetic-only-hook-338"
        private const val wrongVerificationToken = "synthetic-only-hook-339"
        // Independent literal from preparation-01/fixtures-01.json; never reconstruct an expected digest with product code.
        private const val callback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-01","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
        private const val callbackSha256 = "74b64f9cf2b47729e69c746c8bb3dcdce0b40a159725414bc4d5e8440881f96d"
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
        private fun writeJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
    }
}
