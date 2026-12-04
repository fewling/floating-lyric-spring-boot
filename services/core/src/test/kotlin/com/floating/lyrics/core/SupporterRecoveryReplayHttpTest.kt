package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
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
import java.net.URI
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
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Reversible synthetic replay draft: actual immutable journal, operator JVMs and public HTTP; no cloud claims. */
@Tag("local-dynamodb")
class SupporterRecoveryReplayHttpTest {
    @Test
    fun `exact replay requests create one linked pending run and preserve the original publication request`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        val event = SyntheticMappedSupporterEvent(key, rawPayload.toByteArray(UTF_8), recognition,
            expectedRecognitionVersion = 0)
        val started = Instant.parse("2026-12-04T06:00:00Z")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val traffic = PublicationTraffic()
        val constructed = mutableListOf<TransactWriteItemsRequest>()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("replay-operator-processes"))
            startApplication(database.endpoint).use { context ->
                val original = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    // Metadata traffic has its own actual client; only armed
                    // catalog publication Put transactions are withheld.
                    val probe = PublicationEffectClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        constructed, traffic)
                    DynamoSupporterStore(probe, settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val received = events.receive(event)
                        assertEquals(key, received.key)
                        assertEquals(payloadSha256, received.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, received.state)
                        assertNull(received.recognitionVersion)
                        assertNull(received.catalogVersion)
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)

                        probe.recordAndWithholdNextEffect()
                        val first = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started, ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", first.state.name)
                        assertEquals(1L, first.attemptCount)
                        assertEquals(received, first.receipt)

                        probe.recordAndWithholdNextEffect()
                        val second = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(6), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", second.state.name)
                        assertEquals(2L, second.attemptCount)
                        assertEquals(received, second.receipt)

                        probe.recordAndWithholdNextEffect()
                        val third = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(37), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("QUARANTINED", third.state.name)
                        assertEquals(3L, third.attemptCount)
                        assertEquals(received, third.receipt)
                        assertEquals(received, events.receipt(key))
                        assertEquals(3, traffic.attempted.get())
                        assertEquals(3, traffic.withheld.get())
                        assertEquals(0, traffic.forwarded.get())
                        assertEquals(0, traffic.completed.get())
                        assertEquals(3, constructed.size)
                        val request = constructed.first()
                        assertFalse(request.clientRequestToken().isNullOrBlank())
                        for (retry in constructed.drop(1)) {
                            assertEquals(request.clientRequestToken(), retry.clientRequestToken())
                            assertTrue(request.equalsBySdkFields(retry))
                        }
                        val quarantined = checkNotNull(journal.read(received))
                        assertEquals("QUARANTINED", quarantined.state.name)
                        assertEquals(3L, quarantined.attemptCount)
                        assertTrue(quarantined.revision > 0L)
                        assertTrue(uuidPattern.matches(quarantined.runId))
                        assertEquals(1L, quarantined.expectedWriterEpoch)
                        val inspected = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        val view = assertInspection(inspected, received, "QUARANTINED", 3L)
                        assertEquals(quarantined.runId, view.get("runId").stringValue())
                        assertEquals(quarantined.revision, view.get("revision").longValue())
                        val stillEmpty = publicPage(context)
                        assertEquals(empty.body(), stillEmpty.body())
                        assertEquals(empty.headers().firstValue("ETag"), stillEmpty.headers().firstValue("ETag"))
                        assertPublicPrivacy(stillEmpty.body())
                        Quarantined(received, quarantined.runId, quarantined.revision,
                            request, empty.body(), empty.headers().firstValue("ETag").orElseThrow())
                    }
                }

                // New operation is string-only so prerequisites compile against
                // existing APIs. This acceptance is the first intended new RED:
                // the current CLI rejects replay-synthetic with INVALID_COMMAND/64.
                val accepted = operator(directory, database.endpoint, "replay-synthetic", *replayOptions(original.revision))
                assertEquals(0, accepted.exit,
                    "Real quarantine must precede replay acceptance; unsupported replay is the intended RED. " +
                        accepted.stdout + accepted.stderr)
                val acknowledgement = assertReplayAccepted(accepted, original.receipt, original.runId, original.revision)
                val newRunId = acknowledgement.get("newRunId").stringValue()
                val replayRevision = acknowledgement.get("toRevision").longValue()

                // New real clients and the restored SDK own the pending run and
                // its eventual effect. The replay child itself must not publish.
                val (applied, published) = LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        constructed, traffic).apply { recordRealEffects() }
                    DynamoSupporterStore(probe, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        assertEquals(original.receipt, events.receipt(key))
                        assertEquals(original.receipt, events.receive(event))
                        val pending = checkNotNull(journal.read(original.receipt))
                        assertEquals("PENDING", pending.state.name)
                        assertEquals(0L, pending.attemptCount)
                        assertEquals(newRunId, pending.runId)
                        assertEquals(replayRevision, pending.revision)
                        assertEquals(1L, pending.expectedWriterEpoch,
                            "Replay retains original run authority; it does not accept a replacement epoch.")
                        val pendingInspection = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        val view = assertInspection(pendingInspection, original.receipt, "PENDING", 0L)
                        assertEquals(newRunId, view.get("runId").stringValue())
                        assertEquals(replayRevision, view.get("revision").longValue())
                        assertEquals(original.runId, view.get("previousRunId").stringValue(),
                            "The old quarantined run remains explicitly linkable by its actual ID.")

                        // Same UUID and original expected revision return the
                        // original immutable acknowledgement despite moved head.
                        val duplicate = operator(directory, database.endpoint, "replay-synthetic", *replayOptions(original.revision))
                        assertEquals(acknowledgement,
                            assertReplayAccepted(duplicate, original.receipt, original.runId, original.revision))
                        assertEquals(pending, journal.read(original.receipt))

                        // The same request ID cannot name another declaration.
                        // Use the new, different actual revision, not a guessed one.
                        val conflict = operator(directory, database.endpoint, "replay-synthetic", *replayOptions(replayRevision))
                        assertEquals(3, conflict.exit, conflict.stdout + conflict.stderr)
                        assertScope(conflict.body, "OPERATION_CONFLICT")
                        assertEquals(pending, journal.read(original.receipt))
                        assertEquals(original.receipt, events.receipt(key))
                        assertEquals(3, constructed.size)
                        assertEquals(3, traffic.attempted.get())
                        assertEquals(0, traffic.forwarded.get())
                        assertEquals(0, traffic.completed.get())
                        val stillEmpty = publicPage(context)
                        assertEquals(original.emptyBody, stillEmpty.body())
                        assertEquals(original.emptyETag, stillEmpty.headers().firstValue("ETag").orElseThrow())
                        assertPublicPrivacy(stillEmpty.body())

                        val recovered = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(3600), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", recovered.state.name)
                        assertEquals(1L, recovered.attemptCount, "Replay starts one bounded new run, not a fourth old-run attempt.")
                        assertEquals(key, recovered.receipt.key)
                        assertEquals(payloadSha256, recovered.receipt.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.APPLIED, recovered.receipt.state)
                        assertEquals(1L, recovered.receipt.recognitionVersion)
                        assertEquals(1L, recovered.receipt.catalogVersion)
                        assertEquals(recovered.receipt, events.receipt(key))
                        assertEquals(original.receipt, events.receive(event),
                            "The original receive acknowledgement is not rewritten by replay or publication.")
                        assertEquals(4, constructed.size)
                        val actualEffect = constructed.last()
                        assertEquals(original.publication.clientRequestToken(), actualEffect.clientRequestToken())
                        assertTrue(original.publication.equalsBySdkFields(actualEffect),
                            "Replay metadata may not change the original immutable publication request.")
                        assertEquals(4, traffic.attempted.get())
                        assertEquals(3, traffic.withheld.get())
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        val response = publicPage(context)
                        val items = json.readTree(response.body()).get("items")
                        assertEquals(1, items.size())
                        assertEquals(json.readTree(recognition), items.get(0), "Fixed literal public recognition must survive exactly once.")
                        assertPublicPrivacy(response.body())
                        recovered.receipt to response
                    }
                }

                // Every preceding SDK client is closed. Fresh coordinators and
                // fresh CLI processes observe the applied run, not a reset budget.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        constructed, traffic).apply { recordRealEffects() }
                    DynamoSupporterStore(probe, settings).use { events ->
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val before = checkNotNull(journal.read(applied))
                        assertEquals("APPLIED", before.state.name)
                        assertEquals(1L, before.attemptCount)
                        assertEquals(newRunId, before.runId)
                        val duplicate = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(3601), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("APPLIED", duplicate.state.name)
                        assertEquals(1L, duplicate.attemptCount)
                        assertEquals(applied, duplicate.receipt)
                        assertEquals(before, journal.read(applied))

                        val replayAgain = operator(directory, database.endpoint, "replay-synthetic", *replayOptions(original.revision))
                        // The acknowledgement is immutable; the accompanying
                        // current receipt may now truthfully be APPLIED.
                        assertEquals(acknowledgement,
                            assertReplayAccepted(replayAgain, applied, original.runId, original.revision))
                        assertEquals(before, journal.read(applied), "An old replay request must not reset the applied run or its count.")
                        val inspected = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        val view = assertInspection(inspected, applied, "APPLIED", 1L)
                        assertEquals(newRunId, view.get("runId").stringValue())
                        assertEquals(before.revision, view.get("revision").longValue())
                        assertEquals(original.runId, view.get("previousRunId").stringValue())
                        assertEquals(before, journal.read(applied))
                        assertEquals(applied, events.receipt(key))
                        assertEquals(original.receipt, events.receive(event))
                        assertEquals(4, constructed.size)
                        assertEquals(4, traffic.attempted.get())
                        assertEquals(3, traffic.withheld.get())
                        assertEquals(1, traffic.forwarded.get())
                        assertEquals(1, traffic.completed.get())
                        val repeated = publicPage(context)
                        assertEquals(published.body(), repeated.body())
                        assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                        assertPublicPrivacy(repeated.body())
                    }
                }
            }
        }
    }

    private data class Quarantined(
        val receipt: SupporterEventReceipt,
        val runId: String,
        val revision: Long,
        val publication: TransactWriteItemsRequest,
        val emptyBody: String,
        val emptyETag: String,
    )

    private class PublicationTraffic {
        val attempted = AtomicInteger()
        val withheld = AtomicInteger()
        val forwarded = AtomicInteger()
        val completed = AtomicInteger()
    }

    /** Test-owned pre-send loss: real plan/read calls, one withheld catalog effect per armed attempt. */
    private class PublicationEffectClient(
        private val delegate: DynamoDbClient,
        private val captured: MutableList<TransactWriteItemsRequest>,
        private val traffic: PublicationTraffic,
    ) : DynamoDbClient by delegate {
        private val tracking = AtomicBoolean(false)
        private val withholdNext = AtomicBoolean(false)

        fun recordAndWithholdNextEffect() {
            tracking.set(true)
            withholdNext.set(true)
        }

        fun recordRealEffects() = tracking.set(true)

        // AWS service methods are Java defaults; Kotlin `by` alone is not the
        // forwarding implementation. The journal has its separate plain client.
        override fun putItem(request: PutItemRequest): PutItemResponse = delegate.putItem(request)
        override fun getItem(request: GetItemRequest): GetItemResponse = delegate.getItem(request)
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse = delegate.updateItem(request)
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse =
            delegate.transactGetItems(request)
        override fun close() = delegate.close()

        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            val effect = tracking.get() && request.transactItems().any { it.put()?.tableName() == catalogTable }
            if (effect) {
                captured.add(request)
                traffic.attempted.incrementAndGet()
                if (withholdNext.compareAndSet(true, false)) {
                    traffic.withheld.incrementAndGet()
                    throw SdkClientException.create("Synthetic test: publication effect withheld before SDK send.")
                }
                traffic.forwarded.incrementAndGet()
            }
            val response = delegate.transactWriteItems(request)
            if (effect) traffic.completed.incrementAndGet()
            return response
        }
    }

    private data class OperatorResult(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String)

    private fun operator(directory: Path, endpoint: URI, command: String, vararg extra: String): OperatorResult {
        val run = Files.createTempDirectory(directory, "invocation-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit scratch directory." })
        require(scratch.isAbsolute && Files.isDirectory(scratch))
        val temporary = Files.createTempDirectory(scratch, "supporter-replay-operator-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Root must wire the actual operator runtime classpath."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", command,
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", inboxTable, "--catalog-table", catalogTable, "--namespace", namespace) + extra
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
        val lineage = linkedMapOf<String, Any>("argv" to builder.command(), "cwd" to run.toString(),
            "operatorCommand" to command, "argumentFile" to argumentFile.toString(),
            "argumentFileSha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(argumentFile))))
        Files.writeString(run.resolve("process-command.json"), json.writeValueAsString(lineage) + "\n", UTF_8, CREATE_NEW)
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Exact operator process exceeded its local deadline; logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count(), "Operator stdout must contain one JSON object.")
            for (text in listOf(output, error)) {
                assertOperatorPrivacy(text)
                for (path in listOf(directory.parent, directory, run, temporary, argumentFile)) {
                    val plain = path.toString()
                    assertFalse(text.contains(plain) || text.contains(plain.replace("\\", "\\\\")),
                        "Operator output exposed an internal local path.")
                }
                assertFalse(text.contains("SdkClientException") || text.contains("Exception:"),
                    "Operator output exposed exception text.")
            }
            return OperatorResult(process.exitValue(), json.readTree(output), output, error)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned operator process did not terminate.")
                }
                assertFalse(process.isAlive)
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true))
            } finally {
                val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                    .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            }
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun eventKeyOptions(): Array<String> = arrayOf("--platform", "afdian", "--event-id-base64",
        Base64.getEncoder().encodeToString(eventId.toByteArray(UTF_8)))

    private fun replayOptions(revision: Long): Array<String> = eventKeyOptions() + arrayOf(
        "--expected-recovery-revision", revision.toString(), "--replay-request-id", replayRequestId,
    )

    private fun assertReplayAccepted(
        result: OperatorResult,
        expected: SupporterEventReceipt,
        previousRunId: String,
        fromRevision: Long,
    ): JsonNode {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertScope(result.body, "REPLAY_ACCEPTED_LOCAL")
        assertReceipt(result.body.get("receipt"), expected)
        val replay = result.body.get("replay")
        assertTrue(replay.isObject)
        assertEquals(setOf("requestId", "fromRevision", "toRevision", "newRunId"),
            replay.properties().map { it.key }.toSet())
        assertEquals(replayRequestId, replay.get("requestId").stringValue())
        assertTrue(replay.get("fromRevision").isIntegralNumber)
        assertEquals(fromRevision, replay.get("fromRevision").longValue())
        assertTrue(replay.get("toRevision").isIntegralNumber)
        assertTrue(replay.get("toRevision").longValue() > fromRevision)
        val runId = replay.get("newRunId").stringValue()
        assertTrue(uuidPattern.matches(runId))
        assertFalse(runId == previousRunId)
        return replay
    }

    private fun assertInspection(
        result: OperatorResult,
        expected: SupporterEventReceipt,
        state: String,
        count: Long,
    ): JsonNode {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        assertScope(result.body, "RECOVERY_INSPECTION_LOCAL")
        assertReceipt(result.body.get("receipt"), expected)
        assertTrue(result.body.get("absenceProvesRollback").isBoolean)
        assertFalse(result.body.get("absenceProvesRollback").booleanValue())
        assertTrue(result.body.get("publicationConfirmed").isBoolean)
        assertEquals(expected.state == SupporterReceiptState.APPLIED,
            result.body.get("publicationConfirmed").booleanValue())
        val view = result.body.get("recovery")
        assertTrue(view.isObject)
        assertEquals(state, view.get("state").stringValue())
        assertTrue(view.get("attemptCount").isIntegralNumber)
        assertEquals(count, view.get("attemptCount").longValue())
        assertTrue(view.get("revision").isIntegralNumber)
        assertTrue(view.get("revision").longValue() > 0L)
        return view
    }

    private fun assertScope(body: JsonNode, outcome: String) {
        assertEquals(outcome, body.get("outcome").stringValue())
        assertTrue(body.get("synthetic").isBoolean)
        assertTrue(body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", body.get("authorization").stringValue())
        assertTrue(body.get("cloudDurabilityProven").isBoolean)
        assertFalse(body.get("cloudDurabilityProven").booleanValue())
        assertTrue(body.get("paidWorkAuthorized").isBoolean)
        assertFalse(body.get("paidWorkAuthorized").booleanValue())
    }

    private fun assertReceipt(receipt: JsonNode, expected: SupporterEventReceipt) {
        assertEquals(setOf("platform", "eventId", "rawPayloadSha256", "state", "recognitionVersion", "catalogVersion"),
            receipt.properties().map { it.key }.toSet())
        assertEquals("afdian", receipt.get("platform").stringValue())
        assertEquals(expected.key.eventId, receipt.get("eventId").stringValue())
        assertEquals(payloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals(expected.rawPayloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals(expected.state.name, receipt.get("state").stringValue())
        if (expected.recognitionVersion == null) assertTrue(receipt.get("recognitionVersion").isNull)
        else {
            assertTrue(receipt.get("recognitionVersion").isIntegralNumber)
            assertEquals(expected.recognitionVersion, receipt.get("recognitionVersion").longValue())
        }
        if (expected.catalogVersion == null) assertTrue(receipt.get("catalogVersion").isNull)
        else {
            assertTrue(receipt.get("catalogVersion").isIntegralNumber)
            assertEquals(expected.catalogVersion, receipt.get("catalogVersion").longValue())
        }
    }

    private fun assertPrivateInputAbsent(text: String) {
        for (marker in listOf(rawPayload, Base64.getEncoder().encodeToString(rawPayload.toByteArray(UTF_8)),
            "replay-private-sentinel", "replay-not-an-account", "privatePayment", "applicationUuid",
            "rawPayloadBase64", "\"rawPayload\"", "mappingDeclaration", "recognitionJson")) {
            assertFalse(text.contains(marker), "Operator/public output leaked private synthetic input.")
        }
    }

    private fun assertOperatorPrivacy(text: String) {
        assertPrivateInputAbsent(text)
        for (marker in listOf(recognition, "replay-recognition-001", "Synthetic replay supporter", "\"recognition\"")) {
            assertFalse(text.contains(marker), "Private operator output echoed the mapped declaration.")
        }
    }

    private fun assertPublicPrivacy(text: String) {
        assertPrivateInputAbsent(text)
        for (marker in listOf(eventId, "\"eventId\"", "\"receipt\"", "\"recovery\"", "\"attemptCount\"",
            "rawPayloadSha256", "recognitionVersion", "catalogVersion", "writerEpoch", "attemptId", "runId",
            "previousRunId", "newRunId", replayRequestId, "\"replay\"")) {
            assertFalse(text.contains(marker), "Public response exposed private replay/store identity.")
        }
    }

    companion object {
        private const val eventId = "recovery-replay-event-001"
        private const val replayRequestId = "3a61b174-84cd-4c6b-a141-2a259d300c7a"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-replay-event-001","privatePayment":"replay-private-sentinel","applicationUuid":"replay-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"replay-recognition-001","tier":"Synthetic replay supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "2eea79a36e16f48a9f97edb91f70c004d2ac5e614f8cba6c7a8b46a547b9e8d0"
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
