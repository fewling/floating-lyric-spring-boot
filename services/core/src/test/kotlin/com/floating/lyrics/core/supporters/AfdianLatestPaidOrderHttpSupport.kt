package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import java.net.Proxy
import java.net.ProxySelector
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
import java.time.ZoneId
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Evidence-only plumbing: actual HTTP, exact-key readback and a counting observer of real system time. */
internal object AfdianLatestPaidOrderHttpSupport {
    val json: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    class ObservingSystemClock private constructor(private val delegate: Clock, private val samples: AtomicInteger) : Clock() {
        constructor() : this(Clock.systemUTC(), AtomicInteger())
        override fun getZone(): ZoneId = delegate.zone
        override fun instant(): Instant { samples.incrementAndGet(); return delegate.instant() }
        override fun millis(): Long { samples.incrementAndGet(); return delegate.millis() }
        override fun withZone(zone: ZoneId): Clock = ObservingSystemClock(delegate.withZone(zone), samples)
        fun sampleCount(): Int = samples.get()
    }

    fun open(endpoint: URI, provider: URI, clock: ObservingSystemClock): ConfigurableApplicationContext =
        SpringApplicationBuilder(CoreApplication::class.java)
            .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> {
                it.beanFactory.registerSingleton("latestPaidOrderObservingSystemClock", clock)
            }).run("--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=${SupporterStoreHttpTestSupport.inboxTable}",
                "--local.supporters-store.catalog-table=${SupporterStoreHttpTestSupport.catalogTable}",
                "--local.supporters-store.namespace=${AfdianLatestPaidOrderOracle.namespace}",
                "--local.supporters-kofi.enabled=false", "--local.supporters-afdian.enabled=true",
                "--local.supporters-afdian.verification-token=${AfdianLatestPaidOrderOracle.verificationToken}",
                "--local.supporters-afdian.creator-user-id=${AfdianLatestPaidOrderOracle.creator}",
                "--local.supporters-afdian.api-token=${AfdianLatestPaidOrderOracle.apiToken}", "--local.supporters-afdian.provider-endpoint=$provider")

    fun client(): HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).proxy(noProxy).build()
    fun post(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String,
        hint: AfdianLatestPaidOrderOracle.Hint): HttpResponse<ByteArray> =
        exchange(http, context, directory, label, HttpRequest.newBuilder(base(context)
            .resolve("/internal/local/supporters/afdian?token=${AfdianLatestPaidOrderOracle.verificationToken}"))
            .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofByteArray(hint.callback.toByteArray(UTF_8))).build())
    fun get(http: HttpClient, context: ConfigurableApplicationContext, directory: Path, label: String,
        etag: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(base(context).resolve("/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache")
        if (etag != null) request.header("If-None-Match", etag)
        return exchange(http, context, directory, label, request.GET().build())
    }
    private fun exchange(http: HttpClient, context: ConfigurableApplicationContext, directory: Path,
        label: String, request: HttpRequest): HttpResponse<ByteArray> {
        val began = Instant.now()
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        Files.write(directory.resolve("$label-body.bin"), response.body(), CREATE_NEW)
        write(directory.resolve("$label-http.json"), mapOf("method" to request.method(),
            "url" to "${request.uri().scheme}://${request.uri().rawAuthority}${request.uri().rawPath}", "queryRecorded" to false,
            "pid" to ProcessHandle.current().pid(), "contextId" to context.id, "port" to base(context).port,
            "startedUtc" to began.toString(), "endedUtc" to Instant.now().toString(), "status" to response.statusCode(),
            "headers" to response.headers().map(), "bodyBytes" to response.body().size, "bodySha256" to sha256(response.body())))
        return response
    }

    fun assertPublic(response: HttpResponse<ByteArray>, literal: String, etag: String) {
        assertEquals(200, response.statusCode())
        assertArrayEquals(literal.toByteArray(UTF_8), response.body(), "Independent literals fix latest order name/duration, sponsor tier and unchanged public shape.")
        assertHeaders(response, etag)
        assertPrivateAbsent(String(response.body(), UTF_8))
    }
    fun assertNotModified(response: HttpResponse<ByteArray>, etag: String) {
        assertEquals(304, response.statusCode())
        assertEquals(0, response.body().size)
        assertHeaders(response, etag)
    }
    private fun assertHeaders(response: HttpResponse<ByteArray>, etag: String) {
        assertEquals(etag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElseThrow())
    }
    fun assertPrivateAbsent(value: String) {
        for (private in listOf(AfdianLatestPaidOrderOracle.apiToken, AfdianLatestPaidOrderOracle.verificationToken,
            AfdianLatestPaidOrderOracle.creator, "synthetic-order-338-lp-", "PRIVATE_", "CALLBACK_", "PROFILE_NAME_MUST_NOT_WIN",
            "UNPAID_NAME_MUST_NOT_WIN", "OTHER_USER_NAME_MUST_NOT_WIN", "_afdianSource", "hintedOrderId", "canonicalOrderId",
            "mappingDeclaration", "rawPayload", "expectedRecognitionVersion", "writerEpoch", "attemptCount", "runId", "receipt")) {
            assertFalse(value.contains(private), "Public representation/snapshot disclosed private provider/receipt data.")
        }
    }

    data class InboxCheckpoint(val declaration: ByteArray, val declarationSha256: String, val expectedVersion: Long)
    fun retainInbox(client: DynamoDbClient, directory: Path, label: String, hint: AfdianLatestPaidOrderOracle.Hint): InboxCheckpoint {
        val item = read(client, SupporterStoreHttpTestSupport.inboxTable, SupporterPendingKeys.sortKey(hint.key))
        retainItem(directory.resolve("$label-dynamo-inbox.json"), item)
        val raw = checkNotNull(item["rawPayload"]).b().asByteArray()
        assertArrayEquals(hint.callback.toByteArray(UTF_8), raw)
        assertEquals(hint.digest, sha256(raw))
        assertEquals(hint.digest, checkNotNull(item["rawPayloadSha256"]).s())
        val mapping = checkNotNull(item["mappingDeclaration"]).b().asByteArray()
        Files.write(directory.resolve("$label-mapping.json"), mapping, CREATE_NEW)
        assertEquals(sha256(mapping), checkNotNull(item["mappingSha256"]).s())
        return InboxCheckpoint(mapping, sha256(mapping), checkNotNull(item["expectedRecognitionVersion"]).n().toLong())
    }
    fun assertSameDeclaration(expected: InboxCheckpoint, actual: InboxCheckpoint) {
        assertArrayEquals(expected.declaration, actual.declaration, "Mapped declarations are immutable; late recovery must never rebase.")
        assertEquals(expected.declarationSha256, actual.declarationSha256)
        assertEquals(expected.expectedVersion, actual.expectedVersion)
    }

    fun retainCatalog(client: DynamoDbClient, directory: Path, label: String, expectedVersion: Long) {
        val head = read(client, SupporterStoreHttpTestSupport.catalogTable, "head")
        retainItem(directory.resolve("$label-dynamo-head.json"), head)
        assertEquals(expectedVersion.toString(), checkNotNull(head["catalogVersion"]).n())
        val snapshotId = checkNotNull(head["snapshotId"]).s()
        val chunks = checkNotNull(head["chunkCount"]).n().toInt()
        val output = java.io.ByteArrayOutputStream()
        repeat(chunks) { index ->
            val item = read(client, SupporterStoreHttpTestSupport.catalogTable, "snapshot#$snapshotId#${index.toString().padStart(3, '0')}")
            retainItem(directory.resolve("$label-dynamo-chunk-$index.json"), item)
            output.write(checkNotNull(item["data"]).b().asByteArray())
        }
        val bytes = output.toByteArray()
        assertEquals(checkNotNull(head["snapshotSha256"]).s(), sha256(bytes))
        assertEquals(checkNotNull(head["snapshotBytes"]).n().toInt(), bytes.size)
        assertPrivateAbsent(String(bytes, UTF_8))
        Files.write(directory.resolve("$label-stored-snapshot.json"), bytes, CREATE_NEW)
        assertEquals(expectedVersion, json.readTree(bytes).get("recognitions").get(0).get("version").longValue())
    }
    private fun read(client: DynamoDbClient, table: String, sortKey: String): Map<String, AttributeValue> =
        client.getItem { it.tableName(table).consistentRead(true).key(mapOf(
            "pk" to AttributeValue.builder().s(AfdianLatestPaidOrderOracle.namespace).build(),
            "sk" to AttributeValue.builder().s(sortKey).build())) }.item().also { assertFalse(it.isEmpty()) }
    private fun retainItem(path: Path, item: Map<String, AttributeValue>) = write(path, item.mapValues { (_, attribute) ->
        when {
            attribute.s() != null -> mapOf("S" to attribute.s())
            attribute.n() != null -> mapOf("N" to attribute.n())
            attribute.b() != null -> mapOf("B" to Base64.getEncoder().encodeToString(attribute.b().asByteArray()))
            else -> error("Unexpected actual Dynamo attribute kind in exact owned readback.")
        }
    })

    fun assertNaturalExit(value: AfdianDurableHintCliProcess.Result) {
        assertEquals(0, value.exit, value.stdout + value.stderr)
        assertTrue(value.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", value.body.get("authorization").stringValue())
        assertFalse(value.body.get("cloudDurabilityProven").booleanValue())
        assertFalse(value.body.get("paidWorkAuthorized").booleanValue())
        val receipt = json.readTree(Files.readAllBytes(value.artifacts.resolve("process-receipt.json")))
        assertEquals(0, receipt.get("exitCode").intValue())
        assertFalse(receipt.get("forcedStop").booleanValue())
        assertFalse(receipt.get("processAlive").booleanValue())
        assertTrue(receipt.get("pid").longValue() > 0)
    }
    fun retainedResponse(directory: Path, number: Int, target: String): ByteArray {
        assertEquals(target, json.readTree(Files.readAllBytes(directory.resolve("$number-request.json"))).get("target").stringValue())
        val wire = Files.readAllBytes(directory.resolve("$number-response-wire.bin"))
        val split = String(wire, ISO_8859_1).indexOf("\r\n\r\n")
        assertTrue(split > 0)
        val headers = String(wire, 0, split, ISO_8859_1).split("\r\n")
        val body = wire.copyOfRange(split + 4, wire.size)
        assertEquals("HTTP/1.1 200 OK", headers.first())
        assertTrue(headers.contains("Content-Length: ${body.size}"))
        return body
    }
    fun sha256(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    fun write(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
    private fun base(context: ConfigurableApplicationContext): URI =
        URI("http://127.0.0.1:${checkNotNull((context as ServletWebServerApplicationContext).webServer).port}")
    private val noProxy = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
    }
}
