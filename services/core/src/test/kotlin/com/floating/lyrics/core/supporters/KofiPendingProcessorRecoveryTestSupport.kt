package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Real local-only plumbing for these two scenarios; no fake SDK/HTTP/store response. */
internal object KofiPendingProcessorRecoveryTestSupport {
    val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    val started: Instant = Instant.parse("2026-12-04T06:00:00Z")
    val request = SupporterPendingRequest(SupporterPlatform.KOFI, maxEvaluatedItems = 1)
    private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
    private const val token = "synthetic-only-kofi-processing-recovery-337-token"

    data class Delivery(val key: SupporterEventKey, val payload: String, val digest: String, val publicItems: String)

    val backoff = Delivery(
        SupporterEventKey(SupporterPlatform.KOFI, "processor-backoff-transaction-337"),
        """{"verification_token":"synthetic-only-kofi-processing-recovery-337-token","message_id":"processor-backoff-message-337","timestamp":"2026-11-20T09:41:00Z","type":"Donation","is_public":true,"from_name":"  Backoff Ko-fi Supporter  ","message":"processor-private-message","amount":"337.02","currency":"HKD","email":"processor-private@example.invalid","is_subscription_payment":false,"is_first_subscription_payment":false,"kofi_transaction_id":"processor-backoff-transaction-337"}""",
        "1189f7fe6545b982b9f89148e98133282ffe72a4a513bc5e210c5984455eab2b",
        """[{"platform":"kofi","id":"processor-backoff-transaction-337","supportedAt":"2026-11-20T09:41:00Z","displayName":"Backoff Ko-fi Supporter","avatarUrl":null}]""",
    )
    val exhaustion = Delivery(
        SupporterEventKey(SupporterPlatform.KOFI, "processor-exhaustion-transaction-337"),
        """{"verification_token":"synthetic-only-kofi-processing-recovery-337-token","message_id":"processor-exhaustion-message-337","timestamp":"2026-11-20T09:41:00Z","type":"Donation","is_public":true,"from_name":"  Quarantine Ko-fi Supporter  ","message":"processor-private-message","amount":"337.02","currency":"HKD","email":"processor-private@example.invalid","is_subscription_payment":false,"is_first_subscription_payment":false,"kofi_transaction_id":"processor-exhaustion-transaction-337"}""",
        "dcab880082deba6b410363654cd32c7aa0939d1dd2a6bfdb7da7a9a6ff73abd3",
        """[{"platform":"kofi","id":"processor-exhaustion-transaction-337","supportedAt":"2026-11-20T09:41:00Z","displayName":"Quarantine Ko-fi Supporter","avatarUrl":null}]""",
    )

    fun startApplication(endpoint: URI): ConfigurableApplicationContext =
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1",
            "--spring.profiles.active=local-supporter-store",
            "--local.supporters-store.endpoint=$endpoint",
            "--local.supporters-store.inbox-table=$inboxTable",
            "--local.supporters-store.catalog-table=$catalogTable",
            "--local.supporters-store.namespace=$namespace",
            "--local.supporters-kofi.enabled=true", "--local.supporters-kofi.verification-token=$token",
        )

    fun accept(context: ConfigurableApplicationContext, delivery: Delivery): SupporterEventReceipt {
        val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val post = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/internal/local/supporters/kofi"))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString("data=" + URLEncoder.encode(delivery.payload, UTF_8), UTF_8)).build()
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
            val response = client.send(post, HttpResponse.BodyHandlers.ofString(UTF_8))
            assertEquals(200, response.statusCode(), "Actual form admission is a prerequisite, never an injected response.")
            assertEquals("", response.body(), "Receipt acknowledgement must not echo private input.")
        }
        return checkNotNull(context.getBean(SharedSupporterStore::class.java).receipt(delivery.key)).also {
            assertEquals(delivery.key, it.key)
            assertEquals(delivery.digest, it.rawPayloadSha256)
        }
    }

    class Clients(
        val events: DynamoSupporterStore,
        val journal: DynamoSupporterRecoveryJournal,
        private val discovery: DynamoSupporterPendingDiscovery,
    ) {
        /** Fixed scheduling clock only, not elapsed native-time or network evidence. */
        fun processor(at: Instant) = KofiPendingProcessor(discovery, events,
            SupporterRecoveryCoordinator(events, journal, Clock.fixed(at, ZoneOffset.UTC)))
    }

    /** Every actual SDK owner closes before callers stop/restart their fixture. */
    fun <T> withClients(
        endpoint: URI,
        traffic: PublicationTraffic,
        admissionAckLoss: AdmissionAckLoss? = null,
        operation: (Clients) -> T,
    ): T = LocalSupporterDynamoClient.connect(endpoint).use { discoveryClient ->
        val journalDelegate = LocalSupporterDynamoClient.connect(endpoint)
        val journalClient = if (admissionAckLoss == null) journalDelegate else
            FaultBoundaryClient(journalDelegate, admissionAckLoss = admissionAckLoss)
        journalClient.use {
            val effectClient = FaultBoundaryClient(LocalSupporterDynamoClient.connect(endpoint), traffic = traffic)
            DynamoSupporterStore(effectClient, settings).use { events ->
                operation(Clients(events, DynamoSupporterRecoveryJournal(journalClient, settings),
                    DynamoSupporterPendingDiscovery(discoveryClient, settings)))
            }
        }
    }

    class PublicationTraffic {
        val constructed = mutableListOf<TransactWriteItemsRequest>()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
        internal val withholdNext = AtomicBoolean()
        fun withholdNextEffect() = check(withholdNext.compareAndSet(false, true)) { "Prior test fault was not consumed." }
    }

    class AdmissionAckLoss {
        internal val armed = AtomicBoolean(true)
        val actualCommittedAdmissions = AtomicInteger()
        val acknowledgementsDiscarded = AtomicInteger()
    }

    /**
     * Two explicit SDK fault roles on separate clients. An effect fault throws
     * BEFORE delegate; the third-admission ACK fault throws AFTER real delegate.
     * The latter never means rollback. All other operations/responses stay real.
     */
    private class FaultBoundaryClient(
        private val delegate: DynamoDbClient,
        private val traffic: PublicationTraffic? = null,
        private val admissionAckLoss: AdmissionAckLoss? = null,
    ) : DynamoDbClient by delegate {
        // Java SDK default operations need explicit forwarding; Kotlin `by`
        // alone would create a setup failure, not exercise the real adapter.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)
        override fun close() = delegate.close()

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val effect = traffic != null && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                val observed = checkNotNull(traffic)
                observed.constructed.add(request)
                if (observed.withholdNext.compareAndSet(true, false)) {
                    observed.withheld.incrementAndGet()
                    throw SdkClientException.create("Synthetic test: catalog effect withheld before SDK send.")
                }
                observed.forwarded.incrementAndGet()
            }
            val thirdAdmission = admissionAckLoss?.armed?.get() == true && request.transactItems().any { action ->
                action.put()?.let { put -> put.tableName() == inboxTable &&
                    put.item()["state"]?.s() == "RUNNING" && put.item()["attemptCount"]?.n() == "3" } == true
            }
            val response = delegate.transactWriteItems(request)
            if (effect) checkNotNull(traffic).completed.incrementAndGet()
            val lostAck = admissionAckLoss
            if (thirdAdmission && lostAck != null && lostAck.armed.compareAndSet(true, false)) {
                lostAck.actualCommittedAdmissions.incrementAndGet()
                lostAck.acknowledgementsDiscarded.incrementAndGet()
                throw SdkClientException.create("Synthetic test: actual third admission acknowledgement discarded after SDK return.")
            }
            return response
        }
    }

    fun assertPublicPrivacy(text: String) {
        for (private in listOf(token, "processor-private-message", "processor-private@example.invalid", "337.02", "HKD",
            "processor-backoff-message-337", "processor-exhaustion-message-337", "verification_token", "message_id",
            "\"amount\"", "\"currency\"", "\"email\"", "rawPayload", "mappingDeclaration", "recognitionJson",
            "\"eventId\"", "\"receipt\"", "\"recovery\"", "attemptCount", "recognitionVersion", "catalogVersion",
            "writerEpoch", "attemptId", "runId")) {
            assertFalse(text.contains(private), "Actual public HTTP leaked private ingress/recovery metadata.")
        }
    }
}
