package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.config.DynamoLocalRuntimeConfigActivation
import com.floating.lyrics.core.config.LocalRuntimeConfigActivationPort
import com.floating.lyrics.core.config.LocalRuntimeConfigActivationResult
import com.floating.lyrics.core.config.LocalRuntimeConfigDeclaration
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.Artifact
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertNotModified
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertPolicy
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertUnavailable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import tools.jackson.databind.json.JsonMapper

/** Typed-port real-SDK scheduling test, not fresh formal-wrapper/CLI or cloud contention proof. */
@Tag("local-dynamodb")
class RuntimeConfigActivationCasHttpTest {
    @Test
    fun `real absent and existing pointer conditional losers cannot bypass configuration generation guards`() {
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifactFiles = listOf(Artifact.A, Artifact.B).map { artifact ->
            val raw = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${artifact.resource}"))
                .use { it.readAllBytes() }
            assertEquals(artifact.sha256, sha256(raw))
            serving.resolve("${artifact.sha256}.json").also { Files.write(it, raw, CREATE_NEW) }
        }
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // DDL/supporter initialization are not config releases.
            val evidence = Files.createDirectory(database.artifacts.resolve("cas")).toRealPath()
            fun declare(label: String, artifact: Artifact, operation: String, expected: Long): Release {
                val file = work.resolve("$label.json")
                saveJson(file, linkedMapOf(
                    "formatVersion" to 1, "endpoint" to database.endpoint.toString(), "table" to catalogTable,
                    "namespace" to configNamespace, "operationId" to operation, "expectedGeneration" to expected,
                    "artifactDirectory" to serving.toString(), "artifactSha256" to artifact.sha256,
                    "schemaSha256" to schemaSha256, "sourceCommit" to artifact.sourceCommit,
                    "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
                ))
                val declaration = LocalRuntimeConfigDeclaration.read(file.toString())
                declaration.verifyArtifact()
                return Release(artifact, declaration, file)
            }
            // All declarations, including the unused stale intent, are frozen before either racer runs.
            val a = declare("a", Artifact.A, "cas-a-01", 0)
            val b = declare("b", Artifact.B, "cas-b-01", 0)
            val nextB = declare("n", Artifact.B, "cas-switch-b-01", 1)
            val competingA = declare("c", Artifact.A, "cas-competing-a-01", 1)
            val rollbackA = declare("r", Artifact.A, "cas-rollback-a-01", 2)
            val staleA = declare("s", Artifact.A, "cas-stale-a-01", 0)
            val reusedId = declare("u", Artifact.B, a.id, 0)
            val histories = listOf(a, b, nextB, competingA, rollbackA, staleA)
            val immutable = (artifactFiles + (histories + reusedId).map { it.file })
                .associateWith { Files.readAllBytes(it) }
            saveJson(evidence.resolve("inputs-before.json"), mapOf(
                "files" to immutable.keys.map(::fileRef),
                "tier" to "TYPED_PORT_REAL_SDK_WITH_PREVERIFIED_FIXTURES_NOT_FRESH_FORMAL_CLI",
            ))
            LocalSupporterDynamoClient.connect(database.endpoint).use { observer ->
                val keys = linkedMapOf("active" to "active") + histories.associate { it.id to "activation#${it.id}" }
                fun observe(label: String): Map<String, GetItemResponse> = keys.mapValues { (name, sortKey) ->
                    val request = GetItemRequest.builder().tableName(catalogTable)
                        .key(mapOf("pk" to string(configNamespace), "sk" to string(sortKey))).consistentRead(true).build()
                    val response = observer.getItem(request)
                    saveSdk(evidence.resolve("$label-$name.txt"), response)
                    saveJson(evidence.resolve("$label-$name.json"), mapOf(
                        "request" to request.toString(), "status" to response.sdkHttpResponse().statusCode(),
                        "actualSdkResponse" to fileRef(evidence.resolve("$label-$name.txt")),
                    ))
                    response
                }
                val before = observe("0")
                before.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()); assertTrue(it.item().isEmpty()) }
                SpringApplicationBuilder(CoreApplication::class.java).run(
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                    "--local.supporters-store.endpoint=${database.endpoint}",
                    "--local.supporters-store.inbox-table=$inboxTable", "--local.supporters-store.catalog-table=$catalogTable",
                    "--local.supporters-store.namespace=$namespace", "--local.runtime-config-store.endpoint=${database.endpoint}",
                    "--local.runtime-config-store.table=$catalogTable", "--local.runtime-config-store.namespace=$configNamespace",
                    "--local.runtime-config-store.artifact-directory=$serving", "--local.runtime-config-store.schema-sha256=$schemaSha256",
                ).use { context ->
                    context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                    val server = context as ServletWebServerApplicationContext
                    val port = checkNotNull(server.webServer).port
                    val pid = ProcessHandle.current().pid()
                    val endpoint = URI("http://127.0.0.1:$port/v1/config")
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { http ->
                        fun read(label: String, uri: URI = endpoint, condition: String? = null): HttpResponse<ByteArray> {
                            val started = Instant.now().toString()
                            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                            if (condition != null) request.header("If-None-Match", condition)
                            val response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                            val body = evidence.resolve("$label-body.bin")
                            Files.write(body, response.body(), CREATE_NEW)
                            saveJson(evidence.resolve("$label-http.json"), mapOf(
                                "url" to uri.toString(), "requestIfNoneMatch" to condition, "status" to response.statusCode(),
                                "headers" to response.headers().map(), "actualBody" to fileRef(body),
                                "startedUtc" to started, "endedUtc" to Instant.now().toString(),
                                "pid" to ProcessHandle.current().pid(), "port" to checkNotNull(server.webServer).port, "contextId" to context.id,
                            ))
                            assertTrue(context.isActive)
                            assertEquals(pid, ProcessHandle.current().pid())
                            assertEquals(port, checkNotNull(server.webServer).port)
                            return response
                        }
                        fun checkpoint(label: String): Checkpoint = Checkpoint(observe(label), read(label))
                        fun checkState(point: Checkpoint, current: Release, recorded: List<Release>): String {
                            point.state.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
                            assertEquals(activeItem(current), point.state.getValue("active").item())
                            for (release in histories) assertEquals(
                                if (release in recorded) historyItem(release) else emptyMap<String, AttributeValue>(),
                                point.state.getValue(release.id).item(),
                            )
                            val validator = assertPolicy(point.http, current.artifact)
                            val body = String(point.http.body(), Charsets.UTF_8)
                            for (privateValue in listOf(configNamespace, schemaSha256, schemaCommit, Artifact.A.sha256,
                                Artifact.B.sha256, Artifact.A.sourceCommit, Artifact.B.sourceCommit,
                                "operationId", "expectedGeneration", "artifactSha256", "sourceCommit", "schemaCommit")) {
                                assertFalse(body.contains(privateValue), "Private activation metadata reached public HTTP.")
                            }
                            return validator
                        }
                        val supporters = read("supporters", URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                        assertEquals(200, supporters.statusCode())
                        assertEquals(0, json.readTree(supporters.body()).get("items").size())
                        assertUnavailable(read("0"))

                        // Both conditional branches must reject a caller holding an unchanged completed read.
                        fun race(label: String, winning: Release, losing: Release,
                                 expectedPointer: Map<String, AttributeValue>, recorded: List<Release>): Checkpoint {
                            assertEquals(winning.declaration.expectedGeneration, losing.declaration.expectedGeneration)
                            val directory = Files.createDirectory(evidence.resolve(label))
                            // Finish fallible evidence setup before acquiring either SDK client.
                            val traceADirectory = Files.createDirectory(directory.resolve("a"))
                            val traceBDirectory = Files.createDirectory(directory.resolve("b"))
                            val ready = CountDownLatch(2)
                            val gateA = ReadGate(ready)
                            val gateB = ReadGate(ready)
                            val traceA = RecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), traceADirectory, gateA)
                            val first = DynamoLocalRuntimeConfigActivation(traceA).use { actorA ->
                                // A is already owned if constructing B fails.
                                val traceB = RecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), traceBDirectory, gateB)
                                val result = DynamoLocalRuntimeConfigActivation(traceB).use { actorB ->
                                    val executor = Executors.newFixedThreadPool(2) { task ->
                                        Thread(task, "config-cas-owned").apply { isDaemon = true }
                                    }
                                    var futureA: Future<LocalRuntimeConfigActivationResult>? = null
                                    var futureB: Future<LocalRuntimeConfigActivationResult>? = null
                                    var primaryFailure: Throwable? = null
                                    try {
                                        futureA = executor.submit(Callable { activate(actorA, winning, directory.resolve("a-result.json")) })
                                        futureB = executor.submit(Callable { activate(actorB, losing, directory.resolve("b-result.json")) })
                                        val bothReady = ready.await(15, SECONDS)
                                        saveJson(directory.resolve("race-ready.json"), mapOf(
                                            "bothReady" to bothReady, "a" to gateA.snapshot(), "b" to gateB.snapshot(),
                                            "expectedGeneration" to winning.declaration.expectedGeneration,
                                            "expectedPointer" to expectedPointer.toString(),
                                        ))
                                        assertTrue(bothReady, "Both real completed active reads must precede either release.")
                                        for (gate in listOf(gateA, gateB)) {
                                            val captured = checkNotNull(gate.completed.get())
                                            assertTrue(captured.request.consistentRead())
                                            assertEquals(200, captured.response.sdkHttpResponse().statusCode())
                                            assertEquals(expectedPointer, captured.response.item(),
                                                "Both callers must hold the same real completed pre-race pointer.")
                                        }
                                        assertEquals(0, traceA.transactions.get())
                                        assertEquals(0, traceB.transactions.get())
                                        gateA.release()
                                        val resultA = futureA.get(20, SECONDS)
                                        val committed = checkpoint("$label-win")
                                        saveJson(directory.resolve("winner-schedule.json"), mapOf(
                                            "a" to gateA.snapshot(), "b" to gateB.snapshot(), "aTraffic" to traceA.snapshot(),
                                            "bTraffic" to traceB.snapshot(), "qualification" to "CONTROLLED_POST_COMPLETED_READ_INTERLEAVING",
                                        ))
                                        assertEquals(confirmed(winning), resultA)
                                        val tag = checkState(committed, winning, recorded)
                                        assertNotModified(read("$label-win-c", condition = tag), tag)
                                        assertEquals(1, traceA.completedTransactions.get())
                                        assertEquals(0, traceB.transactions.get())
                                        assertTrue(gateA.completed.get()!!.nanos <= gateA.releasedNanos.get())
                                        assertTrue(gateB.completed.get()!!.nanos <= gateA.releasedNanos.get())

                                        // Return B's exact held response; never read admission again after A commits.
                                        gateB.release()
                                        val resultB = futureB.get(20, SECONDS)
                                        val rejected = checkpoint("$label-loss")
                                        saveJson(directory.resolve("race-complete.json"), mapOf(
                                            "a" to gateA.snapshot(), "b" to gateB.snapshot(),
                                            "aTraffic" to traceA.snapshot(), "bTraffic" to traceB.snapshot(),
                                        ))
                                        assertEquals(LocalRuntimeConfigActivationResult.Conflict, resultB)
                                        assertEquals(1, traceA.transactions.get())
                                        assertEquals(1, traceB.transactions.get(), "The loser must really forward its transaction.")
                                        assertEquals(1, traceB.conditionalCancellations.get(), "Only an actual ConditionalCheckFailed qualifies.")
                                        assertEquals(0, traceB.completedTransactions.get())
                                        assertTrue(traceA.transactionCompletedNanos.get() <= gateB.releasedNanos.get())
                                        assertTrue(traceA.gets.get() + traceA.transactions.get() <= 5)
                                        assertTrue(traceB.gets.get() + traceB.transactions.get() <= 5)
                                        assertEquals(tag, checkState(rejected, winning, recorded))
                                        assertSameSelection(committed, rejected)
                                        committed
                                    } catch (failure: Throwable) {
                                        primaryFailure = failure
                                        try { saveJson(directory.resolve("race-failure.json"), mapOf("failureType" to failure.javaClass.name)) }
                                        catch (retention: Throwable) { failure.addSuppressed(retention) }
                                        throw failure
                                    } finally {
                                        gateA.release()
                                        gateB.release()
                                        try {
                                            var forced = false
                                            var terminated = false
                                            try {
                                                executor.shutdown()
                                                terminated = executor.awaitTermination(20, SECONDS)
                                                if (!terminated) {
                                                    forced = true
                                                    executor.shutdownNow()
                                                    terminated = executor.awaitTermination(10, SECONDS)
                                                }
                                            } finally {
                                                saveJson(directory.resolve("race-executor.json"), mapOf(
                                                    "terminated" to terminated, "forcedInterrupt" to forced,
                                                    "futureADone" to futureA?.isDone, "futureBDone" to futureB?.isDone,
                                                ))
                                            }
                                            check(terminated && !forced) { "Owned CAS executor did not finish normally." }
                                        } catch (cleanup: Throwable) {
                                            val original = primaryFailure
                                            if (original == null) throw cleanup else original.addSuppressed(cleanup)
                                        }
                                    }
                                }
                                assertTrue(traceB.closed.get())
                                result
                            }
                            assertTrue(traceA.closed.get())
                            return first
                        }
                        val winner = race("race-absent", a, b, emptyMap(), listOf(a))
                        // Competing callers now both observe the existing generation1 A pointer before B wins.
                        val second = race("race-existing", nextB, competingA, activeItem(a), listOf(a, nextB))

                        fun invoke(label: String, release: Release): Invocation {
                            val directory = Files.createDirectory(evidence.resolve(label))
                            val trace = RecordingClient(LocalSupporterDynamoClient.connect(database.endpoint), directory)
                            val result = DynamoLocalRuntimeConfigActivation(trace).use { actor ->
                                activate(actor, release, evidence.resolve("$label-result.json"))
                            }
                            val point = checkpoint(label)
                            saveJson(evidence.resolve("$label-traffic.json"), trace.snapshot())
                            assertTrue(trace.closed.get())
                            assertTrue(trace.gets.get() + trace.transactions.get() <= 5)
                            return Invocation(result, trace, point)
                        }
                        val tagB = checkState(second, nextB, listOf(a, nextB))
                        val tagA = winner.http.headers().firstValue("ETag").orElseThrow()
                        assertNotEquals(tagA, tagB)
                        assertNotModified(read("2-c", condition = tagB), tagB)
                        val third = invoke("3", rollbackA)
                        assertEquals(confirmed(rollbackA), third.result)
                        assertEquals(1, third.trace.transactions.get())
                        assertEquals(tagA, checkState(third.point, rollbackA, listOf(a, nextB, rollbackA)))
                        assertArrayEquals(winner.http.body(), third.point.http.body())
                        assertNotModified(read("3-c", condition = tagA), tagA)

                        // Original winner ID would replay history1/current3. This separate frozen ID must reject.
                        for ((label, release) in listOf("stale" to staleA, "reuse" to reusedId)) {
                            val rejected = invoke(label, release)
                            assertEquals(LocalRuntimeConfigActivationResult.Conflict, rejected.result)
                            assertEquals(0, rejected.trace.transactions.get())
                            assertEquals(tagA, checkState(rejected.point, rollbackA, listOf(a, nextB, rollbackA)))
                            assertSameSelection(third.point, rejected.point)
                            assertEquals(third.point.state.mapValues { it.value.item() }, rejected.point.state.mapValues { it.value.item() })
                            assertNotModified(read("$label-c", condition = tagA), tagA)
                        }
                    }
                }
            }
            saveJson(evidence.resolve("inputs-after.json"), mapOf("files" to immutable.keys.map(::fileRef)))
            for ((path, original) in immutable) assertArrayEquals(original, Files.readAllBytes(path))
        }
    }

    private data class Release(val artifact: Artifact, val declaration: LocalRuntimeConfigDeclaration, val file: Path) {
        val id: String get() = declaration.operationId
        val generation: Long get() = declaration.expectedGeneration + 1
    }
    private data class Checkpoint(val state: Map<String, GetItemResponse>, val http: HttpResponse<ByteArray>)
    private data class Invocation(val result: LocalRuntimeConfigActivationResult, val trace: RecordingClient, val point: Checkpoint)
    private data class CompletedRead(val request: GetItemRequest, val response: GetItemResponse, val nanos: Long)

    /** Pause only after a real delegate read completed; return that exact response object unchanged. */
    private class ReadGate(private val ready: CountDownLatch) {
        private val armed = AtomicBoolean(true)
        private val released = CountDownLatch(1)
        val completed = AtomicReference<CompletedRead?>()
        val releasedNanos = AtomicLong()
        fun hold(request: GetItemRequest, response: GetItemResponse, nanos: Long) {
            if (request.tableName() == catalogTable && request.consistentRead() == true &&
                request.key() == mapOf("pk" to string(configNamespace), "sk" to string("active")) &&
                armed.compareAndSet(true, false)
            ) {
                completed.set(CompletedRead(request, response, nanos))
                ready.countDown()
                check(released.await(20, SECONDS)) { "Synthetic scheduling barrier expired; not a conditional-CAS result." }
            }
        }
        fun release() { releasedNanos.compareAndSet(0, System.nanoTime()); released.countDown() }
        fun snapshot(): Map<String, Any?> = completed.get().let { value -> mapOf(
            "captured" to (value != null), "completedNanos" to value?.nanos, "releasedNanos" to releasedNanos.get(),
            "request" to value?.request?.toString(), "actualStatus" to value?.response?.sdkHttpResponse()?.statusCode(),
            "actualItemEmpty" to value?.response?.item()?.isEmpty(),
        ) }
    }

    /** Transparent real operations only; Java default SDK methods must be forwarded explicitly. */
    private class RecordingClient(
        private val delegate: DynamoDbClient,
        private val directory: Path,
        private val gate: ReadGate? = null,
    ) : DynamoDbClient by delegate {
        val gets = AtomicInteger()
        val transactions = AtomicInteger()
        val completedTransactions = AtomicInteger()
        val conditionalCancellations = AtomicInteger()
        val transactionCompletedNanos = AtomicLong()
        val closed = AtomicBoolean()
        override fun getItem(request: GetItemRequest): GetItemResponse {
            val label = "g${gets.incrementAndGet()}"
            saveSdk(directory.resolve("$label-request.txt"), request)
            return try {
                val response = delegate.getItem(request)
                val completedNanos = System.nanoTime()
                saveSdk(directory.resolve("$label-response.txt"), response)
                saveJson(directory.resolve("$label.json"), mapOf(
                    "status" to response.sdkHttpResponse().statusCode(), "completedNanos" to completedNanos,
                    "request" to fileRef(directory.resolve("$label-request.txt")),
                    "response" to fileRef(directory.resolve("$label-response.txt")),
                ))
                gate?.hold(request, response, completedNanos)
                response
            } catch (failure: Throwable) {
                saveJson(directory.resolve("$label-failure.json"), mapOf("failureType" to failure.javaClass.name))
                throw failure
            }
        }
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val label = "t${transactions.incrementAndGet()}"
            saveSdk(directory.resolve("$label-request.txt"), request)
            return try {
                val response = delegate.transactWriteItems(request)
                transactionCompletedNanos.set(System.nanoTime())
                completedTransactions.incrementAndGet()
                saveSdk(directory.resolve("$label-response.txt"), response)
                saveJson(directory.resolve("$label.json"), mapOf("status" to response.sdkHttpResponse().statusCode(),
                    "request" to fileRef(directory.resolve("$label-request.txt")), "response" to fileRef(directory.resolve("$label-response.txt"))))
                response
            } catch (failure: Throwable) {
                if (failure is TransactionCanceledException) {
                    if (failure.cancellationReasons().any { it.code() == "ConditionalCheckFailed" }) conditionalCancellations.incrementAndGet()
                    saveJson(directory.resolve("$label-cancellation.json"), mapOf(
                        "exceptionType" to failure.javaClass.name,
                        "actualCancellationReasons" to failure.cancellationReasons().map { mapOf("code" to it.code(), "message" to it.message()) },
                        "request" to fileRef(directory.resolve("$label-request.txt")),
                    ))
                } else saveJson(directory.resolve("$label-failure.json"), mapOf("failureType" to failure.javaClass.name))
                throw failure
            }
        }
        override fun close() {
            delegate.close()
            closed.set(true)
            saveJson(directory.resolve("close.json"), mapOf("delegateCloseReturned" to true, "traffic" to snapshot()))
        }
        fun snapshot(): Map<String, Any> = mapOf(
            "getCalls" to gets.get(), "forwardedTransactions" to transactions.get(), "completedTransactions" to completedTransactions.get(),
            "actualConditionalCancellations" to conditionalCancellations.get(), "transactionCompletedNanos" to transactionCompletedNanos.get(),
            "closed" to closed.get(),
        )
    }

    private fun activate(port: LocalRuntimeConfigActivationPort, release: Release, output: Path): LocalRuntimeConfigActivationResult {
        val result = port.activate(release.declaration)
        val actual = when (result) {
            is LocalRuntimeConfigActivationResult.Confirmed -> mapOf("type" to "Confirmed", "operationId" to result.operationId,
                "generation" to result.generation, "activeGeneration" to result.activeGeneration, "replayed" to result.replayed)
            LocalRuntimeConfigActivationResult.Conflict -> mapOf("type" to "Conflict")
            LocalRuntimeConfigActivationResult.Unconfirmed -> mapOf("type" to "Unconfirmed")
            LocalRuntimeConfigActivationResult.Unavailable -> mapOf("type" to "Unavailable")
        }
        saveJson(output, mapOf("actualTypedResult" to actual, "declaration" to fileRef(release.file),
            "qualification" to "ACTUAL_TYPED_PORT_RESULT_NOT_STANDALONE_CLI_STDOUT"))
        return result
    }
    private fun confirmed(release: Release) = LocalRuntimeConfigActivationResult.Confirmed(release.id, release.generation, release.generation, false)
    private fun assertSameSelection(before: Checkpoint, after: Checkpoint) {
        assertEquals(before.state.getValue("active").item(), after.state.getValue("active").item())
        assertArrayEquals(before.http.body(), after.http.body())
        assertEquals(before.http.headers().firstValue("ETag"), after.http.headers().firstValue("ETag"))
    }
    private fun activeItem(release: Release): Map<String, AttributeValue> = mapOf(
        "pk" to string(configNamespace), "sk" to string("active"), "kind" to string("runtime-config-active-v1"),
        "generation" to number(release.generation), "operationId" to string(release.id), "artifactSha256" to string(release.artifact.sha256),
        "schemaSha256" to string(schemaSha256), "sourceCommit" to string(release.artifact.sourceCommit), "schemaCommit" to string(schemaCommit),
    )
    private fun historyItem(release: Release): Map<String, AttributeValue> = activeItem(release) + mapOf(
        "sk" to string("activation#${release.id}"), "kind" to string("runtime-config-activation-v1"),
        "expectedGeneration" to number(release.declaration.expectedGeneration),
    )
    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
        fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
        fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(), "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
        fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
        fun saveSdk(path: Path, value: Any) = Files.writeString(path, value.toString() + "\n", CREATE_NEW)
    }
}
