package com.floating.lyrics.core.supporters

import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.Channels
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.time.Clock
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import kotlin.system.exitProcess
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Explicit synthetic local operator process; never a live-provider or cloud control. */
object LocalSupporterStoreCli {
    private val json = SupporterCatalogFormat
    private const val maxEnvelopeBytes = 327_680
    private const val maxPayloadBytes = 65_536
    private const val maxMappingBytes = 131_072
    private const val maxEventIdBytes = 1024
    private val commonOptions = setOf("--synthetic-local-only", "--endpoint", "--inbox-table", "--catalog-table", "--namespace")

    private enum class Operation(val wire: String, val extra: Set<String>) {
        INITIALIZE("initialize-synthetic", setOf("--writer-epoch")),
        RECEIVE("receive-synthetic", setOf("--event-file")),
        RECEIPT("receipt", setOf("--platform", "--event-id-base64")),
        PUBLISH("publish-synthetic", setOf("--platform", "--event-id-base64", "--writer-epoch")),
        RECOVER("recover-synthetic", setOf("--platform", "--event-id-base64", "--writer-epoch")),
        INSPECT("inspect-recovery", setOf("--platform", "--event-id-base64")),
        REPLAY("replay-synthetic", setOf("--platform", "--event-id-base64",
            "--expected-recovery-revision", "--replay-request-id")),
        DISCOVER("discover-pending", setOf("--platform", "--max-evaluated-items")),
        PROCESS_KOFI("process-kofi-pending", setOf("--writer-epoch", "--max-evaluated-items")),
        INSPECT_AFDIAN("inspect-afdian-verification", setOf("--platform", "--event-id-base64")),
        REPLAY_AFDIAN("replay-afdian-verification-synthetic", setOf("--platform", "--event-id-base64",
            "--expected-verification-revision", "--replay-request-id")),
        PROCESS_AFDIAN("process-afdian-pending-synthetic", setOf("--writer-epoch", "--max-evaluated-items")),
        RECONCILE_AFDIAN("reconcile-afdian-recognition-synthetic", setOf("--platform", "--event-id-base64",
            "--expected-raw-payload-sha256", "--expected-recovery-revision", "--reconciliation-request-id", "--writer-epoch")),
    }

    private data class Command(
        val operation: Operation,
        val endpoint: URI,
        val settings: SupporterDynamoSettings,
        val writerEpoch: Long?,
        val key: SupporterEventKey?,
        val event: SyntheticMappedSupporterEvent?,
        val expectedReplayRevision: Long?,
        val replayRequestId: String?,
        val pendingRequest: SupporterPendingRequest?,
        val afdianProvider: LocalAfdianProvider?,
        val afdianReconciliation: LocalAfdianReconciliationRequest?,
    )

    private data class Result(val code: Int, val body: ObjectNode)
    private class InvalidCommand : RuntimeException()

    @JvmStatic
    fun main(arguments: Array<String>) {
        val result = try {
            execute(parse(arguments))
        } catch (_: InvalidCommand) {
            Result(64, scope().put("outcome", "INVALID_COMMAND"))
        } catch (_: SupporterStoreConflictException) {
            Result(3, scope().put("outcome", "OPERATION_CONFLICT"))
        } catch (_: SupporterStoreUnconfirmedException) {
            Result(2, scope().put("outcome", "UNCONFIRMED"))
        } catch (_: Exception) {
            Result(4, scope().put("outcome", "SUPPORTER_STORE_UNAVAILABLE"))
        }
        // Windows' redirected PrintStream may still use Cp1252. This protocol
        // owns UTF-8 bytes; println(String) can silently replace exact IDs.
        System.out.write(json.encode(result.body))
        System.out.write('\n'.code)
        System.out.flush()
        exitProcess(result.code)
    }

    private fun execute(command: Command): Result {
        val client = LocalSupporterDynamoClient.connect(command.endpoint)
        return DynamoSupporterStore(client, command.settings).use { store ->
            when (command.operation) {
                Operation.INITIALIZE -> {
                    store.initializeSynthetic(checkNotNull(command.writerEpoch))
                    Result(0, scope().put("outcome", "INITIALIZED_SYNTHETIC"))
                }
                Operation.RECEIVE -> success("RECEIVED_LOCAL", store.receive(checkNotNull(command.event)))
                Operation.RECEIPT -> {
                    val receipt = store.receipt(checkNotNull(command.key))
                    if (receipt == null) Result(5, scope().put("outcome", "NOT_FOUND_LOCAL").put("absenceProvesRollback", false))
                    else success("RECEIPT_LOCAL", receipt)
                }
                Operation.PUBLISH -> success("APPLIED_LOCAL",
                    store.publish(checkNotNull(command.key), checkNotNull(command.writerEpoch)))
                Operation.RECOVER -> {
                    val recovery = SupporterRecoveryCoordinator(store,
                        DynamoSupporterRecoveryJournal(client, command.settings), Clock.systemUTC())
                        .recover(checkNotNull(command.key), checkNotNull(command.writerEpoch))
                    val result = success("RECOVERY_LOCAL", recovery.receipt)
                    result.body.set("recovery", json.mapper.createObjectNode()
                        .put("state", recovery.state.name).put("attemptCount", recovery.attemptCount))
                    if (recovery.state == SupporterRecoveryState.UNCONFIRMED) result.copy(code = 2) else result
                }
                Operation.INSPECT -> {
                    val inspection = SupporterRecoveryCoordinator(store,
                        DynamoSupporterRecoveryJournal(client, command.settings), Clock.systemUTC())
                        .inspect(checkNotNull(command.key))
                    val result = success("RECOVERY_INSPECTION_LOCAL", inspection.receipt)
                    result.body.put("publicationConfirmed", inspection.receipt.state == SupporterReceiptState.APPLIED)
                        .put("absenceProvesRollback", false)
                    val snapshot = inspection.snapshot
                    if (snapshot == null) result.body.putNull("recovery")
                    else result.body.set("recovery", inspectionView(snapshot))
                    result
                }
                Operation.REPLAY -> {
                    val replay = SupporterRecoveryCoordinator(store,
                        DynamoSupporterRecoveryJournal(client, command.settings), Clock.systemUTC())
                        .replay(checkNotNull(command.key), checkNotNull(command.expectedReplayRevision),
                            checkNotNull(command.replayRequestId))
                    val result = success("REPLAY_ACCEPTED_LOCAL", replay.receipt)
                    val acknowledgement = replay.acknowledgement
                    result.body.set("replay", json.mapper.createObjectNode()
                        .put("requestId", acknowledgement.requestId)
                        .put("fromRevision", acknowledgement.fromRevision)
                        .put("toRevision", acknowledgement.toRevision)
                        .put("newRunId", acknowledgement.newRunId))
                    result
                }
                Operation.DISCOVER -> {
                    val budget = SupporterPendingDiscoveryBudget()
                    val page = DynamoSupporterPendingDiscovery(client, command.settings)
                        .discover(checkNotNull(command.pendingRequest), budget)
                    val candidates = json.mapper.createArrayNode()
                    for (candidate in page.candidates) {
                        candidates.add(json.mapper.createObjectNode()
                            .put("platform", candidate.key.platform.wireName)
                            .put("eventId", candidate.key.eventId)
                            .put("rawPayloadSha256", candidate.rawPayloadSha256))
                    }
                    val body = scope().put("outcome", "PENDING_CANDIDATES_LOCAL")
                        .put("platform", page.platform.wireName)
                        .put("evaluatedCount", page.evaluatedCount)
                        .put("returnedCount", page.returnedCount)
                        .put("queryCount", page.queryCount)
                        .put("endOfPass", page.endOfPass)
                        .put("receiptsValidated", false)
                        .put("publicationPerformed", false)
                        .put("absenceProvesRollback", false)
                    body.set("candidates", candidates)
                    page.continuation?.let { body.put("continuation", it) } ?: body.putNull("continuation")
                    budget.acceptEncodedPage(json.encode(body).size)
                    Result(0, body)
                }
                Operation.PROCESS_KOFI -> {
                    val processed = KofiPendingProcessor(DynamoSupporterPendingDiscovery(client, command.settings), store,
                        SupporterRecoveryCoordinator(store, DynamoSupporterRecoveryJournal(client, command.settings), Clock.systemUTC()))
                        .process(checkNotNull(command.pendingRequest), checkNotNull(command.writerEpoch))
                    processingResult(processed)
                }
                Operation.INSPECT_AFDIAN -> {
                    val inspection = LocalAfdianVerificationInspection.inspect(store, store.verificationJournal(),
                        checkNotNull(command.key))
                    verificationInspectionResult(inspection)
                }
                Operation.REPLAY_AFDIAN -> {
                    val replay = LocalAfdianVerificationReplay.replay(store, store.verificationJournal(),
                        checkNotNull(command.key), checkNotNull(command.expectedReplayRevision),
                        checkNotNull(command.replayRequestId))
                    val result = verificationInspectionResult(replay.inspection)
                    result.body.put("outcome", "AFDIAN_VERIFICATION_REPLAY_ACCEPTED_LOCAL")
                    val acknowledgement = replay.acknowledgement
                    result.body.set("replay", json.mapper.createObjectNode()
                        .put("requestId", acknowledgement.requestId)
                        .put("fromRevision", acknowledgement.fromRevision)
                        .put("toRevision", acknowledgement.toRevision)
                        .put("newRunId", acknowledgement.newRunId))
                    result
                }
                Operation.PROCESS_AFDIAN -> {
                    val verification = LocalAfdianVerificationCoordinator(store, store.verificationJournal(),
                        checkNotNull(command.afdianProvider), Clock.systemUTC(), store::captureRecognitionBaselines)
                    val processed = AfdianPendingProcessor(DynamoSupporterPendingDiscovery(client, command.settings), store,
                        verification, SupporterRecoveryCoordinator(store,
                            DynamoSupporterRecoveryJournal(client, command.settings), Clock.systemUTC()))
                        .process(checkNotNull(command.pendingRequest), checkNotNull(command.writerEpoch))
                    processingResult(processed)
                }
                Operation.RECONCILE_AFDIAN -> {
                    val result = LocalAfdianReconciliationCoordinator(store,
                        DynamoSupporterRecoveryJournal(client, command.settings), ::configuredAfdianProvider, Clock.systemUTC())
                        .reconcile(checkNotNull(command.afdianReconciliation))
                    reconciliationResult(result)
                }
            }
        }
    }

    private fun inspectionView(snapshot: SupporterRecoverySnapshot): ObjectNode {
        val value = json.mapper.createObjectNode().put("state", snapshot.state.name)
            .put("attemptCount", snapshot.attemptCount).put("revision", snapshot.revision)
            .put("runId", snapshot.runId).put("attemptId", snapshot.attemptId)
            .put("expectedWriterEpoch", snapshot.expectedWriterEpoch)
        snapshot.previousRunId?.let { value.put("previousRunId", it) } ?: value.putNull("previousRunId")
        snapshot.previousAttemptId?.let { value.put("previousAttemptId", it) } ?: value.putNull("previousAttemptId")
        snapshot.reasonCode?.let { value.put("reasonCode", it.name) } ?: value.putNull("reasonCode")
        val reservationDeadline = if (snapshot.state == SupporterRecoveryState.RUNNING)
            SupporterRecoveryPolicy.reservationDeadline(checkNotNull(snapshot.admittedAtEpochMillis)) else null
        for ((name, timestamp) in mapOf("admittedAtEpochMillis" to snapshot.admittedAtEpochMillis,
            "reservationExpiresAtEpochMillis" to reservationDeadline,
            "backoffAtEpochMillis" to snapshot.backoffAtEpochMillis,
            "nextAttemptAtEpochMillis" to snapshot.nextAttemptAtEpochMillis,
            "quarantinedAtEpochMillis" to snapshot.quarantinedAtEpochMillis)) {
            if (timestamp == null) value.putNull(name) else value.put(name, timestamp)
        }
        val alert = snapshot.alert
        if (alert == null) value.putNull("alert")
        else value.set("alert", json.mapper.createObjectNode().put("kind", alert.kind).put("delivery", alert.delivery))
        return value
    }

    private fun verificationInspectionResult(inspection: LocalAfdianVerificationResult): Result {
        val original = inspection.ingress
        val identity = when (original) {
            is SupporterIngressRecord.Unverified -> original.hint.identity
            is SupporterIngressRecord.Mapped -> SupporterHintIdentity(original.receipt.key, original.receipt.rawPayloadSha256)
        }
        val body = scope().put("outcome", "AFDIAN_VERIFICATION_LOCAL").put("absenceProvesRollback", false)
        body.set("event", json.mapper.createObjectNode().put("platform", identity.key.platform.wireName)
            .put("eventId", identity.key.eventId).put("rawPayloadSha256", identity.rawPayloadSha256))
        when (original) {
            is SupporterIngressRecord.Unverified -> body.put("ingressState", "UNVERIFIED").putNull("mappedReceipt")
                .putNull("source").putNull("reconciliation")
            is SupporterIngressRecord.Mapped -> {
                body.put("ingressState", original.receipt.state.name)
                body.set("mappedReceipt", success("RECEIPT_LOCAL", original.receipt).body.get("receipt"))
                original.afdianSource?.let { body.set("source", it.toJson()) } ?: body.putNull("source")
                original.reconciliation?.let { body.set("reconciliation", it.toJson()) } ?: body.putNull("reconciliation")
            }
        }
        val snapshot = inspection.verification
        if (snapshot == null) body.putNull("verification")
        else body.set("verification", verificationView(snapshot))
        return Result(0, body)
    }

    private fun reconciliationResult(result: LocalAfdianReconciliationResult): Result {
        val observed = result.observation
        val body = scope().put("outcome", "AFDIAN_RECONCILIATION_LOCAL")
            .put("status", if (observed == null) "ORIGINAL_ALREADY_APPLIED" else "OBSERVATION")
            .put("thisInvocationIntakeAttempted", result.thisInvocationIntakeAttempted).put("absenceProvesRollback", false)
        if (observed == null) {
            body.putNull("observation").putNull("recovery")
            body.set("originalReceipt", success("RECEIPT_LOCAL", checkNotNull(result.originalReceipt)).body.get("receipt"))
        } else {
            body.set("observation", success("RECEIPT_LOCAL", observed.receipt).body.get("receipt"))
            body.putNull("originalReceipt")
            body.set("recovery", json.mapper.createObjectNode().put("state", observed.state.name)
                .put("attemptCount", observed.attemptCount))
        }
        return Result(if (observed?.state == SupporterRecoveryState.UNCONFIRMED) 2 else 0, body)
    }

    /** Verification completion is a mapped handoff, with no publication epoch or public versions. */
    private fun verificationView(snapshot: SupporterVerificationSnapshot): ObjectNode {
        val value = json.mapper.createObjectNode().put("state", snapshot.state.name)
            .put("attemptCount", snapshot.attemptCount).put("revision", snapshot.revision)
            .put("runId", snapshot.runId).put("attemptId", snapshot.attemptId)
            .put("runBaseRevision", snapshot.runBaseRevision)
        snapshot.previousRunId?.let { value.put("previousRunId", it) } ?: value.putNull("previousRunId")
        snapshot.previousAttemptId?.let { value.put("previousAttemptId", it) } ?: value.putNull("previousAttemptId")
        snapshot.replayRequestId?.let { value.put("replayRequestId", it) } ?: value.putNull("replayRequestId")
        snapshot.reasonCode?.let { value.put("reasonCode", it.name) } ?: value.putNull("reasonCode")
        snapshot.mappingDeclarationSha256?.let { value.put("mappingDeclarationSha256", it) }
            ?: value.putNull("mappingDeclarationSha256")
        val reservationDeadline = if (snapshot.state == SupporterVerificationState.RUNNING)
            SupporterRecoveryPolicy.reservationDeadline(checkNotNull(snapshot.admittedAtEpochMillis)) else null
        for ((name, timestamp) in mapOf("admittedAtEpochMillis" to snapshot.admittedAtEpochMillis,
            "reservationExpiresAtEpochMillis" to reservationDeadline,
            "backoffAtEpochMillis" to snapshot.backoffAtEpochMillis,
            "nextAttemptAtEpochMillis" to snapshot.nextAttemptAtEpochMillis,
            "quarantinedAtEpochMillis" to snapshot.quarantinedAtEpochMillis)) {
            if (timestamp == null) value.putNull(name) else value.put(name, timestamp)
        }
        val alert = snapshot.alert
        if (alert == null) value.putNull("alert")
        else value.set("alert", json.mapper.createObjectNode().put("kind", alert.kind).put("delivery", alert.delivery))
        return value
    }

    /** Every argument and receive-file check finishes before building a client. */
    private fun parse(arguments: Array<String>): Command = input {
        val operation = Operation.entries.firstOrNull { it.wire == arguments.firstOrNull() } ?: invalid()
        val options = linkedMapOf<String, String>()
        var index = 1
        while (index < arguments.size) {
            val option = arguments[index++]
            val value = if (option == "--synthetic-local-only") "true" else {
                if (index >= arguments.size) invalid()
                arguments[index++]
            }
            if (options.putIfAbsent(option, value) != null) invalid()
        }
        val required = commonOptions + operation.extra
        val optional = if (operation in setOf(Operation.DISCOVER, Operation.PROCESS_KOFI, Operation.PROCESS_AFDIAN)) setOf("--cursor") else emptySet()
        if (!options.keys.containsAll(required) || (options.keys - (required + optional)).isNotEmpty()) invalid()
        val endpoint = URI(options.getValue("--endpoint"))
        if (endpoint.scheme != "http" || endpoint.host != "127.0.0.1" || endpoint.port !in 1..65535 ||
            endpoint.rawAuthority != "127.0.0.1:${endpoint.port}" || endpoint.rawPath !in setOf("", "/") ||
            endpoint.rawQuery != null || endpoint.rawFragment != null || endpoint.rawUserInfo != null) invalid()
        val settings = SupporterDynamoSettings(options.getValue("--inbox-table"),
            options.getValue("--catalog-table"), options.getValue("--namespace"))
        val epoch = if (operation in setOf(Operation.INITIALIZE, Operation.PUBLISH, Operation.RECOVER,
            Operation.PROCESS_KOFI, Operation.PROCESS_AFDIAN, Operation.RECONCILE_AFDIAN)) {
            val value = options.getValue("--writer-epoch")
            if (!value.matches(Regex("[1-9][0-9]{0,18}"))) invalid()
            value.toLongOrNull() ?: invalid()
        } else null
        val key = if (operation in setOf(Operation.RECEIPT, Operation.PUBLISH, Operation.RECOVER, Operation.INSPECT,
            Operation.REPLAY, Operation.INSPECT_AFDIAN, Operation.REPLAY_AFDIAN, Operation.RECONCILE_AFDIAN)) {
            val platform = platform(options.getValue("--platform"))
            if (operation in setOf(Operation.INSPECT_AFDIAN, Operation.REPLAY_AFDIAN, Operation.RECONCILE_AFDIAN) &&
                platform != SupporterPlatform.AFDIAN) invalid()
            val bytes = base64(options.getValue("--event-id-base64"), maxEventIdBytes)
            val id = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            eventKey(platform, id)
        } else null
        val event = if (operation == Operation.RECEIVE) readEvent(options.getValue("--event-file")) else null
        val expectedReplayRevision = if (operation in setOf(Operation.REPLAY, Operation.REPLAY_AFDIAN)) {
            val option = if (operation == Operation.REPLAY) "--expected-recovery-revision" else "--expected-verification-revision"
            val value = options.getValue(option)
            if (!value.matches(Regex("[1-9][0-9]{0,18}"))) invalid()
            value.toLongOrNull() ?: invalid()
        } else null
        val replayRequestId = if (operation in setOf(Operation.REPLAY, Operation.REPLAY_AFDIAN)) {
            val value = options.getValue("--replay-request-id")
            if (UUID.fromString(value).toString() != value) invalid()
            value
        } else null
        val reconciliation = if (operation == Operation.RECONCILE_AFDIAN) {
            val digest = options.getValue("--expected-raw-payload-sha256")
            val revision = options.getValue("--expected-recovery-revision")
            if (!digest.matches(Regex("[0-9a-f]{64}")) || !revision.matches(Regex("[1-9][0-9]{0,18}"))) invalid()
            LocalAfdianReconciliationRequest(options.getValue("--reconciliation-request-id"), checkNotNull(epoch),
                SupporterHintIdentity(checkNotNull(key), digest), revision.toLongOrNull() ?: invalid())
        } else null
        val pendingRequest = if (operation in setOf(Operation.DISCOVER, Operation.PROCESS_KOFI, Operation.PROCESS_AFDIAN)) {
            val selectedPlatform = when (operation) {
                Operation.PROCESS_KOFI -> SupporterPlatform.KOFI
                Operation.PROCESS_AFDIAN -> SupporterPlatform.AFDIAN
                else -> platform(options.getValue("--platform"))
            }
            val limit = options.getValue("--max-evaluated-items")
            if (!limit.matches(Regex("[1-9]|10"))) invalid()
            SupporterPendingRequest(selectedPlatform, limit.toInt(), SupporterPendingCursorCodec.decode(
                options["--cursor"], settings.inboxTable, settings.namespace, selectedPlatform))
        } else null
        // The pending worker validates its selected provider environment before any client.
        // Reconciliation instead configures it lazily after stored-request/parent preflight,
        // so an exact durable replay remains credential-free. Neither path accepts live hosts,
        // ambient credentials, argv secrets or a default endpoint.
        val afdianProvider = if (operation == Operation.PROCESS_AFDIAN) configuredAfdianProvider() else null
        Command(operation, endpoint, settings, epoch, key, event, expectedReplayRevision, replayRequestId,
            pendingRequest, afdianProvider, reconciliation)
    }

    /** New reconciliation calls this lazily only after exact persisted-request/parent preflight. */
    private fun configuredAfdianProvider(): LocalAfdianProvider = input {
        LocalAfdianProvider(URI(System.getenv("LOCAL_AFDIAN_PROVIDER_ENDPOINT") ?: invalid()),
            System.getenv("LOCAL_AFDIAN_CREATOR_USER_ID") ?: invalid(),
            System.getenv("LOCAL_AFDIAN_API_TOKEN") ?: invalid())
    }

    private fun readEvent(value: String): SyntheticMappedSupporterEvent {
        val path = Path.of(value)
        if (!path.isAbsolute || !Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) invalid()
        val bytes = Files.newByteChannel(path, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            Channels.newInputStream(channel).use { it.readNBytes(maxEnvelopeBytes + 1) }
        }
        val envelope = json.decodeJson(bytes, maxEnvelopeBytes)
        val fields = setOf("schemaVersion", "synthetic", "platform", "eventId", "expectedRecognitionVersion", "rawPayloadBase64", "recognition")
        if (!envelope.isObject || envelope.properties().map { it.key }.toSet() != fields ||
            exactInteger(envelope.get("schemaVersion")) != 1L ||
            envelope.get("synthetic")?.isBoolean != true || !envelope.get("synthetic").booleanValue()) invalid()
        val selectedPlatform = platform(text(envelope, "platform"))
        val key = eventKey(selectedPlatform, text(envelope, "eventId"))
        val expected = exactInteger(envelope.get("expectedRecognitionVersion"))
        if (expected < 0L) invalid()
        val payload = base64(text(envelope, "rawPayloadBase64"), maxPayloadBytes)
        val recognition = envelope.get("recognition")
        if (recognition?.isObject != true || json.project(recognition).platform != selectedPlatform.wireName) invalid()
        validateStrings(recognition)
        val mapping = json.encode(recognition)
        if (mapping.size > maxMappingBytes) invalid()
        return SyntheticMappedSupporterEvent(key, payload, mapping.toString(Charsets.UTF_8), expected)
    }

    private fun exactInteger(value: JsonNode?): Long {
        if (value?.isIntegralNumber != true) invalid()
        return json.exactLong(value)
    }

    private fun platform(value: String): SupporterPlatform =
        SupporterPlatform.entries.firstOrNull { it.wireName == value } ?: invalid()

    private fun eventKey(platform: SupporterPlatform, id: String): SupporterEventKey {
        val bytes = utf8(id)
        if (bytes.isEmpty() || bytes.size > maxEventIdBytes) invalid()
        val encoded = "event#${platform.wireName}#" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        if (encoded.toByteArray(Charsets.UTF_8).size > 1024) invalid()
        return SupporterEventKey(platform, id)
    }

    private fun base64(value: String, maxBytes: Int): ByteArray {
        if (value.length > 4 * ((maxBytes + 2) / 3)) invalid()
        val bytes = Base64.getDecoder().decode(value)
        if (bytes.size > maxBytes || Base64.getEncoder().encodeToString(bytes) != value) invalid()
        return bytes
    }

    private fun text(node: JsonNode, name: String): String {
        val value = node.get(name)
        if (value?.isString != true) invalid()
        return value.stringValue()
    }

    private fun utf8(value: String): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(encoded.remaining()).also { encoded.get(it) }
    }

    /** JSON escapes must not silently repair an unpaired UTF-16 surrogate. */
    private fun validateStrings(root: JsonNode) {
        val pending = ArrayDeque<JsonNode>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            when {
                node.isString -> utf8(node.stringValue())
                node.isObject -> node.properties().forEach { utf8(it.key); pending.add(it.value) }
                node.isArray -> node.forEach { pending.add(it) }
            }
        }
    }

    private fun success(outcome: String, receipt: SupporterEventReceipt): Result {
        val value = json.mapper.createObjectNode().put("platform", receipt.key.platform.wireName)
            .put("eventId", receipt.key.eventId).put("rawPayloadSha256", receipt.rawPayloadSha256)
            .put("state", receipt.state.name)
        receipt.recognitionVersion?.let { value.put("recognitionVersion", it) } ?: value.putNull("recognitionVersion")
        receipt.catalogVersion?.let { value.put("catalogVersion", it) } ?: value.putNull("catalogVersion")
        return Result(0, scope().put("outcome", outcome).set("receipt", value))
    }

    private fun processingResult(processed: KofiPendingProcessingPage): Result {
        val page = processed.discovery
        val results = json.mapper.createArrayNode()
        for (result in processed.results) {
            val candidate = result.candidate
            val value = json.mapper.createObjectNode().put("platform", candidate.key.platform.wireName)
                .put("eventId", candidate.key.eventId).put("rawPayloadSha256", candidate.rawPayloadSha256)
                .put("outcome", result.outcome.name).put("originalReceiptValidated", result.originalReceiptValidated)
            val observed = result.recovery
            if (observed == null) {
                value.putNull("receipt").putNull("recovery")
            } else {
                value.set("receipt", success("RECEIPT_LOCAL", observed.receipt).body.get("receipt"))
                value.set("recovery", json.mapper.createObjectNode()
                    .put("state", observed.state.name).put("attemptCount", observed.attemptCount))
            }
            results.add(value)
        }
        val body = scope().put("outcome", "KOFI_PENDING_PROCESSED_LOCAL").put("platform", page.platform.wireName)
            .put("evaluatedCount", page.evaluatedCount).put("returnedCount", page.returnedCount)
            .put("queryCount", page.queryCount).put("endOfPass", page.endOfPass).put("absenceProvesRollback", false)
        page.continuation?.let { body.put("continuation", it) } ?: body.putNull("continuation")
        body.set("results", results)
        // A separate byte cap, not the already-finished discovery clock. With
        // at most10 bounded keys and fixed safe fields this remains bounded.
        // Unexpected output failure after effects must not imply their rollback.
        if (json.encode(body).size > SupporterPendingLimits.maxPageEncodedBytes) throw SupporterStoreUnconfirmedException()
        val code = when {
            processed.results.any { it.outcome == KofiPendingOutcome.UNCONFIRMED } -> 2
            processed.results.any { it.outcome == KofiPendingOutcome.UNAVAILABLE } -> 4
            processed.results.any { it.outcome == KofiPendingOutcome.CONFLICT } -> 3
            else -> 0
        }
        return Result(code, body)
    }

    private fun processingResult(processed: AfdianPendingProcessingPage): Result {
        val page = processed.discovery
        val results = json.mapper.createArrayNode()
        for (result in processed.results) {
            val candidate = result.candidate
            val value = json.mapper.createObjectNode().put("platform", candidate.key.platform.wireName)
                .put("eventId", candidate.key.eventId).put("rawPayloadSha256", candidate.rawPayloadSha256)
                .put("outcome", result.outcome.name).put("originalIngressValidated", result.originalIngressValidated)
            val verification = result.verification
            if (verification == null) value.putNull("verification")
            else value.set("verification", verificationView(verification))
            val recovery = result.recovery
            if (recovery == null) value.putNull("recovery")
            else value.set("recovery", json.mapper.createObjectNode()
                .put("state", recovery.state.name).put("attemptCount", recovery.attemptCount))
            val receipt = result.receipt
            if (receipt == null) value.putNull("receipt")
            else value.set("receipt", success("RECEIPT_LOCAL", receipt).body.get("receipt"))
            results.add(value)
        }
        val body = scope().put("outcome", "AFDIAN_PENDING_PROCESSING_LOCAL").put("platform", page.platform.wireName)
            .put("evaluatedCount", page.evaluatedCount).put("returnedCount", page.returnedCount)
            .put("queryCount", page.queryCount).put("endOfPass", page.endOfPass).put("absenceProvesRollback", false)
        page.continuation?.let { body.put("continuation", it) } ?: body.putNull("continuation")
        body.set("results", results)
        // Effects have already happened. Output failure is unconfirmed, never rollback.
        if (json.encode(body).size > SupporterPendingLimits.maxPageEncodedBytes) throw SupporterStoreUnconfirmedException()
        val code = when {
            processed.results.any { it.outcome == AfdianPendingOutcome.UNCONFIRMED } -> 2
            processed.results.any { it.outcome == AfdianPendingOutcome.UNAVAILABLE } -> 4
            processed.results.any { it.outcome == AfdianPendingOutcome.CONFLICT } -> 3
            else -> 0
        }
        return Result(code, body)
    }

    private fun scope(): ObjectNode = json.mapper.createObjectNode()
            .put("synthetic", true)
            .put("authorization", "NONE_LOCAL_REHEARSAL")
            .put("cloudDurabilityProven", false)
            .put("paidWorkAuthorized", false)

    private inline fun <T> input(operation: () -> T): T = try { operation() }
    catch (_: Exception) { invalid() }
    private fun invalid(): Nothing = throw InvalidCommand()
}
