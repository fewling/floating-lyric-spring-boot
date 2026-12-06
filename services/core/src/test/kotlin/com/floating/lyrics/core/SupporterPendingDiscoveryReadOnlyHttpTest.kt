package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterPendingDiscovery
import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPendingCandidate
import com.floating.lyrics.core.supporters.SupporterPendingCursorCodec
import com.floating.lyrics.core.supporters.SupporterPendingDiscoveryBudget
import com.floating.lyrics.core.supporters.SupporterPendingPage
import com.floating.lyrics.core.supporters.SupporterPendingRequest
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.function.Consumer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.QueryResponse
import software.amazon.awssdk.services.dynamodb.model.ScanRequest
import software.amazon.awssdk.services.dynamodb.model.ScanResponse
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse
import tools.jackson.databind.json.JsonMapper

/** Actual SDK method traffic and controlled caller traversal, not AWS billing/snapshot/SLO proof. */
@Tag("local-dynamodb")
class SupporterPendingDiscoveryReadOnlyHttpTest {
    @Test
    fun `both platform filtered pages resume their actual last keys after an ordinary database restart without writes`() {
        val appliedEvents = platforms.map { event(it, "r2-page-${it.wireName}-a-\u00e9-\u96ea", "${it.wireName}-a") }
        val pendingEvents = platforms.map { event(it, "r2-page-${it.wireName}-b-\u00e9-\u96ea", "${it.wireName}-b") }
        for (platform in platforms) assertTrue(encodedKey(appliedEvents.single { it.key.platform == platform }.key) <
            encodedKey(pendingEvents.single { it.key.platform == platform }.key))
        val all = appliedEvents + pendingEvents

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val saved = startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val received = receiveAll(events, all)
                        val applied = appliedEvents.associate { it.key to events.publish(it.key, 1) }
                        assertTrue(applied.values.all { it.state == SupporterReceiptState.APPLIED })
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        for (item in all) assertNull(journal.read(checkNotNull(events.receipt(item.key))))
                        val before = publicPage(context)
                        assertEquals(2, json.readTree(before.body()).get("items").size())
                        ObservedClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { probe ->
                            try {
                                val cursors = mutableMapOf<SupporterPlatform, String>()
                                val lastKeys = mutableMapOf<SupporterPlatform, Map<String, AttributeValue>>()
                                for (platform in platforms) {
                                    val observed = discoverOne(probe, platform, null, emptyMap())
                                    assertEquals(1, observed.page.evaluatedCount)
                                    assertTrue(observed.page.candidates.isEmpty(), "APPLIED must consume the first evaluated slot.")
                                    assertFalse(observed.page.endOfPass)
                                    cursors[platform] = checkNotNull(observed.page.continuation)
                                    lastKeys[platform] = observed.response.lastEvaluatedKey().toMap()
                                }
                                assertOriginalState(events, journal, all, received, applied)
                                assertStable(context, before.body(), before.headers().firstValue("ETag").orElseThrow(), all)
                                RestartSnapshot(received, applied, before.body(), before.headers().firstValue("ETag").orElseThrow(),
                                    cursors.toMap(), lastKeys.toMap())
                            } finally { probe.writeTrace(database.artifacts.resolve("read-only-before-restart.json")) }
                        }
                    }
                }
            }

            // Every context/client above closed. The fixture owns this ordinary
            // stop/reopen of the same dataset; no initialization/table recreation.
            database.stop()
            database.restart()

            startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        ObservedClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { probe ->
                            try {
                                for (platform in platforms) {
                                    val state = PassState(saved.cursors.getValue(platform), saved.lastKeys.getValue(platform))
                                    finishPass(probe, mapOf(platform to state), maxRounds = 3)
                                    val expected = pendingEvents.single { it.key.platform == platform }
                                    assertEquals(listOf(SupporterPendingCandidate(expected.key,
                                        saved.received.getValue(expected.key).rawPayloadSha256)), state.found)
                                }
                                assertOriginalState(events, journal, all, saved.received, saved.applied)
                                assertStable(context, saved.publicBody, saved.etag, all)
                            } finally { probe.writeTrace(database.artifacts.resolve("read-only-after-restart.json")) }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `explicit caller round robin and wrap find a received insertion behind the earlier platform cursor`() {
        val middle = event(SupporterPlatform.AFDIAN, "r2-round-afdian-b-\u00e9", "round-afdian-b")
        val tail = event(SupporterPlatform.AFDIAN, "r2-round-afdian-c-\u00e9", "round-afdian-c")
        val other = event(SupporterPlatform.KOFI, "r2-round-kofi-m-\u96ea", "round-kofi-m")
        val behind = event(SupporterPlatform.AFDIAN, "r2-round-afdian-a-\u00e9", "round-afdian-a")
        assertTrue(encodedKey(behind.key) < encodedKey(middle.key))
        assertTrue(encodedKey(middle.key) < encodedKey(tail.key))
        val initial = listOf(middle, tail, other)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val received = receiveAll(events, initial).toMutableMap()
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val before = publicPage(context)
                        assertEquals(0, json.readTree(before.body()).get("items").size())
                        ObservedClient(LocalSupporterDynamoClient.connect(database.endpoint)).use { probe ->
                            try {
                                val firstPass = platforms.associateWith { PassState() }
                                step(probe, SupporterPlatform.AFDIAN, firstPass.getValue(SupporterPlatform.AFDIAN))
                                step(probe, SupporterPlatform.KOFI, firstPass.getValue(SupporterPlatform.KOFI))
                                assertEquals(listOf(middle.key), firstPass.getValue(SupporterPlatform.AFDIAN).found.map { it.key })
                                assertEquals(listOf(other.key), firstPass.getValue(SupporterPlatform.KOFI).found.map { it.key })
                                assertNotNull(firstPass.getValue(SupporterPlatform.AFDIAN).cursor)
                                assertEquals(listOf("event#afdian#", "event#kofi#"), probe.queries.take(2).map { requestPrefix(it.request) })

                                // Explicit fixture ingress on a separate real client,
                                // not a discovery write or fabricated response.
                                received.putAll(receiveAll(events, listOf(behind)))
                                assertNull(journal.read(received.getValue(behind.key)))
                                finishPass(probe, firstPass, maxRounds = 4)
                                assertEquals(listOf(middle.key, tail.key), firstPass.getValue(SupporterPlatform.AFDIAN).found.map { it.key })
                                assertEquals(listOf(other.key), firstPass.getValue(SupporterPlatform.KOFI).found.map { it.key })
                                assertFalse(firstPass.values.flatMap { it.found }.any { it.key == behind.key },
                                    "ASC continuation does not retrospectively scan behind its actual boundary.")

                                // Only this caller explicitly wraps each completed
                                // platform pass. The production adapter never loops.
                                val wrapped = platforms.associateWith { PassState() }
                                finishPass(probe, wrapped, maxRounds = 5, limit = 10)
                                assertEquals(listOf(behind.key, middle.key, tail.key), wrapped.getValue(SupporterPlatform.AFDIAN).found.map { it.key })
                                assertEquals(listOf(other.key), wrapped.getValue(SupporterPlatform.KOFI).found.map { it.key })
                                assertOriginalState(events, journal, initial + behind, received, emptyMap())
                                assertStable(context, before.body(), before.headers().firstValue("ETag").orElseThrow(), initial + behind)
                            } finally { probe.writeTrace(database.artifacts.resolve("read-only-round-robin.json")) }
                        }
                    }
                }
            }
        }
    }

    private data class RestartSnapshot(
        val received: Map<SupporterEventKey, SupporterEventReceipt>,
        val applied: Map<SupporterEventKey, SupporterEventReceipt>,
        val publicBody: String,
        val etag: String,
        val cursors: Map<SupporterPlatform, String>,
        val lastKeys: Map<SupporterPlatform, Map<String, AttributeValue>>,
    )

    private data class PassState(
        var cursor: String? = null,
        var lastKey: Map<String, AttributeValue> = emptyMap(),
        var ended: Boolean = false,
        val found: MutableList<SupporterPendingCandidate> = mutableListOf(),
        val seen: MutableSet<String> = mutableSetOf(),
    )

    private data class ObservedPage(val page: SupporterPendingPage, val response: QueryResponse)

    private fun finishPass(probe: ObservedClient, states: Map<SupporterPlatform, PassState>, maxRounds: Int, limit: Int = 1) {
        for (round in 1..maxRounds) {
            for (platform in platforms) states[platform]?.takeUnless { it.ended }?.let { step(probe, platform, it, limit) }
            if (states.values.all { it.ended }) break
        }
        assertTrue(states.values.all { it.ended }, "The stable finite fixture must end, including any final empty page.")
    }

    private fun step(probe: ObservedClient, platform: SupporterPlatform, state: PassState, limit: Int = 1) {
        check(!state.ended)
        state.cursor?.let { assertTrue(state.seen.add(it), "Each resumed page must advance its actual cursor.") }
        val observed = discoverOne(probe, platform, state.cursor, state.lastKey, limit)
        state.found.addAll(observed.page.candidates)
        state.cursor = observed.page.continuation
        state.lastKey = observed.response.lastEvaluatedKey().toMap()
        state.ended = observed.page.endOfPass
    }

    private fun discoverOne(
        probe: ObservedClient,
        platform: SupporterPlatform,
        cursor: String?,
        expectedStartKey: Map<String, AttributeValue>,
        limit: Int = 1,
    ): ObservedPage {
        val beforeCalls = probe.calls.size
        val beforeQueries = probe.queries.size
        val request = SupporterPendingRequest(platform, limit,
            SupporterPendingCursorCodec.decode(cursor, inboxTable, namespace, platform))
        val page = DynamoSupporterPendingDiscovery(probe, settings).discover(request, SupporterPendingDiscoveryBudget())
        assertEquals(listOf("Query"), probe.calls.drop(beforeCalls), "Discovery may perform one Query and no covered hidden SDK operation.")
        assertEquals(beforeQueries + 1, probe.queries.size)
        val observed = probe.queries.last()
        val actual = observed.request
        val response = observed.response
        assertEquals(inboxTable, actual.tableName())
        assertNull(actual.indexName())
        assertTrue(actual.consistentRead() == true)
        assertTrue(actual.scanIndexForward() == true)
        val actualLimit = checkNotNull(actual.limit())
        assertEquals(limit, actualLimit)
        assertTrue(actualLimit in 1..10)
        assertEquals(expectedStartKey, actual.exclusiveStartKey(), "Resume must use the previous actual response key, not a guessed last match.")
        val names = actual.expressionAttributeNames()
        val projection = resolved(checkNotNull(actual.projectionExpression()), names).split(',').map { it.trim() }
        assertEquals(projectedFields, projection.toSet())
        assertEquals(projectedFields.size, projection.size)
        val key = keyCondition.matchEntire(resolved(checkNotNull(actual.keyConditionExpression()), names))
        assertNotNull(key)
        assertEquals(namespace, actual.expressionAttributeValues().getValue(checkNotNull(key).groupValues[1]).s())
        assertEquals("event#${platform.wireName}#", requestPrefix(actual))
        val expectedFilter = if (platform == SupporterPlatform.AFDIAN) afdianStateFilter else stateFilter
        val filter = expectedFilter.matchEntire(resolved(checkNotNull(actual.filterExpression()), names))
        assertNotNull(filter, "Only AFDIAN may include the authenticated UNVERIFIED state.")
        val stateTokens = checkNotNull(filter).groupValues.drop(1)
        val expectedStates = if (platform == SupporterPlatform.AFDIAN) listOf("RECEIVED", "UNVERIFIED") else listOf("RECEIVED")
        assertEquals(expectedStates, stateTokens.map { actual.expressionAttributeValues().getValue(it).s() })
        val keyTokens = checkNotNull(key).groupValues.drop(1)
        assertEquals(keyTokens.toSet() + stateTokens, actual.expressionAttributeValues().keys,
            "The platform-scoped query must bind exactly its namespace, prefix and permitted states.")
        val override = actual.overrideConfiguration().orElseThrow()
        val api = override.apiCallTimeout().orElseThrow()
        val attempt = override.apiCallAttemptTimeout().orElseThrow()
        assertTrue(api > Duration.ZERO && api <= Duration.ofSeconds(5))
        assertTrue(attempt > Duration.ZERO && attempt <= api && attempt <= Duration.ofSeconds(4))
        assertEquals(1, page.queryCount)
        assertEquals(response.scannedCount().toLong(), page.evaluatedCount.toLong())
        assertTrue(page.evaluatedCount in 0..limit)
        assertEquals(response.count().toLong(), page.returnedCount.toLong())
        assertEquals(response.items().size, page.returnedCount)
        assertEquals(platform, page.platform)
        for ((index, item) in response.items().withIndex()) {
            assertEquals(projectedFields, item.keys)
            assertEquals(platform.wireName, item.getValue("platform").s())
            assertEquals("RECEIVED", item.getValue("receiptState").s())
            assertEquals(item.getValue("eventId").s(), page.candidates[index].key.eventId)
            assertEquals(item.getValue("rawPayloadSha256").s(), page.candidates[index].rawPayloadSha256)
        }
        if (response.lastEvaluatedKey().isEmpty()) {
            assertNull(page.continuation)
            assertTrue(page.endOfPass)
        } else {
            val decoded = checkNotNull(SupporterPendingCursorCodec.decode(page.continuation, inboxTable, namespace, platform))
            assertEquals(response.lastEvaluatedKey(), mapOf("pk" to attribute(decoded.partitionKey), "sk" to attribute(decoded.sortKey)))
            assertFalse(page.endOfPass)
        }
        return ObservedPage(page, response)
    }

    private fun receiveAll(events: SharedSupporterStore, input: List<SyntheticMappedSupporterEvent>): Map<SupporterEventKey, SupporterEventReceipt> =
        input.associate { event ->
            val received = events.receive(event)
            assertEquals(SupporterReceiptState.RECEIVED, received.state)
            assertEquals(sha(event.rawPayloadBytes()), received.rawPayloadSha256)
            event.key to received
        }

    private fun assertOriginalState(
        events: SharedSupporterStore,
        journal: DynamoSupporterRecoveryJournal,
        input: List<SyntheticMappedSupporterEvent>,
        received: Map<SupporterEventKey, SupporterEventReceipt>,
        applied: Map<SupporterEventKey, SupporterEventReceipt>,
    ) {
        for (event in input) {
            val current = checkNotNull(events.receipt(event.key))
            assertEquals(applied[event.key] ?: received.getValue(event.key), current)
            assertEquals(received.getValue(event.key), events.receive(event))
            assertNull(journal.read(current), "Read-only discovery must not create recovery metadata.")
        }
    }

    private fun assertStable(context: ConfigurableApplicationContext, body: String, etag: String, input: List<SyntheticMappedSupporterEvent>) {
        val after = publicPage(context)
        assertEquals(body, after.body())
        assertEquals(etag, after.headers().firstValue("ETag").orElseThrow())
        for (event in input) {
            assertFalse(after.body().contains(event.key.eventId))
            assertFalse(after.body().contains(sha(event.rawPayloadBytes())))
        }
        for (private in listOf("read-only-private", "privatePayment", "rawPayload", "mappingDeclaration", "continuation", "receiptsValidated")) {
            assertFalse(after.body().contains(private))
        }
    }

    private fun event(platform: SupporterPlatform, id: String, label: String): SyntheticMappedSupporterEvent {
        val recognition = when (platform) {
            SupporterPlatform.AFDIAN -> """{"platform":"afdian","userId":"r2-recognition-$label","tier":"Synthetic discovery supporter","rank":30,"supporterSince":"2024-01-02T03:04:05Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
            SupporterPlatform.KOFI -> """{"platform":"kofi","id":"r2-recognition-$label","supportedAt":"2026-11-20T08:09:10Z","displayName":null,"avatarUrl":null}"""
        }
        return SyntheticMappedSupporterEvent(SupporterEventKey(platform, id),
            """{"synthetic":true,"event":"$id","privatePayment":"read-only-private-$label"}""".toByteArray(UTF_8), recognition, 0)
    }

    private data class ActualQuery(val request: QueryRequest, val response: QueryResponse)

    /** All captured responses are returned unchanged by the real delegate. */
    private class ObservedClient(private val delegate: DynamoDbClient) : DynamoDbClient by delegate {
        val calls = mutableListOf<String>()
        val queries = mutableListOf<ActualQuery>()
        override fun query(request: QueryRequest): QueryResponse {
            calls.add("Query")
            val response = delegate.query(request)
            queries.add(ActualQuery(request, response))
            return response
        }
        override fun getItem(request: GetItemRequest): GetItemResponse { calls.add("GetItem"); return delegate.getItem(request) }
        override fun putItem(request: PutItemRequest): PutItemResponse { calls.add("PutItem"); return delegate.putItem(request) }
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse { calls.add("UpdateItem"); return delegate.updateItem(request) }
        override fun deleteItem(request: DeleteItemRequest): DeleteItemResponse { calls.add("DeleteItem"); return delegate.deleteItem(request) }
        override fun scan(request: ScanRequest): ScanResponse { calls.add("Scan"); return delegate.scan(request) }
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse { calls.add("TransactGetItems"); return delegate.transactGetItems(request) }
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse { calls.add("TransactWriteItems"); return delegate.transactWriteItems(request) }
        override fun batchGetItem(request: BatchGetItemRequest): BatchGetItemResponse { calls.add("BatchGetItem"); return delegate.batchGetItem(request) }
        override fun batchWriteItem(request: BatchWriteItemRequest): BatchWriteItemResponse { calls.add("BatchWriteItem"); return delegate.batchWriteItem(request) }
        // Java default Consumer overloads explicitly route through our counted
        // request overloads instead of Kotlin delegation bypassing the observer.
        override fun query(builder: Consumer<QueryRequest.Builder>): QueryResponse = query(QueryRequest.builder().also { builder.accept(it) }.build())
        override fun getItem(builder: Consumer<GetItemRequest.Builder>): GetItemResponse = getItem(GetItemRequest.builder().also { builder.accept(it) }.build())
        override fun putItem(builder: Consumer<PutItemRequest.Builder>): PutItemResponse = putItem(PutItemRequest.builder().also { builder.accept(it) }.build())
        override fun updateItem(builder: Consumer<UpdateItemRequest.Builder>): UpdateItemResponse = updateItem(UpdateItemRequest.builder().also { builder.accept(it) }.build())
        override fun deleteItem(builder: Consumer<DeleteItemRequest.Builder>): DeleteItemResponse = deleteItem(DeleteItemRequest.builder().also { builder.accept(it) }.build())
        override fun scan(builder: Consumer<ScanRequest.Builder>): ScanResponse = scan(ScanRequest.builder().also { builder.accept(it) }.build())
        override fun transactGetItems(builder: Consumer<TransactGetItemsRequest.Builder>): TransactGetItemsResponse = transactGetItems(TransactGetItemsRequest.builder().also { builder.accept(it) }.build())
        override fun transactWriteItems(builder: Consumer<TransactWriteItemsRequest.Builder>): TransactWriteItemsResponse = transactWriteItems(TransactWriteItemsRequest.builder().also { builder.accept(it) }.build())
        override fun batchGetItem(builder: Consumer<BatchGetItemRequest.Builder>): BatchGetItemResponse = batchGetItem(BatchGetItemRequest.builder().also { builder.accept(it) }.build())
        override fun batchWriteItem(builder: Consumer<BatchWriteItemRequest.Builder>): BatchWriteItemResponse = batchWriteItem(BatchWriteItemRequest.builder().also { builder.accept(it) }.build())
        override fun close() = delegate.close()

        fun writeTrace(path: Path) {
            val evidence = linkedMapOf("verificationTier" to "Actual SDK method forwarding, not packets/RCUs/AWS parity",
                "calls" to calls.toList(), "queries" to queries.map { observed ->
                    val request = observed.request
                    val config = request.overrideConfiguration().orElseThrow()
                    linkedMapOf("table" to request.tableName(), "index" to request.indexName(),
                        "consistentRead" to request.consistentRead(), "scanIndexForward" to request.scanIndexForward(), "limit" to request.limit(),
                        "keyCondition" to request.keyConditionExpression(), "filter" to request.filterExpression(), "projection" to request.projectionExpression(),
                        "names" to request.expressionAttributeNames(), "values" to strings(request.expressionAttributeValues()),
                        "exclusiveStartKey" to strings(request.exclusiveStartKey()), "lastEvaluatedKey" to strings(observed.response.lastEvaluatedKey()),
                        "apiTimeoutNanos" to config.apiCallTimeout().orElseThrow().toNanos(),
                        "attemptTimeoutNanos" to config.apiCallAttemptTimeout().orElseThrow().toNanos(),
                        "count" to observed.response.count(), "scannedCount" to observed.response.scannedCount(),
                        "items" to observed.response.items().map { strings(it) })
                })
            Files.writeString(path, json.writeValueAsString(evidence) + "\n", UTF_8, CREATE_NEW)
        }
    }

    companion object {
        private val platforms = listOf(SupporterPlatform.AFDIAN, SupporterPlatform.KOFI)
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val json = JsonMapper.builder().build()
        private val projectedFields = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayloadSha256", "receiptState")
        private val keyCondition = Regex("^pk\\s*=\\s*(:[A-Za-z0-9_]+)\\s+AND\\s+begins_with\\(sk,\\s*(:[A-Za-z0-9_]+)\\)$")
        private val stateFilter = Regex("^receiptState\\s*=\\s*(:[A-Za-z0-9_]+)$")
        private val afdianStateFilter = Regex("^\\(receiptState\\s*=\\s*(:[A-Za-z0-9_]+)\\s+OR\\s+receiptState\\s*=\\s*(:[A-Za-z0-9_]+)\\)$")
        private fun resolved(expression: String, names: Map<String, String>): String =
            Regex("#[A-Za-z0-9_]+").replace(expression) { names.getValue(it.value) }.trim()
        private fun requestPrefix(request: QueryRequest): String {
            val condition = checkNotNull(keyCondition.matchEntire(resolved(checkNotNull(request.keyConditionExpression()), request.expressionAttributeNames())))
            return request.expressionAttributeValues().getValue(condition.groupValues[2]).s()
        }
        private fun strings(attributes: Map<String, AttributeValue>): Map<String, String?> = attributes.mapValues { it.value.s() }
        private fun attribute(value: String): AttributeValue = AttributeValue.builder().s(value).build()
        private fun encodedKey(key: SupporterEventKey): String = "event#${key.platform.wireName}#" + Base64.getUrlEncoder().withoutPadding().encodeToString(key.eventId.toByteArray(UTF_8))
        private fun sha(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
