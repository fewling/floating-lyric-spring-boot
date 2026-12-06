package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterPendingDiscovery
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterCatalogFormat
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPendingCursor
import com.floating.lyrics.core.supporters.SupporterPendingCursorCodec
import com.floating.lyrics.core.supporters.SupporterPendingDiscoveryBudget
import com.floating.lyrics.core.supporters.SupporterPendingKeys
import com.floating.lyrics.core.supporters.SupporterPendingLimits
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
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
import tools.jackson.databind.JsonNode

/**
 * Real owned local persistence and SDK results, not mocked DynamoDB responses.
 * Fault controls add only new conditional fixture rows, or advance an injected
 * monotonic supplier after a real Query returns. They do not repair originals.
 */
@Tag("local-dynamodb")
class SupporterPendingDiscoveryFailureHttpTest {
    @Test
    fun `malformed and oversized projected rows reject the entire real page without continuation repair or publication`() {
        withPreparedFixture { database, context, events, audit, prepared ->
            val directory = Files.createDirectory(database.artifacts.resolve("pending-failure-pages"))
            for (platform in SupporterPlatform.entries) {
                // Same real originals pass before the explicitly labelled new
                // row exists. The later failure is not a broken SDK forwarder.
                val controlDirectory = Files.createDirectory(directory.resolve("${platform.wireName}-control"))
                DiscoveryTraceClient(LocalSupporterDynamoClient.connect(database.endpoint), controlDirectory).use { sdk ->
                    val control = DynamoSupporterPendingDiscovery(sdk, settings)
                        .discover(SupporterPendingRequest(platform, 2), SupporterPendingDiscoveryBudget { 0L })
                    assertEquals(listOf(key(platform, 0), key(platform, 2)), control.candidates.map { it.key })
                    assertEquals(2, control.evaluatedCount)
                    assertOneQuery(sdk, platform)
                    write(controlDirectory.resolve("accepted-adapter-page.json"), pageView(control))
                }

                // A new exact owned test key, never an overwrite of an original
                // receipt/run/attempt. Only eventId differs from a copied real
                // RECEIVED row; that makes its projected identity invalid.
                val faultKey = key(platform, 1)
                val faultId = if (platform == SupporterPlatform.AFDIAN) "$privateSentinel-malformed"
                    else "$privateSentinel-" + "\u96ea".repeat(6_000)
                val injected = prepared.originalRows.getValue(key(platform, 0)) + mapOf(
                    "sk" to s(SupporterPendingKeys.sortKey(faultKey)), "eventId" to s(faultId))
                val put = PutItemRequest.builder().tableName(inboxTable).item(injected)
                    .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()
                val putDirectory = Files.createDirectory(directory.resolve("${platform.wireName}-new-test-row"))
                write(putDirectory.resolve("request.json"), mapOf("operation" to "PutItem",
                    "tableName" to put.tableName(), "conditionExpression" to put.conditionExpression(),
                    "item" to attributes(put.item()), "purpose" to "NEW_SCOPED_TEST_ONLY_MALFORMED_ROW"))
                val putResponse = audit.putItem(put)
                write(putDirectory.resolve("response.json"), mapOf("httpStatus" to putResponse.sdkHttpResponse().statusCode(),
                    "actualSdkResponse" to putResponse.toString()))
                val originalFault = exactRow(audit, inboxTable, nativeKey(faultKey), putDirectory.resolve("readback.json"))
                assertEquals(injected, originalFault)

                val rejectedDirectory = Files.createDirectory(directory.resolve("${platform.wireName}-rejected"))
                DiscoveryTraceClient(LocalSupporterDynamoClient.connect(database.endpoint), rejectedDirectory).use { sdk ->
                    var returned: SupporterPendingPage? = null
                    val failure = assertThrows(SupportersUnavailableException::class.java) {
                        returned = DynamoSupporterPendingDiscovery(sdk, settings)
                            .discover(SupporterPendingRequest(platform, 2), SupporterPendingDiscoveryBudget { 0L })
                    }
                    assertNull(returned, "The valid preceding candidate must not escape as a partial page.")
                    assertPrivateInputAbsent(failure.toString())
                    assertOneQuery(sdk, platform)
                    val actual = sdk.responses.single()
                    assertEquals(2, actual.count())
                    assertEquals(2, actual.scannedCount())
                    assertEquals(listOf(SupporterPendingKeys.sortKey(key(platform, 0)),
                        SupporterPendingKeys.sortKey(faultKey)), actual.items().map { it.getValue("sk").s() })
                    assertEquals(faultId, actual.items()[1].getValue("eventId").s(),
                        "The fault must actually be returned by the SDK, not merely written to an unqueried row.")
                    assertEquals(nativeKey(faultKey), actual.lastEvaluatedKey(),
                        "The rejected page really offers a database continuation because a tail row remains.")
                    val rowBytes = encodedAttributes(actual.items()[1]).size
                    if (platform == SupporterPlatform.AFDIAN) {
                        assertTrue(rowBytes <= SupporterPendingLimits.maxProjectedRowEncodedBytes)
                        assertFalse(SupporterPendingKeys.sortKey(faultKey) == SupporterPendingKeys.sortKey(
                            SupporterEventKey(platform, faultId)), "This is the structurally malformed, not oversized, case.")
                    } else assertTrue(rowBytes > SupporterPendingLimits.maxProjectedRowEncodedBytes,
                        "The actual deserialized projected row, not its transport or full stored row, exceeds the cap.")
                    write(rejectedDirectory.resolve("observed-rejection.json"), mapOf(
                        "exceptionType" to failure.javaClass.name, "message" to failure.message,
                        "adapterPageReturned" to (returned != null), "projectedFaultRowEncodedBytes" to rowBytes,
                        "actualLastEvaluatedKey" to attributes(actual.lastEvaluatedKey()),
                        "successfulContinuationEmitted" to false,
                        "qualification" to "Adapter exception after actual SDK Query; CLI scope is captured separately."))
                }

                // Actual child CLI output verifies its failure envelope; the
                // parent-process SDK observer cannot count this child's calls.
                if (platform == SupporterPlatform.AFDIAN) {
                    val unavailable = operator(directory, database.endpoint, "--platform", "afdian", "--max-evaluated-items", "2")
                    assertFailure(unavailable, 4, "SUPPORTER_STORE_UNAVAILABLE")
                    val foreign = SupporterPendingCursorCodec.encode(SupporterPendingCursor(inboxTable,
                        foreignNamespace, platform, foreignNamespace, SupporterPendingKeys.sortKey(key(platform, 0))))
                    val invalid = operator(directory, database.endpoint, "--platform", "afdian",
                        "--max-evaluated-items", "2", "--cursor", foreign)
                    assertFailure(invalid, 64, "INVALID_COMMAND")
                    assertFalse(invalid.stdout.contains(foreign))
                    write(directory.resolve("foreign-cursor-qualification.json"), mapOf("cursor" to foreign,
                        "actualExit" to invalid.exit, "actualOutcome" to invalid.body.get("outcome").stringValue(),
                        "preClientEvidence" to "Pure scope decoder and CLI parse-before-connect source, not physical child SDK instrumentation.",
                        "crossProcessSdkCallCountClaimed" to false))
                }
                assertEquals(originalFault, exactRow(audit, inboxTable, nativeKey(faultKey),
                    putDirectory.resolve("after-discovery-and-cli.json")), "The exact malformed row must remain unmodified.")
                assertPreserved(context, events, audit, prepared, directory.resolve("${platform.wireName}-preserved"))
            }
        }
    }

    @Test
    fun `a completed valid real Query is rejected at the monotonic deadline while the same fixture passes normally`() {
        withPreparedFixture { database, context, events, audit, prepared ->
            val directory = Files.createDirectory(database.artifacts.resolve("pending-failure-late-query"))
            val normalDirectory = Files.createDirectory(directory.resolve("normal-control"))
            val request = SupporterPendingRequest(SupporterPlatform.KOFI, 2)
            val normalResponse = DiscoveryTraceClient(LocalSupporterDynamoClient.connect(database.endpoint), normalDirectory).use { sdk ->
                val normal = DynamoSupporterPendingDiscovery(sdk, settings).discover(request, SupporterPendingDiscoveryBudget { 0L })
                assertEquals(listOf(key(SupporterPlatform.KOFI, 0), key(SupporterPlatform.KOFI, 2)), normal.candidates.map { it.key })
                assertOneQuery(sdk, SupporterPlatform.KOFI)
                write(normalDirectory.resolve("accepted-adapter-page.json"), pageView(normal))
                sdk.responses.single()
            }

            val lateDirectory = Files.createDirectory(directory.resolve("completed-then-deadline"))
            val now = AtomicLong(0L)
            val clockReads = mutableListOf<Long>()
            val budget = SupporterPendingDiscoveryBudget { now.get().also { clockReads.add(it) } }
            DiscoveryTraceClient(LocalSupporterDynamoClient.connect(database.endpoint), lateDirectory,
                afterQuery = { response ->
                    // The decorator already retained the actual Query result.
                    // Only now advance the injected monotonic source. Do not
                    // sleep, withhold/send a fake response or change database data.
                    assertEquals(normalResponse.items(), response.items())
                    assertEquals(normalResponse.lastEvaluatedKey(), response.lastEvaluatedKey())
                    assertEquals(normalResponse.count(), response.count())
                    assertEquals(normalResponse.scannedCount(), response.scannedCount())
                    assertEquals(0L, now.get())
                    now.set(10_000_000_000L)
                    write(lateDirectory.resolve("controlled-clock-boundary.json"), mapOf(
                        "boundary" to "AFTER_REAL_DELEGATE_QUERY_COMPLETED_AND_RESULT_RECORDED_BEFORE_ADAPTER_ACKNOWLEDGEMENT",
                        "injectedMonotonicNanos" to now.get(), "responseChanged" to false,
                        "items" to response.items().map(::attributes), "count" to response.count(),
                        "scannedCount" to response.scannedCount(), "lastEvaluatedKey" to attributes(response.lastEvaluatedKey())))
                }).use { sdk ->
                var returned: SupporterPendingPage? = null
                val failure = assertThrows(SupportersUnavailableException::class.java) {
                    returned = DynamoSupporterPendingDiscovery(sdk, settings).discover(request, budget)
                }
                assertNull(returned, "A real successful Query cannot become a late successful adapter page.")
                assertPrivateInputAbsent(failure.toString())
                assertOneQuery(sdk, SupporterPlatform.KOFI)
                assertTrue(clockReads.dropLast(1).all { it == 0L })
                assertEquals(10_000_000_000L, clockReads.last())
                write(lateDirectory.resolve("observed-rejection.json"), mapOf("exceptionType" to failure.javaClass.name,
                    "message" to failure.message, "adapterPageReturned" to (returned != null),
                    "injectedMonotonicReads" to clockReads.toList(), "physicalSdkOperations" to sdk.operations.toList(),
                    "qualification" to "Controlled operation-relative admission check, not a real ten-second wall timeout or cancellation test."))
            }
            assertPreserved(context, events, audit, prepared, directory.resolve("final-preserved"))
        }
    }

    private data class Prepared(
        val receipts: Map<SupporterEventKey, SupporterEventReceipt>,
        val originalRows: Map<SupporterEventKey, Map<String, AttributeValue>>,
        val publicBody: String,
        val etag: String,
    )

    private fun withPreparedFixture(
        scenario: (LocalDynamoFixture, ConfigurableApplicationContext, DynamoSupporterStore, DynamoDbClient, Prepared) -> Unit,
    ) {
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                events.initializeSynthetic(writerEpoch = 1)
                val receipts = linkedMapOf<SupporterEventKey, SupporterEventReceipt>()
                for (platform in SupporterPlatform.entries) for (offset in listOf(0, 2)) {
                    val eventKey = key(platform, offset)
                    val raw = """{"synthetic":true,"privatePayment":"$privateSentinel-${platform.wireName}-$offset"}"""
                    val event = SyntheticMappedSupporterEvent(eventKey, strictUtf8(raw), recognition(platform, offset), 0)
                    val receipt = events.receive(event)
                    assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                    assertEquals(eventKey, receipt.key)
                    assertEquals(receipt, events.receipt(eventKey))
                    receipts[eventKey] = receipt
                }
                val publishedKey = key(SupporterPlatform.AFDIAN, 3)
                val publishedEvent = SyntheticMappedSupporterEvent(publishedKey,
                    strictUtf8("""{"synthetic":true,"privatePayment":"$privateSentinel-published"}"""), recognition(SupporterPlatform.AFDIAN, 3), 0)
                events.receive(publishedEvent)
                val published = events.publish(publishedKey, expectedWriterEpoch = 1)
                assertEquals(SupporterReceiptState.APPLIED, published.state)
                receipts[publishedKey] = published
                for (platform in SupporterPlatform.entries) {
                    val keys = (0..3).map { SupporterPendingKeys.sortKey(key(platform, it)) }
                    assertEquals(keys.sorted(), keys, "The valid candidate must precede the injected fault and real tail.")
                }
                startApplication(database.endpoint).use { context ->
                    LocalSupporterDynamoClient.connect(database.endpoint).use { audit ->
                        val baselineDirectory = Files.createDirectory(database.artifacts.resolve("pending-failure-baseline"))
                        val originals = receipts.keys.associateWith { eventKey ->
                            exactRow(audit, inboxTable, nativeKey(eventKey), baselineDirectory.resolve(
                                "${eventKey.platform.wireName}-${orderedIds.indexOf(eventKey.eventId)}-original.json"))
                        }
                        val before = publicPage(context)
                        assertEquals(1, json.readTree(before.body()).get("items").size())
                        assertEquals(json.readTree(recognition(SupporterPlatform.AFDIAN, 3)), json.readTree(before.body()).get("items").get(0))
                        assertPublicPrivacy(before.body())
                        write(baselineDirectory.resolve("public-http.json"), mapOf("status" to before.statusCode(),
                            "body" to before.body(), "etag" to before.headers().firstValue("ETag").orElseThrow()))
                        scenario(database, context, events, audit, Prepared(receipts.toMap(), originals,
                            before.body(), before.headers().firstValue("ETag").orElseThrow()))
                    }
                }
            }
        }
    }

    private fun assertPreserved(
        context: ConfigurableApplicationContext, events: DynamoSupporterStore, audit: DynamoDbClient, prepared: Prepared, directory: Path,
    ) {
        Files.createDirectory(directory)
        for ((eventKey, original) in prepared.originalRows) {
            assertEquals(prepared.receipts.getValue(eventKey), events.receipt(eventKey))
            assertEquals(original, exactRow(audit, inboxTable, nativeKey(eventKey), directory.resolve(
                "${eventKey.platform.wireName}-${orderedIds.indexOf(eventKey.eventId)}-original.json")))
            val retryKey = mapOf("pk" to s(namespace), "sk" to s("retry#${eventKey.platform.wireName}#" +
                Base64.getUrlEncoder().withoutPadding().encodeToString(strictUtf8(eventKey.eventId))))
            assertTrue(exactRow(audit, inboxTable, retryKey, directory.resolve(
                "${eventKey.platform.wireName}-${orderedIds.indexOf(eventKey.eventId)}-no-recovery-head.json")).isEmpty(),
                "Discovery cannot create a recovery head for an original event.")
        }
        val after = publicPage(context)
        assertArrayEquals(strictUtf8(prepared.publicBody), strictUtf8(after.body()))
        assertEquals(prepared.etag, after.headers().firstValue("ETag").orElseThrow())
        assertPublicPrivacy(after.body())
        write(directory.resolve("public-http.json"), mapOf("status" to after.statusCode(), "body" to after.body(),
            "etag" to after.headers().firstValue("ETag").orElseThrow(), "originalRowsUnchanged" to true))
    }

    /** Every discovery operation is explicitly forwarded; no fabricated SDK returns. */
    private class DiscoveryTraceClient(
        private val delegate: DynamoDbClient,
        private val directory: Path,
        private val afterQuery: (QueryResponse) -> Unit = {},
    ) : DynamoDbClient by delegate {
        val operations = mutableListOf<String>()
        val queries = mutableListOf<QueryRequest>()
        val responses = mutableListOf<QueryResponse>()

        override fun query(request: QueryRequest): QueryResponse {
            val ordinal = begin("Query", queryView(request))
            queries.add(request)
            val response = delegate.query(request)
            responses.add(response)
            write(directory.resolve("$ordinal-response.json"), queryResultView(response))
            afterQuery(response)
            return response
        }
        override fun query(request: Consumer<QueryRequest.Builder>): QueryResponse =
            query(QueryRequest.builder().apply { request.accept(this) }.build())

        override fun getItem(request: GetItemRequest): GetItemResponse = forward("GetItem", request) { delegate.getItem(request) }
        override fun getItem(request: Consumer<GetItemRequest.Builder>): GetItemResponse =
            getItem(GetItemRequest.builder().apply { request.accept(this) }.build())
        override fun putItem(request: PutItemRequest): PutItemResponse = forward("PutItem", request) { delegate.putItem(request) }
        override fun putItem(request: Consumer<PutItemRequest.Builder>): PutItemResponse =
            putItem(PutItemRequest.builder().apply { request.accept(this) }.build())
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = forward("UpdateItem", request) { delegate.updateItem(request) }
        override fun updateItem(request: Consumer<UpdateItemRequest.Builder>): UpdateItemResponse =
            updateItem(UpdateItemRequest.builder().apply { request.accept(this) }.build())
        override fun deleteItem(request: DeleteItemRequest): DeleteItemResponse = forward("DeleteItem", request) { delegate.deleteItem(request) }
        override fun deleteItem(request: Consumer<DeleteItemRequest.Builder>): DeleteItemResponse =
            deleteItem(DeleteItemRequest.builder().apply { request.accept(this) }.build())
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            forward("TransactGetItems", request) { delegate.transactGetItems(request) }
        override fun transactGetItems(request: Consumer<TransactGetItemsRequest.Builder>): TransactGetItemsResponse =
            transactGetItems(TransactGetItemsRequest.builder().apply { request.accept(this) }.build())
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse =
            forward("TransactWriteItems", request) { delegate.transactWriteItems(request) }
        override fun transactWriteItems(request: Consumer<TransactWriteItemsRequest.Builder>): TransactWriteItemsResponse =
            transactWriteItems(TransactWriteItemsRequest.builder().apply { request.accept(this) }.build())
        override fun scan(request: ScanRequest): ScanResponse = forward("Scan", request) { delegate.scan(request) }
        override fun scan(request: Consumer<ScanRequest.Builder>): ScanResponse =
            scan(ScanRequest.builder().apply { request.accept(this) }.build())
        override fun batchGetItem(request: BatchGetItemRequest): BatchGetItemResponse =
            forward("BatchGetItem", request) { delegate.batchGetItem(request) }
        override fun batchGetItem(request: Consumer<BatchGetItemRequest.Builder>): BatchGetItemResponse =
            batchGetItem(BatchGetItemRequest.builder().apply { request.accept(this) }.build())
        override fun batchWriteItem(request: BatchWriteItemRequest): BatchWriteItemResponse =
            forward("BatchWriteItem", request) { delegate.batchWriteItem(request) }
        override fun batchWriteItem(request: Consumer<BatchWriteItemRequest.Builder>): BatchWriteItemResponse =
            batchWriteItem(BatchWriteItemRequest.builder().apply { request.accept(this) }.build())
        override fun close() = delegate.close()

        private fun begin(operation: String, request: Any): String {
            operations.add(operation)
            val ordinal = operations.size.toString().padStart(3, '0')
            write(directory.resolve("$ordinal-request.json"), mapOf("operation" to operation, "actualRequest" to request))
            return ordinal
        }
        private fun <T> forward(operation: String, request: Any, actual: () -> T): T {
            val ordinal = begin(operation, request.toString())
            val response = actual()
            write(directory.resolve("$ordinal-response.json"), mapOf("actualSdkResponse" to response.toString()))
            return response
        }
    }

    private fun assertOneQuery(sdk: DiscoveryTraceClient, platform: SupporterPlatform) {
        assertEquals(listOf("Query"), sdk.operations,
            "The adapter has no hidden receipt reads, writes, transactions, second Query, batch operation or Scan.")
        assertEquals(1, sdk.responses.size, "The real delegated Query must complete, not only increment a call counter.")
        val query = sdk.queries.single()
        assertEquals(inboxTable, query.tableName())
        assertTrue(query.consistentRead())
        assertTrue(query.scanIndexForward())
        assertEquals(2, query.limit())
        assertNull(query.indexName())
        assertTrue(query.exclusiveStartKey().isEmpty())
        assertEquals("#pk = :namespace AND begins_with(#sk, :prefix)", query.keyConditionExpression())
        val expectedFilter = if (platform == SupporterPlatform.AFDIAN)
            "(#state = :received OR #state = :unverified)" else "#state = :received"
        assertEquals(expectedFilter, query.filterExpression())
        assertEquals(projectedFields, query.expressionAttributeNames().values.toSet())
        assertEquals(projectedFields, query.projectionExpression().split(',').map {
            query.expressionAttributeNames().getValue(it.trim()) }.toSet())
        val expectedValues = mutableMapOf(":namespace" to s(namespace), ":prefix" to s("event#${platform.wireName}#"),
            ":received" to s("RECEIVED"))
        if (platform == SupporterPlatform.AFDIAN) expectedValues[":unverified"] = s("UNVERIFIED")
        assertEquals(expectedValues, query.expressionAttributeValues())
        val configuration = query.overrideConfiguration().orElseThrow()
        assertEquals(5_000_000_000L, configuration.apiCallTimeout().orElseThrow().toNanos())
        assertEquals(4_000_000_000L, configuration.apiCallAttemptTimeout().orElseThrow().toNanos())
        for (row in sdk.responses.single().items()) assertEquals(projectedFields, row.keys)
    }

    private data class OperatorResult(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun operator(directory: Path, endpoint: URI, vararg extra: String): OperatorResult {
        val run = Files.createTempDirectory(directory, "operator-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select explicit owned scratch." })
        require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-discovery-failure-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) { "Root must wire the actual CLI runtime classpath." }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", "discover-pending", "--synthetic-local-only",
            "--endpoint", endpoint.toString(), "--inbox-table", inboxTable, "--catalog-table", catalogTable,
            "--namespace", namespace) + extra
        require((arguments + java.toString() + run.toString()).all { value ->
            value.all { it.code in 32..126 } && '\r' !in value && '\n' !in value
        }) { "ASCII child argv only; exact opaque cursors are not normalized or repaired." }
        val argumentFile = run.resolve("java-arguments.txt")
        Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n", transform = ::javaArgument), UTF_8, CREATE_NEW)
        val stdout = run.resolve("stdout.log")
        val stderr = run.resolve("stderr.log")
        val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) {
            environment["SystemRoot"] = systemRoot
            environment["WINDIR"] = systemRoot
        }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        write(run.resolve("process-command.json"), mapOf("argv" to builder.command(), "expandedArguments" to arguments,
            "cwd" to run.toString(), "argumentFile" to fileReference(argumentFile), "javaExecutable" to fileReference(java),
            "environmentKeysOnly" to environment.keys.sorted(),
            "qualification" to "Real child CLI; parent SDK observer does not measure this process's SDK calls."))
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Owned failure CLI exceeded its watchdog; retained logs: $run")
            assertTrue(Files.size(stdout) <= 65_536 && Files.size(stderr) <= 65_536)
            val output = strictUtf8Text(Files.readAllBytes(stdout))
            val error = strictUtf8Text(Files.readAllBytes(stderr))
            assertTrue(output.endsWith("\n"))
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count())
            for (text in listOf(output, error)) {
                assertPrivateInputAbsent(text)
                assertFalse(text.contains("Exception:"), "The child CLI cannot emit a stack trace or exception detail.")
                for (path in listOf(directory, run, temporary)) assertFalse(text.contains(path.toString()))
            }
            return OperatorResult(process.exitValue(), SupporterCatalogFormat.decodeJson(strictUtf8(output), 65_536), output, error)
        } finally {
            var pidAbsent = false
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "The exact owned failure CLI did not terminate.")
                }
                assertFalse(process.isAlive)
                pidAbsent = ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true)
                assertTrue(pidAbsent)
            } finally {
                val receipt = linkedMapOf<String, Any>("pid" to process.pid(), "startedUtc" to started.toString(),
                    "endedUtc" to Instant.now().toString(), "forcedStop" to forced, "processAlive" to process.isAlive,
                    "pidAbsent" to pidAbsent, "terminationMode" to if (forced) "FORCED_EXACT_OWNED_PROCESS" else "NORMAL_PROCESS_EXIT",
                    "command" to fileReference(run.resolve("process-command.json")), "argumentFile" to fileReference(argumentFile))
                if (!process.isAlive) receipt["exitCode"] = process.exitValue()
                if (Files.isRegularFile(stdout)) receipt["stdout"] = fileReference(stdout)
                if (Files.isRegularFile(stderr)) receipt["stderr"] = fileReference(stderr)
                write(run.resolve("process-receipt.json"), receipt)
            }
            assertFalse(forced, "A successful failure-envelope test still requires ordinary child exit.")
        }
    }

    private fun assertFailure(result: OperatorResult, exit: Int, outcome: String) {
        assertEquals(exit, result.exit, result.stdout + result.stderr)
        assertEquals(setOf("synthetic", "authorization", "cloudDurabilityProven", "paidWorkAuthorized", "outcome"),
            result.body.properties().map { it.key }.toSet(), "No candidates or successful continuation may leak on failure.")
        assertTrue(result.body.get("synthetic").isBoolean && result.body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", result.body.get("authorization").stringValue())
        for (name in listOf("cloudDurabilityProven", "paidWorkAuthorized")) {
            assertTrue(result.body.get(name).isBoolean)
            assertFalse(result.body.get(name).booleanValue())
        }
        assertEquals(outcome, result.body.get("outcome").stringValue())
    }

    private fun assertPrivateInputAbsent(text: String) {
        for (marker in listOf(privateSentinel, "privatePayment", "rawPayload", "mappingDeclaration",
            "recognitionVersion", "catalogVersion", "writerEpoch")) assertFalse(text.contains(marker), "Private data or exception detail leaked.")
    }

    private fun assertPublicPrivacy(text: String) {
        assertPrivateInputAbsent(text)
        for (marker in orderedIds + listOf("eventId", "rawPayloadSha256", "receiptState", "receiptsValidated", "publicationPerformed",
            "continuation", "attemptCount", "attemptId", "runId", "recovery")) assertFalse(text.contains(marker), "Public HTTP exposed store/discovery metadata.")
    }

    companion object {
        private const val privateSentinel = "SYNTHETIC-PENDING-DISCOVERY-FAILURE-PRIVATE"
        private const val foreignNamespace = "syntheticForeign#supporters#v1"
        private val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        private val json = SupporterCatalogFormat.mapper
        private val projectedFields = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayloadSha256", "receiptState")
        private val orderedIds = listOf("pending-failure-a-\u00e9-\u96ea", "pending-failure-b-\u00e9-\u96ea",
            "pending-failure-c-\u00e9-\u96ea", "pending-failure-d-\u00e9-\u96ea").sortedBy {
            SupporterPendingKeys.sortKey(SupporterEventKey(SupporterPlatform.AFDIAN, it)) }

        private fun key(platform: SupporterPlatform, offset: Int): SupporterEventKey = SupporterEventKey(platform, orderedIds[offset])
        private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
        private fun nativeKey(key: SupporterEventKey): Map<String, AttributeValue> =
            mapOf("pk" to s(namespace), "sk" to s(SupporterPendingKeys.sortKey(key)))

        private fun recognition(platform: SupporterPlatform, offset: Int): String = when (platform) {
            SupporterPlatform.AFDIAN -> """{"platform":"afdian","userId":"pending-failure-public-$offset","tier":"Synthetic discovery failure control","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
            SupporterPlatform.KOFI -> """{"platform":"kofi","id":"pending-failure-public-$offset","supportedAt":"2026-11-20T08:09:10Z","displayName":null,"avatarUrl":null}"""
        }

        private fun exactRow(client: DynamoDbClient, table: String, key: Map<String, AttributeValue>, path: Path): Map<String, AttributeValue> {
            val request = GetItemRequest.builder().tableName(table).key(key).consistentRead(true).build()
            val response = client.getItem(request)
            write(path, mapOf("operation" to "GetItem", "tableName" to request.tableName(), "consistentRead" to request.consistentRead(),
                "key" to attributes(request.key()), "item" to attributes(response.item()), "httpStatus" to response.sdkHttpResponse().statusCode()))
            return response.item().toMap()
        }

        private fun queryView(request: QueryRequest): Map<String, Any?> = linkedMapOf(
            "tableName" to request.tableName(), "indexName" to request.indexName(), "consistentRead" to request.consistentRead(),
            "scanIndexForward" to request.scanIndexForward(), "limit" to request.limit(), "keyConditionExpression" to request.keyConditionExpression(),
            "filterExpression" to request.filterExpression(), "projectionExpression" to request.projectionExpression(),
            "expressionAttributeNames" to request.expressionAttributeNames(), "expressionAttributeValues" to attributes(request.expressionAttributeValues()),
            "exclusiveStartKey" to attributes(request.exclusiveStartKey()),
            "apiCallTimeoutNanos" to request.overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow().toNanos(),
            "apiCallAttemptTimeoutNanos" to request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout().orElseThrow().toNanos(),
            "actualSdkRequest" to request.toString())

        private fun queryResultView(response: QueryResponse): Map<String, Any?> = linkedMapOf(
            "httpStatus" to response.sdkHttpResponse().statusCode(), "count" to response.count(), "scannedCount" to response.scannedCount(),
            "items" to response.items().map(::attributes), "lastEvaluatedKey" to attributes(response.lastEvaluatedKey()),
            "actualProjectedRowEncodedBytes" to response.items().map { encodedAttributes(it).size }, "actualSdkResponse" to response.toString())

        private fun pageView(page: SupporterPendingPage): Map<String, Any?> = linkedMapOf("platform" to page.platform.wireName,
            "candidates" to page.candidates.map { mapOf("platform" to it.key.platform.wireName, "eventId" to it.key.eventId,
                "rawPayloadSha256" to it.rawPayloadSha256) }, "evaluatedCount" to page.evaluatedCount, "returnedCount" to page.returnedCount,
            "continuation" to page.continuation, "endOfPass" to page.endOfPass, "queryCount" to page.queryCount,
            "qualification" to "Actual adapter result, not child CLI output or receipt validation.")

        /** Lossless modeled attribute values, including private originals, retained only inside the owned fixture. */
        private fun attributes(item: Map<String, AttributeValue>): Map<String, Any?> = item.toSortedMap().mapValues { (_, value) -> attribute(value) }
        private fun attribute(value: AttributeValue): Any = when {
            value.s() != null -> mapOf("S" to value.s())
            value.n() != null -> mapOf("N" to value.n())
            value.b() != null -> mapOf("B" to Base64.getEncoder().encodeToString(value.b().asByteArray()))
            value.bool() != null -> mapOf("BOOL" to value.bool())
            value.nul() != null -> mapOf("NULL" to value.nul())
            value.hasSs() -> mapOf("SS" to value.ss())
            value.hasNs() -> mapOf("NS" to value.ns())
            value.hasBs() -> mapOf("BS" to value.bs().map { Base64.getEncoder().encodeToString(it.asByteArray()) })
            value.hasM() -> mapOf("M" to attributes(value.m()))
            value.hasL() -> mapOf("L" to value.l().map(::attribute))
            else -> error("Unexpected synthetic attribute type.")
        }
        private fun encodedAttributes(item: Map<String, AttributeValue>): ByteArray = json.writeValueAsBytes(attributes(item))
        private fun write(path: Path, value: Any) {
            Files.write(path, json.writeValueAsBytes(value) + byteArrayOf('\n'.code.toByte()), CREATE_NEW)
        }
        private fun strictUtf8(value: String): ByteArray {
            val buffer = UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value))
            return ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
        private fun strictUtf8Text(bytes: ByteArray): String = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        private fun fileReference(path: Path): Map<String, Any> = mapOf("path" to path.toString(), "bytes" to Files.size(path),
            "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))))
    }
}
