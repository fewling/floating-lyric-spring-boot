package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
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
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.io.PrintStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Deliberate owned producer termination, not DB crash, power loss, TCP loss or native-clock proof. */
@Tag("local-dynamodb")
class SupporterRecoveryExpiryHttpTest {
    @Test
    fun `an interrupted admitted producer expires without an early retry and later publishes its original event once`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "recovery-expiry-event-001")
        val event = SyntheticMappedSupporterEvent(key,
            """{"synthetic":true,"event":"recovery-expiry-event-001","privatePayment":"expiry-private"}""".toByteArray(UTF_8),
            """{"platform":"afdian","userId":"expiry-recognition-001","tier":"Synthetic expiry supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0)
        val at = Instant.parse("2026-12-04T07:00:00Z")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val retriedRequest = AtomicReference<TransactWriteItemsRequest?>()
        val sentEffects = AtomicInteger()
        val completedEffects = AtomicInteger()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val (received, originalToken) = startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val receipt = events.receive(event)
                        assertEquals(key, receipt.key)
                        assertEquals("725f18ccdeb60b3b4c35673e1912124e62ca79af9faef09cd08a221b5de26944", receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                        assertEquals(receipt, events.receipt(key))
                        val empty = publicPage(context)
                        assertEquals(0, expiryJson.readTree(empty.body()).get("items").size())
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)

                        val token = OwnedExpiryProducer.start(database.artifacts, database.endpoint, settings, key, at).use { producer ->
                            val ready = producer.awaitReady()
                            assertEquals(producer.pid, ready.get("pid").longValue())
                            assertTrue(producer.isAlive, "The actual owned producer must still be blocked.")
                            assertEquals(setOf("schemaVersion", "signal", "pid", "token", "keySha256"),
                                ready.properties().map { it.key }.toSet())
                            assertEquals(1, ready.get("schemaVersion").intValue())
                            assertEquals("BLOCKED_BEFORE_PUBLICATION_SEND", ready.get("signal").stringValue())
                            assertEquals("b5432995e5bafa5d44d014758dd358c1042e3f89f89d141c60a692ea9b718e1c", ready.get("keySha256").stringValue())
                            assertFalse(ready.get("token").stringValue().isBlank())
                            assertTrue(Files.size(producer.readyFile) <= 4096)
                            assertEquals(ready, expiryJson.readTree(Files.readString(producer.readyFile, UTF_8)))
                            val admitted = checkNotNull(journal.read(receipt))
                            assertEquals("RUNNING", admitted.state.name)
                            assertEquals(1L, admitted.attemptCount)
                            assertEquals(key, admitted.key)
                            assertEquals(receipt.rawPayloadSha256, admitted.rawPayloadSha256)
                            assertEquals(at.toEpochMilli(), admitted.admittedAtEpochMillis)
                            assertEquals(receipt, events.receipt(key))
                            assertEquals(empty.body(), publicPage(context).body())

                            // Use only the Process retained from our own start;
                            // never select/terminate a process using marker data.
                            producer.terminateDeliberately()
                            assertFalse(producer.isAlive)
                            assertEquals(receipt, events.receipt(key))
                            assertEquals(empty.body(), publicPage(context).body(),
                                "The real DB remains alive and no publication effect was forwarded.")
                            ready.get("token").stringValue()
                        }
                        receipt to token
                    }
                }
            }

            // This is an ordinary DB stop/reopen after the deliberately terminated
            // producer and every parent SDK/Spring client have been closed.
            database.stop()
            database.restart()

            startApplication(database.endpoint).use { context ->
                val (applied, published) = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val recording = ExpiryRecordingClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        retriedRequest, sentEffects, completedEffects)
                    DynamoSupporterStore(recording, settings).use { events ->
                        assertEquals(received, events.receipt(key))
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val early = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(at.plusSeconds(1), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("RUNNING", early.state.name)
                        assertEquals(1L, early.attemptCount)
                        assertEquals(received, early.receipt)
                        assertEquals(0, sentEffects.get(), "Reservation has not expired; no publication may be attempted.")
                        assertNull(retriedRequest.get())
                        assertEquals(0, expiryJson.readTree(publicPage(context).body()).get("items").size())

                        val late = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(at.plusSeconds(301), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        // Existing RUNNING state never expires. This string-only
                        // observation is the intended next behavioral RED.
                        assertEquals("APPLIED", late.state.name, "An interrupted scheduling reservation must eventually admit a legitimate retry.")
                        assertEquals(2L, late.attemptCount)
                        assertEquals(key, late.receipt.key)
                        assertEquals(received.rawPayloadSha256, late.receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.APPLIED, late.receipt.state)
                        assertEquals(1L, late.receipt.recognitionVersion)
                        assertEquals(1L, late.receipt.catalogVersion)
                        assertEquals(late.receipt, events.receipt(key))
                        assertEquals(originalToken, checkNotNull(retriedRequest.get()).clientRequestToken(),
                            "Expiry bookkeeping must retain the child's already-persisted publication token.")
                        assertEquals(1, sentEffects.get())
                        assertEquals(1, completedEffects.get(), "One real forwarded effect must complete.")
                        val response = publicPage(context)
                        val items = expiryJson.readTree(response.body()).get("items")
                        assertEquals(1, items.size())
                        assertEquals(expiryJson.readTree(event.recognitionJson), items.get(0))
                        assertExpiryPrivacy(response.body())
                        late.receipt to response
                    }
                }

                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val recording = ExpiryRecordingClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        retriedRequest, sentEffects, completedEffects)
                    DynamoSupporterStore(recording, settings).use { events ->
                        val duplicate = SupporterRecoveryCoordinator(events,
                            DynamoSupporterRecoveryJournal(journalClient, settings),
                            Clock.fixed(at.plusSeconds(302), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(2L, duplicate.attemptCount)
                        assertEquals(applied, duplicate.receipt)
                        assertEquals(applied, events.receipt(key))
                        assertEquals(received, events.receive(event), "The original bytes/mapping/version still replay exactly.")
                        assertEquals(1, sentEffects.get())
                        assertEquals(1, completedEffects.get())
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertExpiryPrivacy(repeated.body())
                    }
                }
            }
        }
    }
}

/** Test-only child entrypoint. No production CLI fault option or fake response is introduced. */
object SupporterRecoveryExpiryChild {
    @JvmStatic
    fun main(arguments: Array<String>) {
        System.setOut(PrintStream(System.out, true, UTF_8))
        System.setErr(PrintStream(System.err, true, UTF_8))
        require(arguments.size == 8)
        val endpoint = URI(arguments[0])
        val settings = SupporterDynamoSettings(arguments[1], arguments[2], arguments[3])
        val platform = SupporterPlatform.entries.single { it.wireName == arguments[4] }
        val encoded = arguments[5]
        val bytes = Base64.getDecoder().decode(encoded)
        require(Base64.getEncoder().encodeToString(bytes) == encoded)
        val id = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val key = SupporterEventKey(platform, id)
        val at = Instant.parse(arguments[6])
        val readyFile = Path.of(arguments[7])
        require(readyFile.isAbsolute && Files.isDirectory(readyFile.parent) && !Files.exists(readyFile))
        LocalSupporterDynamoClient.connect(endpoint).use { journalClient ->
            val blocked = ExpiryBlockingClient(LocalSupporterDynamoClient.connect(endpoint), readyFile, key)
            DynamoSupporterStore(blocked, settings).use { events ->
                SupporterRecoveryCoordinator(events, DynamoSupporterRecoveryJournal(journalClient, settings),
                    Clock.fixed(at, ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
            }
        }
    }
}

/** Explicit forwarding is required for SDK Java defaults; Kotlin by alone is insufficient. */
private open class ExpiryForwardingClient(protected val delegate: DynamoDbClient) : DynamoDbClient by delegate {
    override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
    override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
    override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
    override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse = delegate.transactGetItems(request)
    override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse = delegate.transactWriteItems(request)
    override fun close() = delegate.close()
}

private class ExpiryBlockingClient(delegate: DynamoDbClient, private val readyFile: Path, private val key: SupporterEventKey) :
    ExpiryForwardingClient(delegate) {
    private val announced = AtomicBoolean(false)

    override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
        if (request.transactItems().any { it.put()?.tableName() == catalogTable }) {
            check(announced.compareAndSet(false, true))
            val token = checkNotNull(request.clientRequestToken()).also { check(it.isNotBlank()) }
            val ready = expiryJson.createObjectNode().put("schemaVersion", 1).put("signal", "BLOCKED_BEFORE_PUBLICATION_SEND")
                .put("pid", ProcessHandle.current().pid()).put("token", token)
                .put("keySha256", expirySha((key.platform.wireName + "\u0000" + key.eventId).toByteArray(UTF_8)))
            val text = expiryJson.writeValueAsString(ready)
            check(text.all { it.code < 128 })
            Files.writeString(readyFile, text + "\n", UTF_8, CREATE_NEW)
            val control = CompletableFuture<String?>()
            Thread({
                try { control.complete(System.`in`.bufferedReader(UTF_8).readLine()) }
                catch (failure: Exception) { control.completeExceptionally(failure) }
            }, "owned-expiry-stdin").apply { isDaemon = true; start() }
            System.out.println(expiryReadyPrefix + text)
            System.out.flush()
            val command = try { control.get(60, SECONDS) } catch (_: Exception) { exitProcess(70) }
            // EOF/timeout must exit this test producer, not unwind into the
            // coordinator and falsely turn the interrupted RUNNING into BACKOFF.
            if (command != "FORWARD_EFFECT") exitProcess(70)
        }
        return super.transactWriteItems(request)
    }
}

private class ExpiryRecordingClient(delegate: DynamoDbClient,
    private val captured: AtomicReference<TransactWriteItemsRequest?>,
    private val sent: AtomicInteger, private val completed: AtomicInteger) : ExpiryForwardingClient(delegate) {
    override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
        val effect = request.transactItems().any { it.put()?.tableName() == catalogTable }
        if (effect) { captured.compareAndSet(null, request); sent.incrementAndGet() }
        val response = super.transactWriteItems(request)
        if (effect) completed.incrementAndGet()
        return response
    }
}

private class OwnedExpiryProducer private constructor(
    private val process: Process, private val reader: Thread, private val ready: CompletableFuture<JsonNode>,
    private val run: Path, val readyFile: Path, private val started: Instant,
) : AutoCloseable {
    val pid: Long get() = process.pid()
    val isAlive: Boolean get() = process.isAlive
    private var observedReady = false
    private var closed = false

    fun awaitReady(): JsonNode = ready.get(60, SECONDS).also {
        check(process.isAlive && it.get("pid").longValue() == process.pid()) { "Owned producer/readiness PID mismatch" }
        observedReady = true
    }

    fun terminateDeliberately() = finish(deliberate = true)
    override fun close() { if (!closed) finish(deliberate = false) }

    private fun finish(deliberate: Boolean) {
        check(!closed)
        val wasAlive = process.isAlive
        var forced = false
        try {
            if (deliberate) assertTrue(wasAlive, "Producer must be alive at the deliberate termination request.")
            if (process.isAlive) { forced = true; process.destroyForcibly() }
            assertTrue(process.waitFor(5, SECONDS), "Exact owned producer did not terminate.")
            reader.join(3000)
            assertFalse(reader.isAlive, "Owned producer stdout reader did not finish.")
            assertFalse(process.isAlive)
            assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true), "Owned producer PID remains alive.")
        } finally {
            try { process.outputStream.close() } catch (_: Exception) { /* Do not release the gate before requesting termination. */ }
            val receipt = expiryJson.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                .put("endedUtc", Instant.now().toString()).put("readyObserved", observedReady)
                .put("fault", if (deliberate) "DELIBERATE_OWNED_PRODUCER_TERMINATION" else "FAILED_PREREQUISITE_CLEANUP")
                .put("wasAliveAtTerminationRequest", wasAlive).put("forcedTerminationRequested", forced)
                .put("processAlive", process.isAlive).put("stdoutReaderAlive", reader.isAlive)
            if (!process.isAlive) receipt.put("exitCode", process.exitValue())
            Files.writeString(run.resolve("termination-receipt.json"), expiryJson.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            closed = true
        }
    }

    companion object {
        fun start(artifacts: Path, endpoint: URI, settings: SupporterDynamoSettings, key: SupporterEventKey, at: Instant): OwnedExpiryProducer {
            val run = Files.createTempDirectory(artifacts, "expiry-producer-").toRealPath()
            val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
            require(scratch.isAbsolute && Files.isDirectory(scratch))
            val temporary = Files.createTempDirectory(scratch, "expiry-producer-jvm-").toRealPath()
            val java = Path.of(System.getProperty("java.home"), "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
            require(java.isAbsolute && Files.isRegularFile(java))
            val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) { "Root must wire the actual test runtime classpath." }
            val readyFile = run.resolve("ready.json")
            val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
                "com.floating.lyrics.core.SupporterRecoveryExpiryChild", endpoint.toString(),
                settings.inboxTable, settings.catalogTable, settings.namespace, key.platform.wireName,
                Base64.getEncoder().encodeToString(key.eventId.toByteArray(UTF_8)), at.toString(), readyFile.toString())
            require((arguments + listOf(run.toString(), java.toString())).all { value -> value.all { it.code < 128 } }) {
                "This controlled producer uses explicit ASCII argument/owned path transport."
            }
            val argumentFile = run.resolve("java-arguments.txt")
            Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n") { value ->
                "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            }, UTF_8, CREATE_NEW)
            val stdout = run.resolve("stdout.log")
            val stderr = run.resolve("stderr.log")
            val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile()).redirectError(stderr.toFile())
            val environment = builder.environment()
            val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
            environment.clear()
            if (systemRoot != null) { environment["SystemRoot"] = systemRoot; environment["WINDIR"] = systemRoot }
            environment["TEMP"] = temporary.toString(); environment["TMP"] = temporary.toString(); environment["TMPDIR"] = temporary.toString()
            environment["AWS_EC2_METADATA_DISABLED"] = "true"
            val lineage = linkedMapOf<String, Any>("argv" to builder.command(), "cwd" to run.toString(),
                "argumentFile" to argumentFile.toString(), "argumentFileSha256" to expirySha(Files.readAllBytes(argumentFile)),
                "stdout" to stdout.toString(), "stderr" to stderr.toString(), "readyFile" to readyFile.toString(),
                "purpose" to "SYNTHETIC_OWNED_PRODUCER_INTERRUPTION")
            Files.writeString(run.resolve("process-command.json"), expiryJson.writeValueAsString(lineage) + "\n", UTF_8, CREATE_NEW)
            val started = Instant.now()
            val process = builder.start()
            val ready = CompletableFuture<JsonNode>()
            val reader = Thread({
                try {
                    Files.newBufferedWriter(stdout, UTF_8, CREATE_NEW).use { output ->
                        process.inputStream.bufferedReader(UTF_8).useLines { lines -> lines.forEach { line ->
                            output.write(line); output.newLine(); output.flush()
                            if (line.startsWith(expiryReadyPrefix)) check(ready.complete(expiryJson.readTree(line.removePrefix(expiryReadyPrefix))))
                        } }
                    }
                    if (!ready.isDone) ready.completeExceptionally(IllegalStateException("Owned producer exited before readiness; logs: $run"))
                } catch (failure: Exception) { ready.completeExceptionally(failure) }
            }, "owned-expiry-producer-stdout").apply { isDaemon = true }
            val owned = OwnedExpiryProducer(process, reader, ready, run, readyFile, started)
            try { reader.start() } catch (failure: Exception) {
                try { owned.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
            return owned
        }
    }
}

private const val expiryReadyPrefix = "EXPIRY_PRODUCER_READY "
private val expiryJson = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
private fun expirySha(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
private fun assertExpiryPrivacy(text: String) {
    for (private in listOf("recovery-expiry-event-001", "expiry-private", "privatePayment", "rawPayload", "mappingDeclaration",
        "recognitionVersion", "catalogVersion", "writerEpoch", "\"attemptCount\"", "\"attemptId\"", "\"runId\"")) {
        assertFalse(text.contains(private), "Public response leaked private event/recovery/store metadata.")
    }
}
