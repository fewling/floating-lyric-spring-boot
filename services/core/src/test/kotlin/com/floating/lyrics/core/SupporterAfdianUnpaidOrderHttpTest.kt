package com.floating.lyrics.core

import com.floating.lyrics.core.SupporterAfdianIngressHttpTest.ProviderFixture
import com.floating.lyrics.core.SupporterAfdianIngressHttpTest.ProviderScenario
import com.floating.lyrics.core.supporters.AfdianIngressTestClock
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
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

/** One unpaid provider-order rejection; no actual Afdian/cloud or durable-unverified recovery claim. */
@Tag("local-dynamodb")
class SupporterAfdianUnpaidOrderHttpTest {
    @Test
    fun `authenticated paid callback claim cannot admit a trusted unpaid Afdian order`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-unpaid-order"))
            val callbackBytes = callback.toByteArray(UTF_8)
            Files.write(evidence.resolve("callback.json"), callbackBytes, CREATE_NEW)
            assertEquals(callbackSha256, sha256(callbackBytes))
            assertEquals(2, json.readTree(callbackBytes).get("data").get("order").get("status").intValue())
            ProviderFixture(Files.createDirectory(evidence.resolve("provider")), ProviderScenario.UNPAID_ORDER).use { provider ->
                val clock = AfdianIngressTestClock(Instant.parse("2026-06-18T00:00:00Z"))
                val context = SpringApplicationBuilder(CoreApplication::class.java)
                    .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { application ->
                        application.beanFactory.registerSingleton("afdianUnpaidClock", clock)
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
                        "--local.supporters-afdian.api-token=$apiToken",
                        "--local.supporters-afdian.provider-endpoint=${provider.endpoint}",
                    )
                try {
                    assertEquals(clock, context.getBean(Clock::class.java))
                    val store = context.getBean(SharedSupporterStore::class.java)
                    store.initializeSynthetic(writerEpoch = 1) // Head only; no receipt/projection seed.
                    val before = store.receipt(key)
                    retainReceipt(evidence.resolve("receipt-before-ingress.json"), key, before)
                    assertNull(before)
                    val base = URI("http://127.0.0.1:${checkNotNull((context as ServletWebServerApplicationContext).webServer).port}")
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
                            writeJson(evidence.resolve("clock-before-ingress.json"), clock.observation())
                            val rejected = exchange(client, request, evidence, "unpaid-ingress")
                            val observed = provider.snapshot("after-ingress")
                            writeJson(evidence.resolve("clock-after-ingress.json"), clock.observation())
                            val after = store.receipt(key)
                            retainReceipt(evidence.resolve("receipt-after-ingress.json"), key, after)
                            val publicAfter = get(client, base, evidence, "after-ingress")

                            assertEquals(503, rejected.statusCode(), "An untrusted paid claim cannot override the trusted unpaid order.")
                            assertEquals(0, rejected.body().size)
                            provider.assertHealthy()
                            assertEquals(1, observed.size, "Unpaid verification must stop after the single signed order lookup, before latest-order-prefix or sponsor work.")
                            val order = observed.single()
                            assertEquals("POST", order.method)
                            assertEquals("/api/open/query-order", order.target)
                            assertArrayEquals(orderRequest.toByteArray(UTF_8), order.body,
                                "Independent literal fixes creator, order hint, timestamp and signature without the product signer.")
                            assertEquals(listOf("application/json"), order.headers["content-type"])
                            assertEquals(listOf(userAgent), order.headers["user-agent"])
                            assertEquals(listOf(provider.endpoint.rawAuthority), order.headers["host"])
                            assertNull(order.headers["authorization"])
                            assertNull(order.headers["proxy-authorization"])
                            assertNull(after, "An authenticated but unpaid hint must not acquire a fabricated recognition receipt.")
                            assertEquals(200, publicAfter.statusCode())
                            assertArrayEquals(empty.body(), publicAfter.body(), "Unpaid ingress cannot change the empty public catalog.")
                            assertEquals(emptyEtag, publicAfter.headers().firstValue("ETag").orElseThrow())
                            assertEquals(0, json.readTree(publicAfter.body()).get("items").size())

                            clock.forbidSamples()
                            provider.forbidFurtherRequests()
                            writeJson(evidence.resolve("clock-guard-armed.json"), clock.observation())
                            provider.close()
                            provider.snapshot("after-unpaid-order-close")
                            provider.assertHealthy()
                            provider.assertNoFurtherRequests()
                            clock.assertNoResample()
                        }
                } finally {
                    try { context.close() } finally {
                        writeJson(evidence.resolve("application-stop.json"), mapOf("contextActive" to context.isActive))
                        writeJson(evidence.resolve("clock-final.json"), clock.observation())
                        check(!context.isActive) { "Owned unpaid-order Spring context did not close." }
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
            "bodySha256" to sha256(response.body()), "elapsedNanos" to System.nanoTime() - started,
            "observedUtc" to Instant.now().toString()))
        return response
    }

    private fun retainReceipt(path: Path, key: SupporterEventKey, receipt: SupporterEventReceipt?) =
        writeJson(path, mapOf("platform" to key.platform.wireName, "eventId" to key.eventId,
            "receiptPresent" to (receipt != null), "receipt" to receipt?.let {
                mapOf("platform" to it.key.platform.wireName, "eventId" to it.key.eventId,
                    "rawPayloadSha256" to it.rawPayloadSha256, "state" to it.state.name,
                    "recognitionVersion" to it.recognitionVersion, "catalogVersion" to it.catalogVersion)
            }))

    companion object {
        private const val namespace = "synthetic-afdian-338-unpaid#supporters#v1"
        private const val eventId = "synthetic-order-338-01"
        private const val verificationToken = "synthetic-only-hook-338"
        private const val apiToken = "synthetic-only-api-338"
        private const val userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        // Independent callback claim and request oracle, not generated by the product mapper/signer.
        private const val callback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-01","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":2,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
        private const val callbackSha256 = "47cf7ddb2849844a4dcdeabf4436ac3538c19ea9e03225d7365e555acd478d48"
        private const val orderRequest = """{"user_id":"synthetic-creator-338","params":"{\"out_trade_no\":\"synthetic-order-338-01\"}","ts":1781740800,"sign":"86ad865b5d2266ca66784ed37a94dea3"}"""
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
        private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun writeJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
    }
}
