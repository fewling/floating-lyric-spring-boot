package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AfdianIngressTestClock
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.LocalSupporterStoreCli
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoverySnapshot
import com.floating.lyrics.core.supporters.SupporterRecoveryState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Synthetic local HTTP/receipt/R1/publication behaviors; not actual Afdian or cloud evidence. */
@Tag("local-dynamodb")
class SupporterAfdianIngressHttpTest {
    @Test
    fun `authenticated verified Afdian order is durably received before explicit R1 publishes its privacy-safe recognition`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            // DDL and head initialization only. Never seed an inbox event or public projection.
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-positive-tracer"))
            Files.write(evidence.resolve("callback.json"), callback.toByteArray(UTF_8), CREATE_NEW)
            ProviderFixture(Files.createDirectory(evidence.resolve("provider"))).use { provider ->
                val fixed = AfdianIngressTestClock(Instant.parse("2026-06-18T00:00:00Z"))
                val context = SpringApplicationBuilder(CoreApplication::class.java)
                    .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { application ->
                        // Standard present Spring API: no absent Afdian class/bean is referenced.
                        // The future local composition must inject this Clock, not an HTTP time parameter.
                        application.beanFactory.registerSingleton("afdianTracerClock", fixed)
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
                        "--local.supporters-afdian.creator-user-id=$creatorUserId",
                        "--local.supporters-afdian.api-token=$apiToken",
                        "--local.supporters-afdian.provider-endpoint=${provider.endpoint}",
                    )
                try {
                    assertEquals(fixed, context.getBean(Clock::class.java), "Clock is a constructor/bean test control only.")
                    assertEquals(listOf("local-supporter-store"), context.environment.activeProfiles.toList())
                    val store = context.getBean(SharedSupporterStore::class.java)
                    store.initializeSynthetic(writerEpoch = 1)
                    assertNull(store.receipt(key), "A fresh real dataset must have no event before ingress.")
                    val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                    val base = URI("http://127.0.0.1:$port")
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(noProxy).build().use { client ->
                            val empty = get(client, base, evidence, "before-ingress")
                            assertEquals(200, empty.statusCode(), "Normal public HTTP must work before the ingress assertion.")
                            assertEquals(0, json.readTree(empty.body()).get("items").size())
                            val emptyEtag = empty.headers().firstValue("ETag").orElseThrow()

                            val request = HttpRequest.newBuilder(base.resolve("/internal/local/supporters/afdian?token=$verificationToken"))
                                .timeout(Duration.ofSeconds(25))
                                .header("Content-Type", "application/json; charset=UTF-8")
                                .POST(HttpRequest.BodyPublishers.ofByteArray(callback.toByteArray(UTF_8))).build()
                            // One send; no application retry or automatic R1/publication.
                            val acknowledged = exchange(client, request, evidence, "ingress")
                            val observed = provider.snapshot("after-ingress") // Persist observations BEFORE assertions.
                            provider.assertHealthy()
                            // A real missing-route404 is the intended candidate RED only after root proves setup/cleanup.
                            // No absent symbol, generated carrier, bean lookup or guessed outcome stands in for RED.
                            assertEquals(200, acknowledged.statusCode(),
                                "Authenticated verified ingress must acknowledge a durable receipt; actual evidence: $evidence")
                            assertEquals(0, acknowledged.body().size, "This private acknowledgement is empty, not provider ec:200.")
                            assertProviderRequests(observed, provider.endpoint)

                            val durable = store.receipt(key)
                            assertNotNull(durable, "HTTP 200 must correspond to a real shared durable receipt.")
                            val received = checkNotNull(durable)
                            assertEquals(key, received.key)
                            assertEquals(callbackSha256, received.rawPayloadSha256)
                            assertEquals(SupporterReceiptState.RECEIVED, received.state)
                            assertNull(received.recognitionVersion)
                            assertNull(received.catalogVersion)
                            val afterReceipt = get(client, base, evidence, "after-receipt")
                            assertEquals(200, afterReceipt.statusCode())
                            assertArrayEquals(empty.body(), afterReceipt.body(), "Receipt is not implicit publication.")
                            assertEquals(emptyEtag, afterReceipt.headers().firstValue("ETag").orElseThrow())

                            // Existing separate R1 operator, not a coordinator substituted into the HTTP process,
                            // receive-synthetic, publish-synthetic or Ko-fi-only process-kofi-pending.
                            val recovered = recover(database.endpoint, Files.createDirectory(evidence.resolve("r1")))
                            assertEquals(0, recovered.exit, recovered.stdout + recovered.stderr)
                            val outcome = json.readTree(recovered.stdout)
                            assertTrue(outcome.get("synthetic").booleanValue())
                            assertEquals("NONE_LOCAL_REHEARSAL", outcome.get("authorization").stringValue())
                            assertFalse(outcome.get("cloudDurabilityProven").booleanValue())
                            assertFalse(outcome.get("paidWorkAuthorized").booleanValue())
                            assertEquals("RECOVERY_LOCAL", outcome.get("outcome").stringValue())
                            assertEquals("APPLIED", outcome.get("recovery").get("state").stringValue())
                            assertEquals(1L, outcome.get("recovery").get("attemptCount").longValue())
                            val operatorReceipt = outcome.get("receipt")
                            assertEquals("afdian", operatorReceipt.get("platform").stringValue())
                            assertEquals(eventId, operatorReceipt.get("eventId").stringValue())
                            assertEquals(callbackSha256, operatorReceipt.get("rawPayloadSha256").stringValue())
                            assertEquals("APPLIED", operatorReceipt.get("state").stringValue())
                            assertEquals(1L, operatorReceipt.get("recognitionVersion").longValue())
                            assertEquals(1L, operatorReceipt.get("catalogVersion").longValue())
                            val applied = checkNotNull(store.receipt(key))
                            assertEquals(received.copy(state = SupporterReceiptState.APPLIED,
                                recognitionVersion = 1, catalogVersion = 1), applied)

                            val published = get(client, base, evidence, "published")
                            assertEquals(200, published.statusCode())
                            assertArrayEquals(expectedPublicBody.toByteArray(UTF_8), published.body(),
                                "Literal provider-owned row, field order, bytes and privacy must survive real R1 publication.")
                            assertEquals(expectedRevision, json.readTree(published.body()).get("revision").stringValue())
                            assertEquals(expectedPublicBodySha256, sha256(published.body()))
                            assertEquals(expectedEtag, published.headers().firstValue("ETag").orElseThrow())
                            assertEquals("no-cache", published.headers().firstValue("Cache-Control").orElseThrow())
                            assertEquals("300", published.headers().firstValue("Supporters-Refresh-After").orElseThrow())
                            assertPublicPrivacy(String(published.body(), UTF_8))
                            val conditional = get(client, base, evidence, "not-modified", expectedEtag)
                            assertEquals(304, conditional.statusCode())
                            assertEquals(0, conditional.body().size)
                            assertEquals(expectedEtag, conditional.headers().firstValue("ETag").orElseThrow())
                            assertEquals("no-cache", conditional.headers().firstValue("Cache-Control").orElseThrow())
                            assertEquals("300", conditional.headers().firstValue("Supporters-Refresh-After").orElseThrow())
                            val finalObserved = provider.snapshot("after-r1-and-public-read")
                            provider.assertHealthy()
                            assertEquals(3, finalObserved.size, "R1/public reads must not re-verify with the provider.")

                            retainReceipt(evidence.resolve("receipt-before-applied-replay.json"), applied)
                            val recoveryBefore = retainRecoveryJournal(evidence.resolve("recovery-before-applied-replay.json"),
                                database.endpoint, applied)
                            assertEquals(SupporterRecoveryState.APPLIED, recoveryBefore.state)
                            assertEquals(key, recoveryBefore.key)
                            assertEquals(callbackSha256, recoveryBefore.rawPayloadSha256)
                            assertEquals(1L, recoveryBefore.attemptCount)
                            assertEquals(1L, recoveryBefore.recognitionVersion)
                            assertEquals(1L, recoveryBefore.catalogVersion)
                            writeJson(evidence.resolve("clock-before-applied-replay.json"), fixed.observation())
                            fixed.forbidSamples()
                            provider.forbidFurtherRequests()
                            writeJson(evidence.resolve("clock-applied-replay-guard-armed.json"), fixed.observation())

                            // Reuse the original valid immutable HTTP request; no second R1 or publication call.
                            val replayed = exchange(client, request, evidence, "applied-replay")
                            writeJson(evidence.resolve("clock-after-applied-replay.json"), fixed.observation())
                            val afterApplied = checkNotNull(store.receipt(key))
                            retainReceipt(evidence.resolve("receipt-after-applied-replay.json"), afterApplied)
                            val recoveryAfter = retainRecoveryJournal(evidence.resolve("recovery-after-applied-replay.json"),
                                database.endpoint, afterApplied)
                            val afterPublished = get(client, base, evidence, "published-after-applied-replay")
                            val afterConditional = get(client, base, evidence, "not-modified-after-applied-replay", expectedEtag)

                            assertEquals(200, replayed.statusCode(), "Authenticated APPLIED replay must acknowledge the original receipt.")
                            assertEquals(0, replayed.body().size)
                            assertEquals(applied, afterApplied, "APPLIED replay must preserve the exact receipt and both publication versions.")
                            assertEquals(recoveryBefore, recoveryAfter, "APPLIED replay must not admit, reschedule or rewrite any recovery metadata.")
                            assertEquals(200, afterPublished.statusCode())
                            assertArrayEquals(expectedPublicBody.toByteArray(UTF_8), afterPublished.body())
                            assertEquals(expectedEtag, afterPublished.headers().firstValue("ETag").orElseThrow())
                            assertEquals("no-cache", afterPublished.headers().firstValue("Cache-Control").orElseThrow())
                            assertEquals("300", afterPublished.headers().firstValue("Supporters-Refresh-After").orElseThrow())
                            assertPublicPrivacy(String(afterPublished.body(), UTF_8))
                            assertEquals(304, afterConditional.statusCode())
                            assertEquals(0, afterConditional.body().size)
                            assertEquals(expectedEtag, afterConditional.headers().firstValue("ETag").orElseThrow())
                            assertEquals("no-cache", afterConditional.headers().firstValue("Cache-Control").orElseThrow())
                            assertEquals("300", afterConditional.headers().firstValue("Supporters-Refresh-After").orElseThrow())

                            // Seal actual accepted contacts before the final no-extra-work assertions.
                            provider.close()
                            provider.snapshot("after-applied-replay-and-close")
                            provider.assertHealthy()
                            provider.assertNoFurtherRequests()
                            fixed.assertNoResample()
                        }
                } finally {
                    try { context.close() } finally {
                        writeJson(evidence.resolve("application-stop.json"), mapOf("contextActive" to context.isActive))
                        writeJson(evidence.resolve("clock-final.json"), fixed.observation())
                        check(!context.isActive) { "Owned Spring context did not close; this is a cleanup failure." }
                    }
                }
                fixed.assertNoResample()
            }
        }
    }

    @Test
    fun `mismatched Afdian sponsor preserves the published receipt recovery and nonempty last-good catalog`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        val rejectedKey = SupporterEventKey(SupporterPlatform.AFDIAN, MismatchedSponsorOracle.eventId)
        data class PublishedBaseline(val receipt: SupporterEventReceipt, val recovery: SupporterRecoverySnapshot, val body: ByteArray)

        fun client(): HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).proxy(noProxy).build()

        fun assertPublished(response: HttpResponse<ByteArray>) {
            assertEquals(200, response.statusCode())
            assertArrayEquals(expectedPublicBody.toByteArray(UTF_8), response.body())
            assertEquals(expectedRevision, json.readTree(response.body()).get("revision").stringValue())
            assertEquals(expectedPublicBodySha256, sha256(response.body()))
            assertEquals(expectedEtag, response.headers().firstValue("ETag").orElseThrow())
            assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
            assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
            assertPublicPrivacy(String(response.body(), UTF_8))
            assertFalse(String(response.body(), UTF_8).contains(MismatchedSponsorOracle.eventId))
        }

        fun assertNotModified(response: HttpResponse<ByteArray>) {
            assertEquals(304, response.statusCode())
            assertEquals(0, response.body().size)
            assertEquals(expectedEtag, response.headers().firstValue("ETag").orElseThrow())
            assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
            assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
        }

        fun retainRejectedReceipt(path: Path, receipt: SupporterEventReceipt?) =
            writeJson(path, mapOf("platform" to rejectedKey.platform.wireName, "eventId" to rejectedKey.eventId,
                "receiptPresent" to (receipt != null), "receipt" to receipt?.let {
                    mapOf("platform" to it.key.platform.wireName, "eventId" to it.key.eventId,
                        "rawPayloadSha256" to it.rawPayloadSha256, "state" to it.state.name,
                        "recognitionVersion" to it.recognitionVersion, "catalogVersion" to it.catalogVersion)
                }))

        assertEquals(MismatchedSponsorOracle.callbackSha256, sha256(MismatchedSponsorOracle.callback.toByteArray(UTF_8)))
        assertEquals(MismatchedSponsorOracle.orderRequestSha256, sha256(MismatchedSponsorOracle.orderRequest.toByteArray(UTF_8)))
        assertEquals(MismatchedSponsorOracle.orderResponseSha256, sha256(MismatchedSponsorOracle.orderResponse.toByteArray(UTF_8)))
        assertEquals(MismatchedSponsorOracle.sponsorResponseSha256, sha256(MismatchedSponsorOracle.sponsorResponse.toByteArray(UTF_8)))
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("afdian-mismatched-sponsor-tracer"))
            val baselineEvidence = Files.createDirectory(evidence.resolve("baseline"))
            val rejectionEvidence = Files.createDirectory(evidence.resolve("rejection"))

            fun openContext(provider: ProviderFixture, fixed: AfdianIngressTestClock): ConfigurableApplicationContext =
                SpringApplicationBuilder(CoreApplication::class.java)
                    .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { application ->
                        application.beanFactory.registerSingleton("afdianTracerClock", fixed)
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
                        "--local.supporters-afdian.creator-user-id=$creatorUserId",
                        "--local.supporters-afdian.api-token=$apiToken",
                        "--local.supporters-afdian.provider-endpoint=${provider.endpoint}",
                    )

            // Establish the row through the real ingress and separate R1; never seed a projection.
            Files.write(baselineEvidence.resolve("callback.json"), callback.toByteArray(UTF_8), CREATE_NEW)
            val baseline = ProviderFixture(Files.createDirectory(baselineEvidence.resolve("provider"))).use { provider ->
                val fixed = AfdianIngressTestClock(Instant.parse("2026-06-18T00:00:00Z"))
                val context = openContext(provider, fixed)
                val publishedBaseline = try {
                    assertEquals(fixed, context.getBean(Clock::class.java))
                    assertEquals(listOf("local-supporter-store"), context.environment.activeProfiles.toList())
                    val store = context.getBean(SharedSupporterStore::class.java)
                    store.initializeSynthetic(writerEpoch = 1)
                    assertNull(store.receipt(key))
                    assertNull(store.receipt(rejectedKey))
                    val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                    val base = URI("http://127.0.0.1:$port")
                    client().use { http ->
                        val empty = get(http, base, baselineEvidence, "before-ingress")
                        assertEquals(200, empty.statusCode())
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        writeJson(baselineEvidence.resolve("clock-before-ingress.json"), fixed.observation())
                        assertEquals(0, fixed.observation()["sampleAttempts"])
                        val request = HttpRequest.newBuilder(base.resolve("/internal/local/supporters/afdian?token=$verificationToken"))
                            .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(callback.toByteArray(UTF_8))).build()
                        val acknowledged = exchange(http, request, baselineEvidence, "ingress")
                        val observed = provider.snapshot("after-ingress")
                        writeJson(baselineEvidence.resolve("clock-after-ingress.json"), fixed.observation())
                        val received = checkNotNull(store.receipt(key))
                        retainReceipt(baselineEvidence.resolve("receipt-received.json"), received)
                        provider.assertHealthy()
                        assertEquals(200, acknowledged.statusCode())
                        assertEquals(0, acknowledged.body().size)
                        assertProviderRequests(observed, provider.endpoint)
                        assertEquals(key, received.key)
                        assertEquals(callbackSha256, received.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, received.state)
                        assertNull(received.recognitionVersion)
                        assertNull(received.catalogVersion)
                        fixed.forbidSamples()
                        provider.forbidFurtherRequests()
                        writeJson(baselineEvidence.resolve("clock-guard-armed.json"), fixed.observation())

                        val recovered = recover(database.endpoint, Files.createDirectory(baselineEvidence.resolve("r1")))
                        assertEquals(0, recovered.exit, recovered.stdout + recovered.stderr)
                        val outcome = json.readTree(recovered.stdout)
                        assertEquals("RECOVERY_LOCAL", outcome.get("outcome").stringValue())
                        assertTrue(outcome.get("synthetic").booleanValue())
                        assertEquals("NONE_LOCAL_REHEARSAL", outcome.get("authorization").stringValue())
                        assertFalse(outcome.get("cloudDurabilityProven").booleanValue())
                        assertFalse(outcome.get("paidWorkAuthorized").booleanValue())
                        assertEquals("APPLIED", outcome.get("recovery").get("state").stringValue())
                        assertEquals(1L, outcome.get("recovery").get("attemptCount").longValue())
                        val applied = checkNotNull(store.receipt(key))
                        retainReceipt(baselineEvidence.resolve("receipt-applied.json"), applied)
                        val recovery = retainRecoveryJournal(baselineEvidence.resolve("recovery-applied.json"), database.endpoint, applied)
                        val published = get(http, base, baselineEvidence, "published")
                        val conditional = get(http, base, baselineEvidence, "not-modified", expectedEtag)
                        assertEquals(received.copy(state = SupporterReceiptState.APPLIED,
                            recognitionVersion = 1, catalogVersion = 1), applied)
                        assertEquals(SupporterRecoveryState.APPLIED, recovery.state)
                        assertEquals(key, recovery.key)
                        assertEquals(callbackSha256, recovery.rawPayloadSha256)
                        assertEquals(1L, recovery.attemptCount)
                        assertEquals(1L, recovery.recognitionVersion)
                        assertEquals(1L, recovery.catalogVersion)
                        assertPublished(published)
                        assertNotModified(conditional)
                        PublishedBaseline(applied, recovery, published.body())
                    }
                } finally {
                    try { context.close() } finally {
                        writeJson(baselineEvidence.resolve("application-stop.json"), mapOf("contextActive" to context.isActive,
                            "ownerJvmPid" to ProcessHandle.current().pid()))
                        writeJson(baselineEvidence.resolve("clock-final.json"), fixed.observation())
                        check(!context.isActive) { "Owned baseline Spring context did not close." }
                    }
                }
                provider.close()
                provider.snapshot("after-close")
                provider.assertHealthy()
                provider.assertNoFurtherRequests()
                fixed.assertNoResample()
                publishedBaseline
            }

            // Reopen only the application over the same dataset; no second initialization or R1.
            Files.write(rejectionEvidence.resolve("callback.json"), MismatchedSponsorOracle.callback.toByteArray(UTF_8), CREATE_NEW)
            ProviderFixture(Files.createDirectory(rejectionEvidence.resolve("provider")), ProviderScenario.MISMATCHED_SPONSOR).use { provider ->
                val fixed = AfdianIngressTestClock(Instant.parse("2026-06-18T00:00:00Z"))
                val context = openContext(provider, fixed)
                try {
                    assertEquals(fixed, context.getBean(Clock::class.java))
                    assertEquals(listOf("local-supporter-store"), context.environment.activeProfiles.toList())
                    val store = context.getBean(SharedSupporterStore::class.java)
                    val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                    val base = URI("http://127.0.0.1:$port")
                    client().use { http ->
                        val before = store.receipt(rejectedKey)
                        retainRejectedReceipt(rejectionEvidence.resolve("receipt-rejected-before.json"), before)
                        val baselineBefore = checkNotNull(store.receipt(key))
                        retainReceipt(rejectionEvidence.resolve("receipt-baseline-before.json"), baselineBefore)
                        val recoveryBefore = retainRecoveryJournal(rejectionEvidence.resolve("recovery-baseline-before.json"),
                            database.endpoint, baselineBefore)
                        val publicBefore = get(http, base, rejectionEvidence, "before-rejection")
                        val conditionalBefore = get(http, base, rejectionEvidence, "not-modified-before-rejection", expectedEtag)
                        assertNull(before)
                        assertEquals(baseline.receipt, baselineBefore, "Closing the first context must preserve its real APPLIED receipt.")
                        assertEquals(baseline.recovery, recoveryBefore)
                        assertArrayEquals(baseline.body, publicBefore.body())
                        assertPublished(publicBefore)
                        assertNotModified(conditionalBefore)
                        writeJson(rejectionEvidence.resolve("clock-before-ingress.json"), fixed.observation())
                        assertEquals(0, fixed.observation()["sampleAttempts"])
                        val request = HttpRequest.newBuilder(base.resolve("/internal/local/supporters/afdian?token=$verificationToken"))
                            .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(MismatchedSponsorOracle.callback.toByteArray(UTF_8))).build()
                        val rejected = exchange(http, request, rejectionEvidence, "ingress")
                        val observed = provider.snapshot("after-ingress")
                        writeJson(rejectionEvidence.resolve("clock-after-ingress.json"), fixed.observation())
                        val after = store.receipt(rejectedKey)
                        retainRejectedReceipt(rejectionEvidence.resolve("receipt-rejected-after.json"), after)
                        val baselineAfter = checkNotNull(store.receipt(key))
                        retainReceipt(rejectionEvidence.resolve("receipt-baseline-after.json"), baselineAfter)
                        val recoveryAfter = retainRecoveryJournal(rejectionEvidence.resolve("recovery-baseline-after.json"),
                            database.endpoint, baselineAfter)
                        val publicAfter = get(http, base, rejectionEvidence, "published-after-rejection")
                        val conditionalAfter = get(http, base, rejectionEvidence, "not-modified-after-rejection", expectedEtag)

                        provider.assertHealthy()
                        assertMismatchedProviderRequests(observed, provider.endpoint)
                        assertEquals(503, rejected.statusCode(), "A paid order without its verified sponsor must remain unavailable.")
                        assertEquals(0, rejected.body().size)
                        assertNull(after, "Mismatched sponsor evidence must not acquire a recognition receipt.")
                        assertEquals(baselineBefore, baselineAfter)
                        assertEquals(recoveryBefore, recoveryAfter, "A rejected new hint must not rewrite any of the real recovery metadata.")
                        assertArrayEquals(baseline.body, publicAfter.body(), "Mismatched evidence must retain the populated last-good catalog.")
                        assertPublished(publicAfter)
                        assertNotModified(conditionalAfter)
                        fixed.forbidSamples()
                        provider.forbidFurtherRequests()
                        writeJson(rejectionEvidence.resolve("clock-guard-armed.json"), fixed.observation())
                    }
                } finally {
                    try { context.close() } finally {
                        writeJson(rejectionEvidence.resolve("application-stop.json"), mapOf("contextActive" to context.isActive,
                            "ownerJvmPid" to ProcessHandle.current().pid()))
                        writeJson(rejectionEvidence.resolve("clock-final.json"), fixed.observation())
                        check(!context.isActive) { "Owned rejection Spring context did not close." }
                    }
                }
                provider.close()
                provider.snapshot("after-close")
                provider.assertHealthy()
                provider.assertNoFurtherRequests()
                fixed.assertNoResample()
            }
        }
    }

    private fun assertMismatchedProviderRequests(observed: List<ProviderRequest>, endpoint: URI) {
        assertEquals(3, observed.size, "The exact order, latest-order prefix and complete sponsor lookup must precede mismatch rejection.")
        for ((index, expected) in listOf("/api/open/query-order" to MismatchedSponsorOracle.orderRequest,
            "/api/open/query-order" to latestOrderRequest, "/api/open/query-sponsor" to sponsorRequest).withIndex()) {
            val actual = observed[index]
            assertEquals("POST", actual.method)
            assertEquals(expected.first, actual.target)
            assertArrayEquals(expected.second.toByteArray(UTF_8), actual.body)
            assertEquals(listOf("application/json"), actual.headers["content-type"])
            assertEquals(listOf(userAgent), actual.headers["user-agent"])
            assertEquals(listOf(endpoint.rawAuthority), actual.headers["host"])
            assertNull(actual.headers["authorization"])
            assertNull(actual.headers["proxy-authorization"])
            for (private in listOf(apiToken, verificationToken, "PRIVATE_CALLBACK_NOT_PUBLIC", "CALLBACK_USER_MUST_NOT_WIN")) {
                assertFalse(String(actual.wire, UTF_8).contains(private))
            }
        }
    }

    private fun get(client: HttpClient, base: URI, evidence: Path, label: String, etag: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(base.resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache")
        if (etag != null) request.header("If-None-Match", etag)
        return exchange(client, request.GET().build(), evidence, label)
    }

    private fun exchange(client: HttpClient, request: HttpRequest, evidence: Path, label: String): HttpResponse<ByteArray> {
        val started = System.nanoTime()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(evidence.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        writeJson(evidence.resolve("$label-http.json"), mapOf("method" to request.method(),
            "uri" to request.uri().toString(), "status" to response.statusCode(), "headers" to response.headers().map(),
            "bodySha256" to sha256(response.body()), "bodyBytes" to response.body().size,
            "elapsedNanos" to System.nanoTime() - started, "observedUtc" to Instant.now().toString()))
        return response
    }

    private fun retainReceipt(path: Path, receipt: SupporterEventReceipt) = writeJson(path, mapOf(
        "platform" to receipt.key.platform.wireName, "eventId" to receipt.key.eventId,
        "rawPayloadSha256" to receipt.rawPayloadSha256, "state" to receipt.state.name,
        "recognitionVersion" to receipt.recognitionVersion, "catalogVersion" to receipt.catalogVersion))

    private fun retainRecoveryJournal(path: Path, endpoint: URI, receipt: SupporterEventReceipt): SupporterRecoverySnapshot =
        LocalSupporterDynamoClient.connect(endpoint).use { client ->
            val snapshot = DynamoSupporterRecoveryJournal(client,
                SupporterDynamoSettings(inboxTable, catalogTable, namespace)).read(receipt)
            writeJson(path, mapOf("platform" to receipt.key.platform.wireName, "eventId" to receipt.key.eventId,
                "rawPayloadSha256" to receipt.rawPayloadSha256, "recovery" to snapshot?.let {
                    mapOf("key" to mapOf("platform" to it.key.platform.wireName, "eventId" to it.key.eventId),
                        "rawPayloadSha256" to it.rawPayloadSha256, "state" to it.state.name, "revision" to it.revision,
                        "runId" to it.runId, "attemptId" to it.attemptId, "attemptCount" to it.attemptCount,
                        "expectedWriterEpoch" to it.expectedWriterEpoch, "admittedAtEpochMillis" to it.admittedAtEpochMillis,
                        "recognitionVersion" to it.recognitionVersion, "catalogVersion" to it.catalogVersion,
                        "previousAttemptId" to it.previousAttemptId, "reasonCode" to it.reasonCode?.name,
                        "backoffAtEpochMillis" to it.backoffAtEpochMillis, "nextAttemptAtEpochMillis" to it.nextAttemptAtEpochMillis,
                        "alert" to it.alert?.let { alert -> mapOf("kind" to alert.kind, "delivery" to alert.delivery) },
                        "quarantinedAtEpochMillis" to it.quarantinedAtEpochMillis, "previousRunId" to it.previousRunId,
                        "runBaseRevision" to it.runBaseRevision, "replayRequestId" to it.replayRequestId)
                }))
            checkNotNull(snapshot) { "The actually APPLIED recovery journal must remain present across ingress replay." }
        }

    private fun assertProviderRequests(observed: List<ProviderRequest>, endpoint: URI) {
        assertEquals(3, observed.size, "Exactly the verified order, latest-order prefix and complete one-page sponsor request are allowed.")
        for ((index, expected) in listOf("/api/open/query-order" to orderRequest, "/api/open/query-order" to latestOrderRequest,
            "/api/open/query-sponsor" to sponsorRequest).withIndex()) {
            val actual = observed[index]
            assertEquals("POST", actual.method)
            assertEquals(expected.first, actual.target)
            assertArrayEquals(expected.second.toByteArray(UTF_8), actual.body,
                "The independent literal fixes creator, string params, integer time and MD5; never use the product signer as oracle.")
            assertEquals(listOf("application/json"), actual.headers["content-type"])
            assertEquals(listOf(userAgent), actual.headers["user-agent"])
            assertEquals(listOf(endpoint.rawAuthority), actual.headers["host"])
            assertNull(actual.headers["authorization"], "No bearer/API-token header is permitted.")
            assertNull(actual.headers["proxy-authorization"])
            val sent = String(actual.wire, UTF_8)
            for (private in listOf(apiToken, verificationToken, "PRIVATE_CALLBACK_NOT_PUBLIC", "CALLBACK_USER_MUST_NOT_WIN")) {
                assertFalse(sent.contains(private), "Provider request disclosed callback/auth input instead of a signed order hint.")
            }
        }
    }

    private data class OperatorResult(val exit: Int, val stdout: String, val stderr: String)

    private fun recover(endpoint: URI, run: Path): OperatorResult {
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
        require(scratch.isAbsolute && Files.isDirectory(scratch))
        val temporary = Files.createTempDirectory(scratch, "afdian-r1-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Use the existing root-owned localSupportersStoreTest task's actual operator classpath."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath, LocalSupporterStoreCli::class.java.name,
            "recover-synthetic", "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", inboxTable, "--catalog-table", catalogTable, "--namespace", namespace,
            "--platform", "afdian", "--event-id-base64", "c3ludGhldGljLW9yZGVyLTMzOC0wMQ==", "--writer-epoch", "1")
        val argumentFile = run.resolve("java-arguments.txt")
        Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n", transform = ::javaArgument), UTF_8, CREATE_NEW)
        val stdout = run.resolve("stdout.log")
        val stderr = run.resolve("stderr.log")
        val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) { environment["SystemRoot"] = systemRoot; environment["WINDIR"] = systemRoot }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        writeJson(run.resolve("process-command.json"), mapOf("argv" to builder.command(), "cwd" to run.toString(),
            "argumentFile" to argumentFile.toString(), "argumentFileSha256" to sha256(Files.readAllBytes(argumentFile))))
        val startedUtc = Instant.now()
        val started = System.nanoTime()
        val process = builder.start() // Only this retained handle may be terminated by this test.
        var forced = false
        try {
            process.outputStream.close()
            check(process.waitFor(25, SECONDS)) { "Existing R1 operator exceeded its unchanged25s local deadline; evidence=$run" }
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().count { it.isNotBlank() }, "Existing operator emits one actual JSON object.")
            for (text in listOf(output, error)) {
                for (private in listOf(apiToken, verificationToken, "PRIVATE_", callback, expectedPublicBody, run.toString())) {
                    assertFalse(text.contains(private), "Operator output must preserve its existing privacy boundary.")
                }
            }
            return OperatorResult(process.exitValue(), output, error)
        } finally {
            try {
                if (process.isAlive) { forced = true; process.destroyForcibly(); check(process.waitFor(5, SECONDS)) }
                check(!process.isAlive && ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true)) {
                    "Exact owned R1 operator did not terminate."
                }
            } finally {
                val receipt = linkedMapOf<String, Any>("pid" to process.pid(), "startedUtc" to startedUtc.toString(),
                    "endedUtc" to Instant.now().toString(), "elapsedNanos" to System.nanoTime() - started,
                    "forcedStop" to forced, "processAlive" to process.isAlive)
                if (!process.isAlive) receipt["exitCode"] = process.exitValue()
                writeJson(run.resolve("process-receipt.json"), receipt)
            }
        }
    }

    internal data class ProviderRequest(val method: String, val target: String, val headers: Map<String, List<String>>,
        val body: ByteArray, val wire: ByteArray)

    /** Real owned numeric-loopback HTTP fixture. Its responses simulate only the external provider. */
    internal enum class ProviderScenario { VERIFIED_ORDER, UNPAID_ORDER, MISMATCHED_SPONSOR }

    internal class ProviderFixture(
        private val evidence: Path,
        private val scenario: ProviderScenario = ProviderScenario.VERIFIED_ORDER,
    ) : AutoCloseable {
        private val expectedRequestCount = if (scenario == ProviderScenario.UNPAID_ORDER) 1 else 3
        private val unpaidOrderResponse = """{"ec":200,"data":{"list":[{"out_trade_no":"synthetic-order-338-01","user_id":"u1","user_name":"  nin  ","month":6,"status":0,"total_amount":"PRIVATE_ORDER_AMOUNT","currency":"PRIVATE_ORDER_CURRENCY"}],"total_page":1,"total_count":1},"em":"PRIVATE_PROVIDER_MESSAGE"}"""

        private val listener = ServerSocket()
        private val closed = AtomicBoolean()
        private val active = AtomicReference<Socket?>()
        private val problem = AtomicReference<String?>()
        private val sequence = AtomicInteger()
        private val furtherRequestsForbidden = AtomicBoolean()
        private val forbiddenConnections = AtomicInteger()
        private val requests = CopyOnWriteArrayList<ProviderRequest>()
        private var worker: Thread? = null
        private var deadline: Long? = null // Starts on the first actual accepted provider connection.
        val endpoint: URI

        init {
            try {
                listener.reuseAddress = false
                listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 2)
                endpoint = URI("http://127.0.0.1:${listener.localPort}")
                writeJson(evidence.resolve("ready.json"), mapOf("endpoint" to endpoint.toString(),
                    "host" to listener.inetAddress.hostAddress, "port" to listener.localPort,
                    "qualification" to "SIMULATED_EXTERNAL_PROVIDER_NOT_AFDIAN_SUCCESS",
                    "scenario" to scenario.name, "expectedRequestCount" to expectedRequestCount,
                    "headerCapBytes" to 32768, "bodyCapBytes" to 65536, "exchangeBudgetMillis" to 5000))
                worker = Thread({ serve() }, "owned-afdian-fixture-${listener.localPort}")
                    .apply { isDaemon = false; start() }
            } catch (failure: Throwable) {
                listener.close()
                worker?.join(3000)
                throw failure
            }
        }

        fun snapshot(label: String): List<ProviderRequest> = requests.toList().also { actual ->
            writeJson(evidence.resolve("$label.json"), mapOf("actualRequestCount" to actual.size,
                "acceptedConnectionCount" to sequence.get(), "forbiddenConnectionCount" to forbiddenConnections.get(),
                "furtherRequestsForbidden" to furtherRequestsForbidden.get(),
                "fixtureProblem" to problem.get(), "requests" to actual.mapIndexed { index, request ->
                    mapOf("sequence" to index + 1, "method" to request.method, "target" to request.target,
                        "headers" to request.headers, "bodyBytes" to request.body.size, "bodySha256" to sha256(request.body))
                }))
        }

        fun assertHealthy() {
            check(problem.get() == null) { "Fixture/framing failure is not the intended ingress RED: ${problem.get()}; evidence=$evidence" }
        }

        /** Opt-in only: replay cannot depend on another response, even after the original5s window. */
        fun forbidFurtherRequests() {
            check(!closed.get() && sequence.get() == expectedRequestCount && requests.size == expectedRequestCount) {
                "Expected exactly the selected scenario's allowed provider contacts before arming its guard."
            }
            check(furtherRequestsForbidden.compareAndSet(false, true)) { "Replay provider guard was already armed." }
            writeJson(evidence.resolve("further-requests-forbidden.json"), mapOf("acceptedConnectionCount" to sequence.get(),
                "actualRequestCount" to requests.size, "armedUtc" to Instant.now().toString()))
        }

        fun assertNoFurtherRequests() {
            check(furtherRequestsForbidden.get() && sequence.get() == expectedRequestCount && forbiddenConnections.get() == 0) {
                "The selected scenario contacted the provider beyond its allowed request count; evidence=$evidence"
            }
        }

        private fun serve() {
            try {
                while (!closed.get()) {
                    val socket = listener.accept()
                    active.set(socket)
                    val number = sequence.incrementAndGet()
                    val capture = ByteArrayOutputStream()
                    try {
                        socket.use {
                            if (furtherRequestsForbidden.get() || scenario != ProviderScenario.VERIFIED_ORDER && number > expectedRequestCount) {
                                forbiddenConnections.incrementAndGet()
                                writeJson(evidence.resolve("$number-forbidden-connection.json"), mapOf("acceptedConnectionNumber" to number,
                                    "observedUtc" to Instant.now().toString(), "qualification" to "ACTUAL_FORBIDDEN_PROVIDER_CONTACT_NO_RESPONSE_SUPPLIED"))
                                return@use // Record contact before any framing deadline; supply no fake provider success.
                            }
                            if (deadline == null) deadline = System.nanoTime() + SECONDS.toNanos(5)
                            val input = socket.getInputStream()
                            fun nextByte(): Int {
                                val remaining = checkNotNull(deadline) - System.nanoTime()
                                check(remaining > 0) { "Owned provider fixture exceeded its declared5s exchange window." }
                                socket.soTimeout = minOf(2000L, maxOf(1L, MILLISECONDS.convert(remaining, java.util.concurrent.TimeUnit.NANOSECONDS))).toInt()
                                val byte = input.read()
                                check(byte >= 0) { "Provider request ended before its declared frame." }
                                capture.write(byte)
                                return byte
                            }
                            var tail = 0
                            while (tail != 0x0d0a0d0a) {
                                check(capture.size() < 32768) { "Provider request headers exceeded32KiB." }
                                tail = (tail shl 8) or nextByte()
                            }
                            val head = capture.toByteArray()
                            val lines = String(head, ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
                            val first = checkNotNull(Regex("([A-Z]+) ([^ ]+) HTTP/1\\.[01]").matchEntire(lines.first()))
                            val headers = lines.drop(1).map { line ->
                                val colon = line.indexOf(':')
                                check(colon > 0) { "Malformed provider header." }
                                line.substring(0, colon).lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
                            }.groupBy({ it.first }, { it.second })
                            check(headers["transfer-encoding"] == null) { "This fixture accepts declared Content-Length framing only." }
                            val length = checkNotNull(headers["content-length"]?.singleOrNull()?.toIntOrNull())
                            check(length in 0..65536) { "Provider request body exceeded64KiB or had invalid length." }
                            val body = ByteArray(length) { nextByte().toByte() }
                            val request = ProviderRequest(first.groupValues[1], first.groupValues[2], headers, body, capture.toByteArray())
                            // Record exact observed bytes and event order before comparing with the literal oracle.
                            Files.write(evidence.resolve("$number-request-wire.bin"), request.wire, CREATE_NEW)
                            Files.write(evidence.resolve("$number-request-body.bin"), request.body, CREATE_NEW)
                            writeJson(evidence.resolve("$number-request.json"), mapOf("sequence" to number,
                                "method" to request.method, "target" to request.target, "headers" to request.headers,
                                "wireSha256" to sha256(request.wire), "bodySha256" to sha256(request.body),
                                "receivedUtc" to Instant.now().toString(), "monotonicNanos" to System.nanoTime()))
                            requests.add(request)
                            val expected = when (number) {
                                1 -> if (scenario == ProviderScenario.MISMATCHED_SPONSOR) {
                                    Triple("/api/open/query-order", MismatchedSponsorOracle.orderRequest, MismatchedSponsorOracle.orderResponse)
                                } else {
                                    Triple("/api/open/query-order", orderRequest,
                                        if (scenario == ProviderScenario.UNPAID_ORDER) unpaidOrderResponse else orderResponse)
                                }
                                2 -> Triple("/api/open/query-order", latestOrderRequest,
                                    if (scenario == ProviderScenario.MISMATCHED_SPONSOR) MismatchedSponsorOracle.orderResponse else orderResponse)
                                3 -> Triple("/api/open/query-sponsor", sponsorRequest,
                                    if (scenario == ProviderScenario.MISMATCHED_SPONSOR) MismatchedSponsorOracle.sponsorResponse else sponsorResponse)
                                else -> null
                            }
                            val matched = expected != null && request.method == "POST" && request.target == expected.first &&
                                body.contentEquals(expected.second.toByteArray(UTF_8)) && headers["content-type"] == listOf("application/json") &&
                                headers["user-agent"] == listOf(userAgent) && headers["host"] == listOf(endpoint.rawAuthority) &&
                                !String(request.wire, UTF_8).contains(apiToken) && !String(request.wire, UTF_8).contains(verificationToken)
                            val status = if (matched) 200 else 400
                            val response = (if (matched) checkNotNull(expected).third else "{\"ec\":400}").toByteArray(UTF_8)
                            val frame = ("HTTP/1.1 $status ${if (matched) "OK" else "Bad Request"}\r\n" +
                                "Content-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(ISO_8859_1) + response
                            Files.write(evidence.resolve("$number-response-wire.bin"), frame, CREATE_NEW)
                            socket.getOutputStream().write(frame)
                            socket.getOutputStream().flush()
                            writeJson(evidence.resolve("$number-response-sent.json"), mapOf("status" to status,
                                "wireBytes" to frame.size, "sentUtc" to Instant.now().toString()))
                        }
                    } finally {
                        // Even a malformed/partial request retains what this exact accepted socket actually supplied.
                        Files.write(evidence.resolve("$number-observed-prefix.bin"), capture.toByteArray(), CREATE_NEW)
                        active.compareAndSet(socket, null)
                    }
                }
            } catch (failure: Exception) {
                if (!closed.get()) problem.compareAndSet(null, failure.javaClass.simpleName + ": " + failure.message?.take(256))
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { listener.close() } finally {
                try { active.get()?.close() } finally {
                    worker?.join(3000)
                    writeJson(evidence.resolve("stopped.json"), mapOf("listenerClosed" to listener.isClosed,
                        "workerAlive" to (worker?.isAlive ?: false), "activeOwnedSocket" to (active.get() != null),
                        "acceptedConnectionCount" to sequence.get(), "forbiddenConnectionCount" to forbiddenConnections.get(),
                        "actualRequestCount" to requests.size, "fixtureProblem" to problem.get()))
                    check(listener.isClosed && worker?.isAlive != true && active.get() == null) {
                        "Owned provider fixture failed cleanup; not the intended behavioral RED."
                    }
                }
            }
        }
    }

    /** Independent literals from mismatched-sponsor-fixtures-08.json, never the product signer/mapper. */
    private object MismatchedSponsorOracle {
        const val eventId = "synthetic-order-338-02"
        const val callback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-02","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
        const val callbackSha256 = "6b0952b6624de9a6dfdacd78bb66dac2a360d835e20ddf6958b362a44b71d46f"
        const val orderRequest = """{"user_id":"synthetic-creator-338","params":"{\"out_trade_no\":\"synthetic-order-338-02\"}","ts":1781740800,"sign":"3c3cf75e0bd0154f4c4a5851f15a6868"}"""
        const val orderRequestSha256 = "d5c38867766c49c861e3d59c712438b787f5362484c5e2425e8a6706d265f782"
        const val orderResponse = """{"ec":200,"data":{"list":[{"out_trade_no":"synthetic-order-338-02","user_id":"u1","user_name":"  nin  ","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT","currency":"PRIVATE_ORDER_CURRENCY"}],"total_page":1,"total_count":1},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
        const val orderResponseSha256 = "1c07b5c54cfb4c37974bec5e556affc05d1f4bcddb92e0b0a52e50a837069d59"
        const val sponsorResponse = """{"ec":200,"data":{"list":[{"user":{"user_id":"u2","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"首席应援","rank":30,"pay_month":1},"first_pay_time":1767225600,"last_pay_time":1780272000,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""
        const val sponsorResponseSha256 = "c4f75b07e29a281f28ea09687a52c2380d63947afd3f9c746ce75c516696f027"
    }

    private fun assertPublicPrivacy(text: String) {
        for (private in listOf(verificationToken, apiToken, creatorUserId, eventId,
            "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN", "PROFILE_NAME_MUST_NOT_WIN", "PRIVATE_",
            "out_trade_no", "total_amount", "all_sum_amount", "currency", "amount", "message", "token", "email",
            "rawPayload", "mappingDeclaration", "expectedRecognitionVersion", "recognitionVersion", "catalogVersion",
            "writerEpoch", "attemptCount", "attemptId", "runId", "applicationUuid", "receipt", "recovery")) {
            assertFalse(text.contains(private), "Public catalog leaked private callback/provider/store information.")
        }
    }

    companion object {
        private const val namespace = "synthetic-afdian-338-tracer#supporters#v1"
        private const val eventId = "synthetic-order-338-01"
        private const val verificationToken = "synthetic-only-hook-338"
        private const val creatorUserId = "synthetic-creator-338"
        private const val apiToken = "synthetic-only-api-338"
        // Independent decoded UTF-8 literals copied verbatim from preparation-01/fixtures-01.json (no terminal LF).
        private const val callback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-01","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
        private const val callbackSha256 = "74b64f9cf2b47729e69c746c8bb3dcdce0b40a159725414bc4d5e8440881f96d"
        private const val orderRequest = """{"user_id":"synthetic-creator-338","params":"{\"out_trade_no\":\"synthetic-order-338-01\"}","ts":1781740800,"sign":"86ad865b5d2266ca66784ed37a94dea3"}"""
        // Independent offline published-formula calculation, not a product signer or sponsor-request alias.
        private const val latestOrderRequest = """{"user_id":"synthetic-creator-338","params":"{\"page\":1}","ts":1781740800,"sign":"41c82a0f1db5a986bc60fc7daad6741b"}"""
        private const val sponsorRequest = """{"user_id":"synthetic-creator-338","params":"{\"page\":1}","ts":1781740800,"sign":"41c82a0f1db5a986bc60fc7daad6741b"}"""
        private const val userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val orderResponse = """{"ec":200,"data":{"list":[{"out_trade_no":"synthetic-order-338-01","user_id":"u1","user_name":"  nin  ","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT","currency":"PRIVATE_ORDER_CURRENCY"}],"total_page":1,"total_count":1},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
        private const val sponsorResponse = """{"ec":200,"data":{"list":[{"user":{"user_id":"u1","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"首席应援","rank":30,"pay_month":1},"first_pay_time":1767225600,"last_pay_time":1780272000,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""
        private const val expectedRevision = "aa4c118bd2d533ab441267886186ba6c0a0ca03fed953f504b97416105d69fa2"
        private const val expectedPublicBody = """{"schemaVersion":1,"revision":"aa4c118bd2d533ab441267886186ba6c0a0ca03fed953f504b97416105d69fa2","items":[{"platform":"afdian","userId":"u1","tier":"首席应援","rank":30,"supporterSince":"2026-01-01T00:00:00Z","lastSupportAt":"2026-06-01T00:00:00Z","active":true,"displayName":"nin","avatarUrl":null}],"nextCursor":null}"""
        private const val expectedPublicBodySha256 = "a1227932c4040d057ce819e6169a17b2be78984b162e4d4e5657903aceb9e6af"
        private const val expectedEtag = "\"a1227932c4040d057ce819e6169a17b2be78984b162e4d4e5657903aceb9e6af\""
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private val noProxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
        }
        private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun writeJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
    }
}
