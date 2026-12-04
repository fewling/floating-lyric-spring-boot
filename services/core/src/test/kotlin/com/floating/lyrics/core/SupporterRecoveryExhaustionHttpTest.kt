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

/** Three real durable admissions with labelled withheld effects; controlled clocks are not wall/network timing proof. */
@Tag("local-dynamodb")
class SupporterRecoveryExhaustionHttpTest {
    @Test
    fun `three unconfirmed admitted recoveries quarantine visibly and cannot publish a fourth automatic effect`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, eventId)
        val event = SyntheticMappedSupporterEvent(key, rawPayload.toByteArray(UTF_8), recognition,
            expectedRecognitionVersion = 0)
        val started = Instant.parse("2026-12-04T06:00:00Z")
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val firstTraffic = PublicationTraffic()
        val laterTraffic = PublicationTraffic()
        val constructedEffects = mutableListOf<TransactWriteItemsRequest>()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val directory = Files.createDirectory(database.artifacts.resolve("exhaustion-inspection-processes"))
            val observed = startApplication(database.endpoint).use { context ->
                // A separate actual client journals admissions/outcomes. Only
                // catalog Put transactions on the effect client meet the fault.
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        constructedEffects, firstTraffic)
                    DynamoSupporterStore(probe, settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val received = events.receive(event)
                        assertEquals(key, received.key)
                        assertEquals(payloadSha256, received.rawPayloadSha256)
                        assertEquals(SupporterReceiptState.RECEIVED, received.state)
                        assertNull(received.recognitionVersion)
                        assertNull(received.catalogVersion)
                        assertEquals(received, events.receipt(key))
                        val empty = publicPage(context)
                        assertEquals(0, json.readTree(empty.body()).get("items").size())
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)

                        probe.recordAndWithholdNextEffect()
                        val first = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started, ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", first.state.name)
                        assertEquals(1L, first.attemptCount)
                        assertEquals(received, first.receipt)
                        assertEquals(received, events.receipt(key))
                        val firstDurable = checkNotNull(journal.read(received))
                        assertEquals("BACKOFF", firstDurable.state.name)
                        assertEquals(1L, firstDurable.attemptCount)
                        assertEquals(1, firstTraffic.attempted.get())
                        assertEquals(1, firstTraffic.withheld.get())
                        assertEquals(0, firstTraffic.forwarded.get())

                        // Fixed scheduling time +6s respects the declared first 5s
                        // delay. No Thread.sleep or changed event declaration.
                        probe.recordAndWithholdNextEffect()
                        val second = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(6), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("BACKOFF", second.state.name)
                        assertEquals(2L, second.attemptCount)
                        assertEquals(received, second.receipt)
                        assertEquals(received, events.receipt(key))
                        val secondDurable = checkNotNull(journal.read(received))
                        assertEquals("BACKOFF", secondDurable.state.name)
                        assertEquals(2L, secondDurable.attemptCount)
                        assertEquals(2, firstTraffic.attempted.get())
                        assertEquals(2, firstTraffic.withheld.get())
                        assertEquals(0, firstTraffic.forwarded.get())

                        // Fixed time +37s is later than +6s plus 30s. The third outcome,
                        // not the still-missing inspector symbol, is the first
                        // intended new behavioral RED after backoff GREEN.
                        probe.recordAndWithholdNextEffect()
                        val third = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(37), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals(3L, third.attemptCount)
                        assertEquals("QUARANTINED", third.state.name,
                            "A third admitted unconfirmed effect must quarantine durably, not remain RUNNING/UNCONFIRMED.")
                        assertEquals(received, third.receipt)
                        assertEquals(received, events.receipt(key))
                        assertEquals(3, firstTraffic.attempted.get())
                        assertEquals(3, firstTraffic.withheld.get())
                        assertEquals(0, firstTraffic.forwarded.get())
                        assertEquals(0, firstTraffic.completed.get())
                        assertEquals(3, constructedEffects.size)
                        val originalRequest = constructedEffects.first()
                        assertFalse(originalRequest.clientRequestToken().isNullOrBlank())
                        for (request in constructedEffects.drop(1)) {
                            assertEquals(originalRequest.clientRequestToken(), request.clientRequestToken())
                            assertTrue(originalRequest.equalsBySdkFields(request),
                                "Attempt bookkeeping must not change the same-head original publication request.")
                        }
                        val quarantined = checkNotNull(journal.read(received))
                        assertEquals("QUARANTINED", quarantined.state.name)
                        assertEquals(3L, quarantined.attemptCount)
                        assertTrue(quarantined.revision > 0L)
                        val stillEmpty = publicPage(context)
                        assertEquals(empty.body(), stillEmpty.body())
                        assertEquals(empty.headers().firstValue("ETag"), stillEmpty.headers().firstValue("ETag"))
                        assertPublicPrivacy(stillEmpty.body())

                        // This new string-only local command adds no public HTTP
                        // route and takes no writer epoch or fault-injection flag.
                        val inspected = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        assertInspection(inspected, received)
                        assertEquals(quarantined.revision, inspected.body.get("recovery").get("revision").longValue())
                        val inspectedAgain = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        assertInspection(inspectedAgain, received)
                        assertEquals(inspected.body.get("recovery"), inspectedAgain.body.get("recovery"),
                            "Inspection must return the same durable view, not mutate quarantine.")
                        assertEquals(inspected.body.get("receipt"), inspectedAgain.body.get("receipt"))
                        assertEquals(received, events.receipt(key))
                        val afterInspection = publicPage(context)
                        assertEquals(empty.body(), afterInspection.body())
                        assertEquals(empty.headers().firstValue("ETag"), afterInspection.headers().firstValue("ETag"))
                        QuarantineObservation(received, inspected.body,
                            empty.body(), empty.headers().firstValue("ETag").orElseThrow())
                    }
                }
            }

            // Close every prior SDK client and Spring context before ordinary
            // same-dataset restart. No reseeding, metadata edits or adoption.
            database.stop()
            database.restart()

            startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    val probe = PublicationEffectClient(LocalSupporterDynamoClient.connect(database.endpoint),
                        constructedEffects, laterTraffic).apply { recordRealEffects() }
                    DynamoSupporterStore(probe, settings).use { events ->
                        assertEquals(observed.receipt, events.receipt(key))
                        assertEquals(observed.receipt, events.receive(event), "Original exact receive acknowledgement remains unchanged.")
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val late = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(started.plusSeconds(3600), ZoneOffset.UTC)).recover(key, expectedWriterEpoch = 1)
                        assertEquals("QUARANTINED", late.state.name)
                        assertEquals(3L, late.attemptCount, "Later time/new clients cannot admit a fourth automatic attempt.")
                        assertEquals(observed.receipt, late.receipt)
                        assertEquals(0, laterTraffic.attempted.get(), "Quarantine must be observed without constructing another publication effect.")
                        assertEquals(0, laterTraffic.forwarded.get())
                        assertEquals(0, laterTraffic.completed.get())
                        assertEquals(3, constructedEffects.size)
                        val quarantined = checkNotNull(journal.read(observed.receipt))
                        assertEquals("QUARANTINED", quarantined.state.name)
                        assertEquals(3L, quarantined.attemptCount)

                        val inspected = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        assertInspection(inspected, observed.receipt)
                        assertEquals(observed.inspection.get("recovery"), inspected.body.get("recovery"),
                            "Ordinary restart and a late observation must retain the same actionable quarantine revision/alert.")
                        assertEquals(observed.inspection.get("receipt"), inspected.body.get("receipt"))
                        val inspectedAgain = operator(directory, database.endpoint, "inspect-recovery", *eventKeyOptions())
                        assertInspection(inspectedAgain, observed.receipt)
                        assertEquals(inspected.body.get("recovery"), inspectedAgain.body.get("recovery"))
                        assertEquals(inspected.body.get("receipt"), inspectedAgain.body.get("receipt"))
                        assertEquals(quarantined, journal.read(observed.receipt), "Private inspection may not mutate scheduler authority.")
                        assertEquals(observed.receipt, events.receipt(key))
                        assertEquals(0, laterTraffic.attempted.get())
                        assertEquals(0, laterTraffic.forwarded.get())
                        val stillEmpty = publicPage(context)
                        assertEquals(observed.emptyHttpBody, stillEmpty.body())
                        assertEquals(observed.emptyETag, stillEmpty.headers().firstValue("ETag").orElseThrow())
                        assertEquals(0, json.readTree(stillEmpty.body()).get("items").size())
                        assertPublicPrivacy(stillEmpty.body())
                    }
                }
            }
        }
    }

    private data class QuarantineObservation(
        val receipt: SupporterEventReceipt,
        val inspection: JsonNode,
        val emptyHttpBody: String,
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
        val temporary = Files.createTempDirectory(scratch, "supporter-exhaustion-operator-")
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
            assertTrue(process.waitFor(25, SECONDS), "Exact inspection process exceeded its local deadline; logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            assertEquals(1, output.lineSequence().filter { it.isNotBlank() }.count(), "Inspector stdout must contain one JSON object.")
            for (text in listOf(output, error)) {
                assertPrivateInputAbsent(text)
                for (path in listOf(directory.parent, directory, run, temporary, argumentFile)) {
                    val plain = path.toString()
                    assertFalse(text.contains(plain) || text.contains(plain.replace("\\", "\\\\")),
                        "Inspector output exposed an internal local path.")
                }
                assertFalse(text.contains("SdkClientException") || text.contains("Exception:"),
                    "Inspector output exposed exception text.")
            }
            return OperatorResult(process.exitValue(), json.readTree(output), output, error)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned inspection process did not terminate.")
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

    private fun assertInspection(result: OperatorResult, expected: SupporterEventReceipt) {
        assertEquals(0, result.exit, result.stdout + result.stderr)
        val body = result.body
        assertEquals("RECOVERY_INSPECTION_LOCAL", body.get("outcome").stringValue())
        assertTrue(body.get("synthetic").isBoolean)
        assertTrue(body.get("synthetic").booleanValue())
        assertEquals("NONE_LOCAL_REHEARSAL", body.get("authorization").stringValue())
        assertTrue(body.get("cloudDurabilityProven").isBoolean)
        assertFalse(body.get("cloudDurabilityProven").booleanValue())
        assertTrue(body.get("paidWorkAuthorized").isBoolean)
        assertFalse(body.get("paidWorkAuthorized").booleanValue())
        assertTrue(body.get("absenceProvesRollback").isBoolean)
        assertFalse(body.get("absenceProvesRollback").booleanValue())
        assertTrue(body.get("publicationConfirmed").isBoolean)
        assertFalse(body.get("publicationConfirmed").booleanValue())
        val receipt = body.get("receipt")
        assertEquals(setOf("platform", "eventId", "rawPayloadSha256", "state", "recognitionVersion", "catalogVersion"),
            receipt.properties().map { it.key }.toSet())
        assertEquals("afdian", receipt.get("platform").stringValue())
        assertEquals(expected.key.eventId, receipt.get("eventId").stringValue())
        assertEquals(payloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals(expected.rawPayloadSha256, receipt.get("rawPayloadSha256").stringValue())
        assertEquals("RECEIVED", receipt.get("state").stringValue())
        assertTrue(receipt.get("recognitionVersion").isNull)
        assertTrue(receipt.get("catalogVersion").isNull)
        val recovery = body.get("recovery")
        assertTrue(recovery.isObject)
        assertEquals("QUARANTINED", recovery.get("state").stringValue())
        assertTrue(recovery.get("attemptCount").isIntegralNumber)
        assertEquals(3L, recovery.get("attemptCount").longValue())
        assertTrue(recovery.get("revision").isIntegralNumber)
        assertTrue(recovery.get("revision").longValue() > 0L)
        val alert = recovery.get("alert")
        assertTrue(alert.isObject)
        assertEquals("RETRY_EXHAUSTED_UNCONFIRMED", alert.get("kind").stringValue())
        assertEquals("LOCAL_JOURNAL_ONLY", alert.get("delivery").stringValue())
        assertFalse(alert.has("delivered"), "A local inspectable record may not invent external delivery status.")
        assertPrivateInputAbsent(result.stdout)
    }

    private fun assertPrivateInputAbsent(text: String) {
        for (marker in listOf(rawPayload, Base64.getEncoder().encodeToString(rawPayload.toByteArray(UTF_8)), recognition,
            "exhaustion-private-sentinel", "exhaustion-not-an-account", "privatePayment", "applicationUuid",
            "rawPayloadBase64", "\"rawPayload\"", "mappingDeclaration", "recognitionJson", "\"recognition\"",
            "exhaustion-recognition-001", "Synthetic exhaustion supporter")) {
            assertFalse(text.contains(marker), "Operator/public output leaked private synthetic input.")
        }
    }

    private fun assertPublicPrivacy(text: String) {
        assertPrivateInputAbsent(text)
        for (marker in listOf(eventId, "\"eventId\"", "\"receipt\"", "\"recovery\"", "\"attemptCount\"",
            "rawPayloadSha256", "recognitionVersion", "catalogVersion", "writerEpoch", "attemptId", "runId")) {
            assertFalse(text.contains(marker), "Public response exposed private recovery/store identity.")
        }
    }

    companion object {
        private const val eventId = "recovery-exhaustion-event-001"
        private const val rawPayload = """{"synthetic":true,"event":"recovery-exhaustion-event-001","privatePayment":"exhaustion-private-sentinel","applicationUuid":"exhaustion-not-an-account"}"""
        private const val recognition = """{"platform":"afdian","userId":"exhaustion-recognition-001","tier":"Synthetic exhaustion supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        private const val payloadSha256 = "2e6aea5f3b7b7a8db60a5104397245c337ca97edb4fef18f853e078c0be4ccbe"
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
