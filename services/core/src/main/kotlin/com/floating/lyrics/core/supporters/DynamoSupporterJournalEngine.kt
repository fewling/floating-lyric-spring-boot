package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Base64
import java.util.UUID
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck
import software.amazon.awssdk.services.dynamodb.model.Get
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.TransactGetItem
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import tools.jackson.databind.node.ObjectNode

/** Shared journal mechanics. Phase-specific adapters supply real typed receipt bindings. Caller owns the client. */
internal class DynamoSupporterJournalEngine(
    private val client: DynamoDbClient,
    private val settings: SupporterDynamoSettings,
    private val phase: SupporterJournalPhase,
    private val mappedItemFactory: ((SyntheticMappedSupporterEvent) -> Map<String, AttributeValue>)? = null,
) {
    private val headKind get() = "${phase.kindPrefix}-head-v1"
    private val runKind get() = "${phase.kindPrefix}-run-v1"
    private val attemptKind get() = "${phase.kindPrefix}-attempt-v1"
    private val replayKind get() = "${phase.kindPrefix}-replay-v1"
    private val commonFields get() = if (phase.publication) publicationCommonFields else publicationCommonFields - "expectedWriterEpoch"
    private val replayAckFields get() = if (phase.publication) publicationReplayAckFields else publicationReplayAckFields - "expectedWriterEpoch"
    private val optionalFields get() = if (phase.publication) publicationOptionalFields else publicationOptionalFields + "mappingDeclarationSha256"
    private val completedFields get() = if (phase.publication) setOf("recognitionVersion", "catalogVersion") else setOf("mappingDeclarationSha256")
    fun read(receipt: SupporterJournalReceipt): SupporterJournalSnapshot? = available {
        validateReceipt(receipt)
        val selected = client.getItem(GetItemRequest.builder().tableName(settings.inboxTable)
            .key(key(headKey(receipt.key))).consistentRead(true).build()).item()
        if (selected.isEmpty()) return@available null
        val head = decode(selected, headKind, headKey(receipt.key), receipt)
        val keys = rowKeys(head).map { it.second }
        val rows = client.transactGetItems(TransactGetItemsRequest.builder().transactItems(keys.map {
            TransactGetItem.builder().get(Get.builder().tableName(settings.inboxTable).key(key(it)).build()).build()
        }).build()).responses()
        if (rows.size != keys.size) unavailable()
        val confirmed = decode(rows[0].item(), headKind, keys[0], receipt)
        if (confirmed != head) unconfirmed()
        if (decode(rows[1].item(), runKind, keys[1], receipt) != head ||
            (keys.size == 3 && decode(rows[2].item(), attemptKind, keys[2], receipt) != head)) unavailable()
        head
    }

    fun readReplay(
        receipt: SupporterJournalReceipt,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayAcknowledgement? = available {
        validateReceipt(receipt)
        SupporterRecoveryPolicy.validateReplayRequest(expectedRecoveryRevision, replayRequestId)
        val item = client.getItem(GetItemRequest.builder().tableName(settings.inboxTable)
            .key(key(replayKey(replayRequestId))).consistentRead(true).build()).item()
        if (item.isEmpty()) return@available null
        decodeReplay(item, receipt, expectedRecoveryRevision, replayRequestId)
    }

    /** A new observation is admitted only while the exact old conflict remains durable. */
    fun receiveAfdianReconciliation(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        parent: Map<String, AttributeValue>,
        observation: Map<String, AttributeValue>,
    ): Unit = available {
        if (!phase.publication || receipt.key.platform != SupporterPlatform.AFDIAN ||
            receipt.state != SupporterJournalReceiptState.PENDING) conflict()
        validateBinding(snapshot, receipt)
        if (snapshot.state != SupporterRecoveryState.QUARANTINED || snapshot.reasonCode != SupporterJournalReason.CONFLICT) conflict()
        validateReconciliationMappedItem(parent, receipt.key, receipt.rawPayloadSha256, allowPlan = true)
        val observedKey = SupporterEventKey(SupporterPlatform.AFDIAN, text(observation, "eventId"))
        if (observedKey == receipt.key) conflict()
        validateReconciliationMappedItem(observation, observedKey, text(observation, "rawPayloadSha256"), allowPlan = false)
        verifyWriterEpoch(snapshot.expectedWriterEpoch)
        val recorded = items(snapshot)
        if (recorded.size != 3) unavailable()
        val actions = listOf(
            absentPut(observation),
            TransactWriteItem.builder().conditionCheck(reconciliationParentFence(receipt, parent)).build(),
        ) + recorded.map { TransactWriteItem.builder().conditionCheck(metadataFence(it)).build() } +
            TransactWriteItem.builder().conditionCheck(catalogEpochFence(checkNotNull(snapshot.expectedWriterEpoch))).build()
        boundedReconciliationTransaction(parent, observation, recorded, actions)
        try {
            // A UUID-derived fixed request token would pin a possibly different
            // pre-persistence provider proposal. The absent put is the authority.
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // Caller strongly reads the exact typed observation, not this parent,
            // before acknowledging intake. No missing read is called rollback.
        }
        Unit
    }

    fun replay(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayAcknowledgement = available {
        SupporterRecoveryPolicy.validateReplayRequest(expectedRecoveryRevision, replayRequestId)
        // Duplicate declarations survive head advancement, application and epoch changes.
        readReplay(receipt, expectedRecoveryRevision, replayRequestId)?.let { return@available it }
        validateBinding(snapshot, receipt)
        if (snapshot.state != SupporterRecoveryState.QUARANTINED || snapshot.revision != expectedRecoveryRevision ||
            receipt.state != SupporterJournalReceiptState.PENDING) conflict()
        verifyWriterEpoch(snapshot.expectedWriterEpoch)
        val nextRevision = add(snapshot.revision, 1L)
        replayHeadroom(nextRevision)
        val pending = SupporterJournalSnapshot(receipt.key, receipt.rawPayloadSha256,
            SupporterRecoveryState.PENDING, nextRevision, UUID.randomUUID().toString(), null, 0L,
            snapshot.expectedWriterEpoch, null, previousRunId = snapshot.runId,
            runBaseRevision = nextRevision, replayRequestId = replayRequestId)
        val acknowledgement = SupporterRecoveryReplayAcknowledgement(replayRequestId, expectedRecoveryRevision,
            nextRevision, pending.runId)
        val oldItems = items(snapshot)
        val nextItems = items(pending)
        val recorded = replayItem(receipt, acknowledgement, snapshot)
        val actions = listOfNotNull(
            conditionalPut(nextItems[0], oldItems[0]),
            absentPut(nextItems[1]),
            absentPut(recorded),
            TransactWriteItem.builder().conditionCheck(metadataFence(oldItems[1])).build(),
            TransactWriteItem.builder().conditionCheck(metadataFence(oldItems[2])).build(),
            TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build(),
            catalogEpochAction(snapshot.expectedWriterEpoch),
        )
        boundedTransaction(nextItems + oldItems + listOfNotNull(recorded), actions.size, catalogHead = true, replay = true)
        try {
            // The old run and last attempt are only checked, never rewritten.
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // Only an exact immutable declaration readback acknowledges a replay.
        }
        readReplay(receipt, expectedRecoveryRevision, replayRequestId) ?: unconfirmed()
    }

    fun admit(
        receipt: SupporterJournalReceipt,
        expectedWriterEpoch: Long?,
        now: Instant,
    ): SupporterJournalAdmission = available {
        validateReceipt(receipt)
        if (receipt.state != SupporterJournalReceiptState.PENDING || !validWriterEpoch(expectedWriterEpoch)) conflict()
        verifyWriterEpoch(expectedWriterEpoch)
        val at = admissionTime(now)
        val proposed = SupporterJournalSnapshot(receipt.key, receipt.rawPayloadSha256,
            SupporterRecoveryState.RUNNING, 1L, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            1L, expectedWriterEpoch, at)
        val items = items(proposed)
        val actions = items.map { item ->
            TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(item)
                .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build()
        } + listOfNotNull(
            TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build(),
            catalogEpochAction(expectedWriterEpoch),
        )
        boundedTransaction(items, actions.size, catalogHead = true)
        try {
            // The initial head CAS consumes 0 -> 1 atomically with both audit rows.
            // A competing or late identical admission cannot consume another slot.
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // Exact durable readback, never absence, establishes ownership below.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        SupporterJournalAdmission(confirmed, confirmed == proposed)
    }

    fun admitRetry(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        now: Instant,
    ): SupporterJournalAdmission = available {
        validateBinding(snapshot, receipt)
        if ((snapshot.state != SupporterRecoveryState.BACKOFF && snapshot.state != SupporterRecoveryState.RUNNING) ||
            receipt.state != SupporterJournalReceiptState.PENDING ||
            snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) conflict()
        verifyWriterEpoch(snapshot.expectedWriterEpoch)
        val at = admissionTime(now)
        val expired = snapshot.state == SupporterRecoveryState.RUNNING
        val due = if (expired) SupporterRecoveryPolicy.reservationDeadline(checkNotNull(snapshot.admittedAtEpochMillis))
            else checkNotNull(snapshot.nextAttemptAtEpochMillis)
        if (at < due) conflict()
        // Expiry skips the old attempt's outcome phase without inventing one.
        val proposed = snapshot.copy(state = SupporterRecoveryState.RUNNING,
            revision = add(snapshot.revision, if (expired) 2L else 1L),
            attemptId = UUID.randomUUID().toString(), previousAttemptId = snapshot.attemptId,
            attemptCount = add(snapshot.attemptCount, 1L), admittedAtEpochMillis = at,
            reasonCode = null, backoffAtEpochMillis = null, nextAttemptAtEpochMillis = null)
        val oldItems = items(snapshot)
        val nextItems = items(proposed)
        val actions = nextItems.take(2).zip(oldItems.take(2)).map { (next, old) -> conditionalPut(next, old) } + listOfNotNull(
            TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(nextItems[2])
                .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build(),
            TransactWriteItem.builder().conditionCheck(metadataFence(oldItems[2])).build(),
            TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build(),
            catalogEpochAction(snapshot.expectedWriterEpoch),
        )
        boundedTransaction(nextItems + oldItems, actions.size, catalogHead = true)
        try {
            // Advance head/run, append the next attempt, and only condition-check
            // the old attempt. Its terminal history is never rewritten here.
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // An old read cannot refund an admission which may still commit.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        if (confirmed == snapshot) unconfirmed()
        SupporterJournalAdmission(confirmed, confirmed == proposed)
    }

    fun admitPending(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        now: Instant,
    ): SupporterJournalAdmission = available {
        validateBinding(snapshot, receipt)
        if (snapshot.state != SupporterRecoveryState.PENDING || receipt.state != SupporterJournalReceiptState.PENDING) conflict()
        verifyWriterEpoch(snapshot.expectedWriterEpoch)
        val at = admissionTime(now)
        val proposed = snapshot.copy(state = SupporterRecoveryState.RUNNING, revision = add(snapshot.revision, 1L),
            attemptId = UUID.randomUUID().toString(), attemptCount = 1L,
            admittedAtEpochMillis = at)
        val oldItems = items(snapshot)
        val nextItems = items(proposed)
        val actions = nextItems.take(2).zip(oldItems).map { (next, old) -> conditionalPut(next, old) } + listOfNotNull(
            absentPut(nextItems[2]),
            TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build(),
            catalogEpochAction(snapshot.expectedWriterEpoch),
        )
        boundedTransaction(nextItems + oldItems, actions.size, catalogHead = true)
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // A lost admission acknowledgement still consumes its durable slot.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        if (confirmed == snapshot) unconfirmed()
        SupporterJournalAdmission(confirmed, confirmed == proposed)
    }

    fun backoff(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        now: Instant,
    ): SupporterJournalSnapshot = available {
        validateBinding(snapshot, receipt)
        if (snapshot.state != SupporterRecoveryState.RUNNING || receipt.state != SupporterJournalReceiptState.PENDING ||
            snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) conflict()
        val at = SupporterRecoveryPolicy.epochMillis(now)
        if (at < checkNotNull(snapshot.admittedAtEpochMillis)) unavailable()
        val scheduled = snapshot.copy(state = SupporterRecoveryState.BACKOFF, revision = add(snapshot.revision, 1L),
            reasonCode = SupporterJournalReason.UNCONFIRMED, backoffAtEpochMillis = at,
            nextAttemptAtEpochMillis = add(at, SupporterRecoveryPolicy.delayMillis(snapshot.attemptCount)))
        transition(snapshot, scheduled, receipt)
    }

    fun quarantine(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
        now: Instant,
        reason: SupporterJournalReason,
    ): SupporterJournalSnapshot = available {
        validateBinding(snapshot, receipt)
        if (snapshot.state != SupporterRecoveryState.RUNNING || receipt.state != SupporterJournalReceiptState.PENDING) conflict()
        val kind = when (reason) {
            SupporterJournalReason.UNCONFIRMED -> {
                if (snapshot.attemptCount != SupporterRecoveryPolicy.maxAttempts) conflict()
                phase.exhaustedAlertKind
            }
            SupporterJournalReason.CONFLICT -> phase.conflictAlertKind
        }
        val at = SupporterRecoveryPolicy.epochMillis(now)
        if (at < checkNotNull(snapshot.admittedAtEpochMillis)) unavailable()
        val quarantined = snapshot.copy(state = SupporterRecoveryState.QUARANTINED,
            revision = add(snapshot.revision, 1L), reasonCode = reason,
            quarantinedAtEpochMillis = at, alert = SupporterJournalAlert(
                kind, SupporterRecoveryAlert.localJournalOnly))
        transition(snapshot, quarantined, receipt)
    }

    fun complete(
        snapshot: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
    ): SupporterJournalSnapshot = available {
        validateBinding(snapshot, receipt)
        if (receipt.state != SupporterJournalReceiptState.COMPLETE) conflict()
        if (snapshot.state == SupporterRecoveryState.APPLIED) {
            if (snapshot.recognitionVersion != receipt.recognitionVersion || snapshot.catalogVersion != receipt.catalogVersion ||
                snapshot.mappingDeclarationSha256 != receipt.mappingDeclarationSha256) conflict()
            return@available snapshot
        }
        // Publication can observe an independently APPLIED original receipt.
        // Verification creates the handoff itself, so only an unchanged RUNNING claim owns it.
        if (!phase.publication && snapshot.state != SupporterRecoveryState.RUNNING) conflict()
        val completed = snapshot.copy(state = SupporterRecoveryState.APPLIED,
            revision = add(snapshot.revision, 1L), recognitionVersion = receipt.recognitionVersion,
            catalogVersion = receipt.catalogVersion, mappingDeclarationSha256 = receipt.mappingDeclarationSha256)
        transition(snapshot, completed, receipt)
    }

    private fun transition(
        snapshot: SupporterJournalSnapshot,
        target: SupporterJournalSnapshot,
        receipt: SupporterJournalReceipt,
    ): SupporterJournalSnapshot {
        val oldItems = items(snapshot)
        val nextItems = items(target)
        val actions = nextItems.zip(oldItems).map { (next, old) -> conditionalPut(next, old) } +
            eventAction(receipt)
        val eventBudget = if (!phase.publication && receipt.state == SupporterJournalReceiptState.COMPLETE) {
            // The exact raw-byte comparison is part of the handoff condition, not omitted from its budget.
            val completedItem = checkNotNull(receipt.completionItem)
            wireBytes(completedItem) + wireBytes(mapOf("rawPayload" to checkNotNull(completedItem["rawPayload"]))) + 4096
        } else 327_680
        boundedTransaction(nextItems + oldItems, actions.size, eventBudget = eventBudget)
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // A competing outcome or discarded acknowledgement is read back.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        if (confirmed != target) unconfirmed()
        return confirmed
    }

    fun completeVerification(
        snapshot: SupporterJournalSnapshot,
        identity: SupporterHintIdentity,
        event: SyntheticMappedSupporterEvent,
    ): SupporterJournalSnapshot = available {
        if (phase.publication) unavailable()
        if (event.key != identity.key || digest(event.rawPayloadBytes()) != identity.rawPayloadSha256) conflict()
        val item = (mappedItemFactory ?: throw SupportersUnavailableException())(event)
        val declaration = SupporterVerificationDeclaration.sha256(text(item, "mappingSha256"), number(item, "expectedRecognitionVersion"))
        val binding = SupporterJournalReceipt(identity.key, identity.rawPayloadSha256,
            SupporterJournalReceiptState.COMPLETE, mappingDeclarationSha256 = declaration, completionItem = item)
        complete(snapshot, binding)
    }

    private fun validWriterEpoch(epoch: Long?): Boolean = if (phase.publication) (epoch ?: 0L) >= 1L else epoch == null

    private fun validCompletion(snapshot: SupporterJournalSnapshot): Boolean = if (phase.publication) {
        (snapshot.recognitionVersion ?: 0L) >= 1L && (snapshot.catalogVersion ?: 0L) >= 1L &&
            snapshot.mappingDeclarationSha256 == null
    } else snapshot.recognitionVersion == null && snapshot.catalogVersion == null &&
        snapshot.mappingDeclarationSha256?.matches(digestPattern) == true

    private fun catalogEpochAction(epoch: Long?): TransactWriteItem? = if (phase.publication) {
        TransactWriteItem.builder().conditionCheck(catalogEpochFence(checkNotNull(epoch))).build()
    } else null

    private fun eventAction(receipt: SupporterJournalReceipt): TransactWriteItem {
        val fence = eventFence(receipt)
        if (phase.publication || receipt.state != SupporterJournalReceiptState.COMPLETE) {
            return TransactWriteItem.builder().conditionCheck(fence).build()
        }
        val mapped = receipt.completionItem ?: unavailable()
        // Do not replace changed raw bytes or an already mapped original row.
        val names = fence.expressionAttributeNames() + mapOf("#raw" to "rawPayload", "#mapping" to "mappingDeclaration",
            "#mappingDigest" to "mappingSha256", "#expected" to "expectedRecognitionVersion", "#plan" to "publicationPlan")
        val values = fence.expressionAttributeValues() + (":raw" to checkNotNull(mapped["rawPayload"]))
        val condition = fence.conditionExpression() + " AND #raw = :raw AND attribute_not_exists(#mapping)" +
            " AND attribute_not_exists(#mappingDigest) AND attribute_not_exists(#expected) AND attribute_not_exists(#plan)"
        return TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(mapped)
            .conditionExpression(condition).expressionAttributeNames(names).expressionAttributeValues(values).build()).build()
    }

    private fun validateMappedItem(item: Map<String, AttributeValue>, receipt: SupporterJournalReceipt) {
        val fields = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload", "rawPayloadSha256",
            "mappingDeclaration", "mappingSha256", "expectedRecognitionVersion", "receiptState")
        if (item.keys != fields || wireBytes(item) > 327_680 || text(item, "pk") != settings.namespace ||
            text(item, "sk") != eventKey(receipt.key) || text(item, "kind") != "supporter-event-v1" ||
            text(item, "platform") != receipt.key.platform.wireName || text(item, "eventId") != receipt.key.eventId ||
            text(item, "rawPayloadSha256") != receipt.rawPayloadSha256 || text(item, "receiptState") != "RECEIVED") unavailable()
        val payload = item["rawPayload"]?.b()?.asByteArray() ?: unavailable()
        val mapping = item["mappingDeclaration"]?.b()?.asByteArray() ?: unavailable()
        if (payload.size > 65_536 || mapping.size > 131_072 || digest(payload) != receipt.rawPayloadSha256 ||
            digest(mapping) != text(item, "mappingSha256")) unavailable()
        if (SupporterVerificationDeclaration.sha256(text(item, "mappingSha256"), number(item, "expectedRecognitionVersion")) !=
            receipt.mappingDeclarationSha256) conflict()
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private data class Comparison(val expression: String, val names: Map<String, String>,
                                  val values: Map<String, AttributeValue>)

    private fun comparison(old: Map<String, AttributeValue>): Comparison {
        val aliases = old.keys.filterNot { it == "pk" || it == "sk" }
            .mapIndexed { index, name -> "#a$index" to name }.toMap().toMutableMap()
        val values = aliases.entries.associate { (alias, name) -> ":${alias.drop(1)}" to checkNotNull(old[name]) }
        val present = aliases.keys.map { "$it = :${it.drop(1)}" }
        val absent = optionalFields.filterNot { old.containsKey(it) }.mapIndexed { index, name ->
            val alias = "#missing$index"
            aliases[alias] = name
            "attribute_not_exists($alias)"
        }
        return Comparison((present + absent).joinToString(" AND "), aliases, values)
    }

    private fun conditionalPut(next: Map<String, AttributeValue>, old: Map<String, AttributeValue>): TransactWriteItem {
        if (next["pk"] != old["pk"] || next["sk"] != old["sk"]) unavailable()
        val expected = comparison(old)
        return TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(next)
            .conditionExpression(expected.expression).expressionAttributeNames(expected.names)
            .expressionAttributeValues(expected.values).build()).build()
    }

    private fun absentPut(item: Map<String, AttributeValue>): TransactWriteItem = TransactWriteItem.builder()
        .put(Put.builder().tableName(settings.inboxTable).item(item)
            .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build()

    private fun metadataFence(item: Map<String, AttributeValue>): ConditionCheck {
        val expected = comparison(item)
        return ConditionCheck.builder().tableName(settings.inboxTable).key(key(text(item, "sk")))
            .conditionExpression(expected.expression).expressionAttributeNames(expected.names)
            .expressionAttributeValues(expected.values).build()
    }

    private fun rowKeys(snapshot: SupporterJournalSnapshot): List<Pair<String, String>> =
        listOf(headKind to headKey(snapshot.key), runKind to runKey(snapshot.runId)) +
            (snapshot.attemptId?.let { listOf(attemptKind to attemptKey(it)) } ?: emptyList())

    private fun items(snapshot: SupporterJournalSnapshot): List<Map<String, AttributeValue>> {
        validate(snapshot)
        return rowKeys(snapshot).map { (kind, sortKey) ->
            val item = linkedMapOf(
                "pk" to s(settings.namespace), "sk" to s(sortKey), "kind" to s(kind), "schemaVersion" to n(1L),
                "platform" to s(snapshot.key.platform.wireName), "eventId" to s(snapshot.key.eventId),
                "rawPayloadSha256" to s(snapshot.rawPayloadSha256), "state" to s(if (snapshot.state == SupporterRecoveryState.APPLIED) phase.completedLiteral else snapshot.state.name),
                "revision" to n(snapshot.revision), "runId" to s(snapshot.runId),
                "attemptCount" to n(snapshot.attemptCount),
            )
            snapshot.expectedWriterEpoch?.let { item["expectedWriterEpoch"] = n(it) }
            snapshot.attemptId?.let { item["attemptId"] = s(it) }
            snapshot.admittedAtEpochMillis?.let { item["admittedAtEpochMillis"] = n(it) }
            snapshot.previousRunId?.let {
                item["previousRunId"] = s(it)
                item["runBaseRevision"] = n(snapshot.runBaseRevision)
                item["replayRequestId"] = s(checkNotNull(snapshot.replayRequestId))
            }
            if (snapshot.state == SupporterRecoveryState.APPLIED) {
                if (phase.publication) {
                    item["recognitionVersion"] = n(checkNotNull(snapshot.recognitionVersion))
                    item["catalogVersion"] = n(checkNotNull(snapshot.catalogVersion))
                } else item["mappingDeclarationSha256"] = s(checkNotNull(snapshot.mappingDeclarationSha256))
            }
            snapshot.previousAttemptId?.let { item["previousAttemptId"] = s(it) }
            snapshot.reasonCode?.let { item["reasonCode"] = s(phase.reasonLiteral(it)) }
            snapshot.backoffAtEpochMillis?.let { item["backoffAtEpochMillis"] = n(it) }
            snapshot.nextAttemptAtEpochMillis?.let { item["nextAttemptAtEpochMillis"] = n(it) }
            snapshot.quarantinedAtEpochMillis?.let { item["quarantinedAtEpochMillis"] = n(it) }
            snapshot.alert?.let {
                item["alertKind"] = s(it.kind)
                item["alertDelivery"] = s(it.delivery)
            }
            if (wireBytes(item) > maxMetadataWireBytes) unavailable()
            item
        }
    }

    private fun replayItem(
        receipt: SupporterJournalReceipt,
        acknowledgement: SupporterRecoveryReplayAcknowledgement,
        previous: SupporterJournalSnapshot,
    ): Map<String, AttributeValue> {
        val item = linkedMapOf(
            "pk" to s(settings.namespace), "sk" to s(replayKey(acknowledgement.requestId)), "kind" to s(replayKind),
            "schemaVersion" to n(1L), "platform" to s(receipt.key.platform.wireName), "eventId" to s(receipt.key.eventId),
            "rawPayloadSha256" to s(receipt.rawPayloadSha256), "requestId" to s(acknowledgement.requestId),
            "fromRevision" to n(acknowledgement.fromRevision), "toRevision" to n(acknowledgement.toRevision),
            "newRunId" to s(acknowledgement.newRunId), "previousRunId" to s(previous.runId),
        )
        previous.expectedWriterEpoch?.let { item["expectedWriterEpoch"] = n(it) }
        if (wireBytes(item) > maxMetadataWireBytes) unavailable()
        return item
    }

    private fun decodeReplay(
        item: Map<String, AttributeValue>,
        receipt: SupporterJournalReceipt,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayAcknowledgement {
        if (item.keys != replayAckFields || wireBytes(item) > maxMetadataWireBytes ||
            text(item, "pk") != settings.namespace || text(item, "sk") != replayKey(replayRequestId) ||
            text(item, "kind") != replayKind || number(item, "schemaVersion") != 1L ||
            text(item, "requestId") != replayRequestId) unavailable()
        val from = number(item, "fromRevision")
        val to = number(item, "toRevision")
        val run = text(item, "newRunId")
        val previous = text(item, "previousRunId")
        if (from < 1L || to != add(from, 1L) || !run.matches(uuidPattern) || !previous.matches(uuidPattern) ||
            run == previous || (phase.publication && number(item, "expectedWriterEpoch") < 1L) ||
            !text(item, "rawPayloadSha256").matches(digestPattern)) unavailable()
        replayHeadroom(to)
        if (from != expectedRecoveryRevision || text(item, "platform") != receipt.key.platform.wireName ||
            text(item, "eventId") != receipt.key.eventId || text(item, "rawPayloadSha256") != receipt.rawPayloadSha256) conflict()
        return SupporterRecoveryReplayAcknowledgement(replayRequestId, from, to, run)
    }

    private fun decode(
        item: Map<String, AttributeValue>,
        kind: String,
        sortKey: String,
        receipt: SupporterJournalReceipt,
    ): SupporterJournalSnapshot {
        val state = when (text(item, "state")) {
            "PENDING" -> SupporterRecoveryState.PENDING
            "RUNNING" -> SupporterRecoveryState.RUNNING
            "BACKOFF" -> SupporterRecoveryState.BACKOFF
            "QUARANTINED" -> SupporterRecoveryState.QUARANTINED
            phase.completedLiteral -> SupporterRecoveryState.APPLIED
            else -> unavailable()
        }
        val count = number(item, "attemptCount")
        if (count !in 0L..SupporterRecoveryPolicy.maxAttempts) unavailable()
        val revision = number(item, "revision")
        val replayed = item.containsKey("previousRunId")
        val base = if (replayed) number(item, "runBaseRevision") else 0L
        val appliedHistory = count > 0L && state == SupporterRecoveryState.APPLIED &&
            revision == add(add(base, Math.multiplyExact(count, 2L)), 1L)
        val hasQuarantine = state == SupporterRecoveryState.QUARANTINED ||
            (appliedHistory && item.containsKey("quarantinedAtEpochMillis"))
        val hasBackoff = state == SupporterRecoveryState.BACKOFF || (appliedHistory && !hasQuarantine)
        val fields = commonFields +
            (if (count > 0L) attemptFields else emptySet()) +
            (if (replayed) replayRunFields else emptySet()) +
            (if (count > 1L) setOf("previousAttemptId") else emptySet()) +
            (if (state == SupporterRecoveryState.APPLIED) completedFields else emptySet()) +
            (if (hasBackoff) backoffFields else emptySet()) +
            (if (hasQuarantine) quarantineFields else emptySet())
        if (item.keys != fields || wireBytes(item) > maxMetadataWireBytes || text(item, "pk") != settings.namespace ||
            text(item, "sk") != sortKey || text(item, "kind") != kind || number(item, "schemaVersion") != 1L ||
            text(item, "platform") != receipt.key.platform.wireName || text(item, "eventId") != receipt.key.eventId ||
            text(item, "rawPayloadSha256") != receipt.rawPayloadSha256) unavailable()
        val reason = if (hasBackoff || hasQuarantine) when (text(item, "reasonCode")) {
            phase.reasonLiteral(SupporterJournalReason.UNCONFIRMED) -> SupporterJournalReason.UNCONFIRMED
            phase.reasonLiteral(SupporterJournalReason.CONFLICT) -> SupporterJournalReason.CONFLICT
            else -> unavailable()
        } else null
        return SupporterJournalSnapshot(receipt.key, receipt.rawPayloadSha256, state, revision,
            text(item, "runId"), if (count > 0L) text(item, "attemptId") else null, count, if (phase.publication) number(item, "expectedWriterEpoch") else null,
            if (count > 0L) number(item, "admittedAtEpochMillis") else null,
            if (state == SupporterRecoveryState.APPLIED && phase.publication) number(item, "recognitionVersion") else null,
            if (state == SupporterRecoveryState.APPLIED && phase.publication) number(item, "catalogVersion") else null,
            if (count > 1L) text(item, "previousAttemptId") else null, reason,
            if (hasBackoff) number(item, "backoffAtEpochMillis") else null,
            if (hasBackoff) number(item, "nextAttemptAtEpochMillis") else null,
            if (hasQuarantine) SupporterJournalAlert(text(item, "alertKind"), text(item, "alertDelivery")) else null,
            if (hasQuarantine) number(item, "quarantinedAtEpochMillis") else null,
            if (replayed) text(item, "previousRunId") else null, base,
            if (replayed) text(item, "replayRequestId") else null,
            if (state == SupporterRecoveryState.APPLIED && !phase.publication) text(item, "mappingDeclarationSha256") else null).also(::validate)
    }

    private fun validate(snapshot: SupporterJournalSnapshot) {
        headKey(snapshot.key)
        if (!snapshot.rawPayloadSha256.matches(digestPattern) || !snapshot.runId.matches(uuidPattern) ||
            snapshot.attemptCount !in 0L..SupporterRecoveryPolicy.maxAttempts || !validWriterEpoch(snapshot.expectedWriterEpoch)) unavailable()
        if (snapshot.state != SupporterRecoveryState.APPLIED && snapshot.mappingDeclarationSha256 != null) unavailable()
        if (!phase.publication && snapshot.state == SupporterRecoveryState.APPLIED && snapshot.attemptCount == 0L) unavailable()
        if (snapshot.previousRunId == null) {
            if (snapshot.runBaseRevision != 0L || snapshot.replayRequestId != null) unavailable()
        } else if (!snapshot.previousRunId.matches(uuidPattern) || snapshot.previousRunId == snapshot.runId ||
            snapshot.runBaseRevision < 1L || snapshot.replayRequestId?.matches(uuidPattern) != true) unavailable()
        if (snapshot.previousRunId != null) replayHeadroom(snapshot.runBaseRevision)
        if (snapshot.attemptCount == 0L) {
            if (snapshot.previousRunId == null || snapshot.attemptId != null || snapshot.admittedAtEpochMillis != null ||
                snapshot.previousAttemptId != null || snapshot.reasonCode != null || snapshot.backoffAtEpochMillis != null ||
                snapshot.nextAttemptAtEpochMillis != null || snapshot.alert != null || snapshot.quarantinedAtEpochMillis != null) unavailable()
            when (snapshot.state) {
                SupporterRecoveryState.PENDING -> if (snapshot.revision != snapshot.runBaseRevision ||
                    snapshot.recognitionVersion != null || snapshot.catalogVersion != null) unavailable()
                SupporterRecoveryState.APPLIED -> if (snapshot.revision != add(snapshot.runBaseRevision, 1L) ||
                    !validCompletion(snapshot)) unavailable()
                else -> unavailable()
            }
            return
        }
        if (snapshot.attemptId?.matches(uuidPattern) != true || (snapshot.admittedAtEpochMillis ?: -1L) < 0L) unavailable()
        if (snapshot.attemptCount == 1L) {
            if (snapshot.previousAttemptId != null) unavailable()
        } else if (snapshot.previousAttemptId?.matches(uuidPattern) != true || snapshot.previousAttemptId == snapshot.attemptId) unavailable()
        val terminalRevision = add(snapshot.runBaseRevision, Math.multiplyExact(snapshot.attemptCount, 2L))
        val hasBackoffTime = snapshot.backoffAtEpochMillis != null || snapshot.nextAttemptAtEpochMillis != null
        val hasQuarantine = snapshot.alert != null || snapshot.quarantinedAtEpochMillis != null
        if (!phase.publication && snapshot.state == SupporterRecoveryState.APPLIED &&
            (hasBackoffTime || hasQuarantine || snapshot.reasonCode != null)) unavailable()
        when (snapshot.state) {
            SupporterRecoveryState.RUNNING -> if (snapshot.revision != terminalRevision - 1L || hasBackoffTime ||
                hasQuarantine || snapshot.reasonCode != null ||
                snapshot.recognitionVersion != null || snapshot.catalogVersion != null) unavailable()
            SupporterRecoveryState.BACKOFF -> {
                if (snapshot.revision != terminalRevision || snapshot.recognitionVersion != null || snapshot.catalogVersion != null) unavailable()
                validateBackoff(snapshot)
            }
            SupporterRecoveryState.QUARANTINED -> {
                if (snapshot.revision != terminalRevision || snapshot.recognitionVersion != null || snapshot.catalogVersion != null) unavailable()
                validateQuarantine(snapshot)
            }
            SupporterRecoveryState.APPLIED -> {
                if (!validCompletion(snapshot)) unavailable()
                if (hasQuarantine) {
                    if (snapshot.revision != add(terminalRevision, 1L)) unavailable()
                    validateQuarantine(snapshot)
                } else if (hasBackoffTime || snapshot.reasonCode != null) {
                    if (snapshot.revision != add(terminalRevision, 1L)) unavailable()
                    validateBackoff(snapshot)
                } else if (snapshot.revision != terminalRevision) unavailable()
            }
            SupporterRecoveryState.UNCONFIRMED -> unavailable() // An observation, never a fabricated durable write outcome.
            SupporterRecoveryState.PENDING -> unavailable()
        }
    }

    private fun validateBackoff(snapshot: SupporterJournalSnapshot) {
        if (snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts ||
            snapshot.reasonCode != SupporterJournalReason.UNCONFIRMED ||
            snapshot.alert != null || snapshot.quarantinedAtEpochMillis != null) unavailable()
        val at = snapshot.backoffAtEpochMillis ?: unavailable()
        if (at < checkNotNull(snapshot.admittedAtEpochMillis) ||
            snapshot.nextAttemptAtEpochMillis != add(at, SupporterRecoveryPolicy.delayMillis(snapshot.attemptCount))) unavailable()
    }

    private fun validateQuarantine(snapshot: SupporterJournalSnapshot) {
        val kind = when (snapshot.reasonCode) {
            SupporterJournalReason.UNCONFIRMED -> {
                if (snapshot.attemptCount != SupporterRecoveryPolicy.maxAttempts) unavailable()
                phase.exhaustedAlertKind
            }
            SupporterJournalReason.CONFLICT -> phase.conflictAlertKind
            else -> unavailable()
        }
        val alert = snapshot.alert ?: unavailable()
        if (alert.kind != kind || alert.delivery != SupporterRecoveryAlert.localJournalOnly ||
            snapshot.backoffAtEpochMillis != null || snapshot.nextAttemptAtEpochMillis != null) unavailable()
        val at = snapshot.quarantinedAtEpochMillis ?: unavailable()
        if (at < checkNotNull(snapshot.admittedAtEpochMillis)) unavailable()
    }

    private fun validateBinding(snapshot: SupporterJournalSnapshot, receipt: SupporterJournalReceipt) {
        validateReceipt(receipt)
        validate(snapshot)
        if (receipt.key != snapshot.key || receipt.rawPayloadSha256 != snapshot.rawPayloadSha256) conflict()
    }

    private fun validateReceipt(receipt: SupporterJournalReceipt) {
        headKey(receipt.key)
        if (!receipt.rawPayloadSha256.matches(digestPattern) ||
            (!phase.publication && receipt.key.platform != SupporterPlatform.AFDIAN)) unavailable()
        when (receipt.state) {
            SupporterJournalReceiptState.PENDING -> if (receipt.recognitionVersion != null || receipt.catalogVersion != null ||
                receipt.mappingDeclarationSha256 != null || receipt.completionItem != null) unavailable()
            SupporterJournalReceiptState.COMPLETE -> if (phase.publication) {
                if ((receipt.recognitionVersion ?: 0L) < 1L || (receipt.catalogVersion ?: 0L) < 1L ||
                    receipt.mappingDeclarationSha256 != null || receipt.completionItem != null) unavailable()
            } else {
                if (receipt.recognitionVersion != null || receipt.catalogVersion != null ||
                    receipt.mappingDeclarationSha256?.matches(digestPattern) != true || receipt.completionItem == null) unavailable()
                validateMappedItem(receipt.completionItem, receipt)
            }
        }
    }

    private fun eventFence(receipt: SupporterJournalReceipt): ConditionCheck {
        val values = linkedMapOf(":kind" to s(if (phase.publication) "supporter-event-v1" else "supporter-authenticated-hint-v1"), ":platform" to s(receipt.key.platform.wireName),
            ":event" to s(receipt.key.eventId), ":digest" to s(receipt.rawPayloadSha256), ":state" to s(if (!phase.publication) "UNVERIFIED" else if (receipt.state == SupporterJournalReceiptState.COMPLETE) "APPLIED" else "RECEIVED"))
        val versions = if (phase.publication && receipt.state == SupporterJournalReceiptState.COMPLETE) {
            values[":recognition"] = n(checkNotNull(receipt.recognitionVersion))
            values[":catalog"] = n(checkNotNull(receipt.catalogVersion))
            "#recognition = :recognition AND #catalog = :catalog"
        } else "attribute_not_exists(#recognition) AND attribute_not_exists(#catalog)"
        return ConditionCheck.builder().tableName(settings.inboxTable).key(key(eventKey(receipt.key)))
            .conditionExpression("#kind = :kind AND #platform = :platform AND #event = :event AND #digest = :digest AND #state = :state AND $versions")
            .expressionAttributeNames(mapOf("#kind" to "kind", "#platform" to "platform", "#event" to "eventId",
                "#digest" to "rawPayloadSha256", "#state" to "receiptState", "#recognition" to "recognitionVersion",
                "#catalog" to "catalogVersion")).expressionAttributeValues(values).build()
    }

    private fun validateReconciliationMappedItem(
        item: Map<String, AttributeValue>,
        event: SupporterEventKey,
        rawDigest: String,
        allowPlan: Boolean,
    ) {
        val mandatory = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload", "rawPayloadSha256",
            "mappingDeclaration", "mappingSha256", "expectedRecognitionVersion", "receiptState")
        if (!item.keys.containsAll(mandatory) ||
            (item.keys - mandatory).any { !allowPlan || it != "publicationPlan" } || wireBytes(item) > 327_680 ||
            text(item, "pk") != settings.namespace || text(item, "sk") != eventKey(event) ||
            text(item, "kind") != "supporter-event-v1" || text(item, "platform") != SupporterPlatform.AFDIAN.wireName ||
            text(item, "eventId") != event.eventId || !rawDigest.matches(digestPattern) ||
            text(item, "rawPayloadSha256") != rawDigest || text(item, "receiptState") != "RECEIVED") unavailable()
        val payload = item["rawPayload"]?.b()?.asByteArray() ?: unavailable()
        val mapping = item["mappingDeclaration"]?.b()?.asByteArray() ?: unavailable()
        if (payload.size > 65_536 || mapping.size > 131_072 || digest(payload) != rawDigest ||
            digest(mapping) != text(item, "mappingSha256") || number(item, "expectedRecognitionVersion") < 0L ||
            (item.containsKey("publicationPlan") && item["publicationPlan"]?.b() == null)) unavailable()
    }

    private fun reconciliationParentFence(receipt: SupporterJournalReceipt, parent: Map<String, AttributeValue>): ConditionCheck {
        val original = eventFence(receipt)
        val names = original.expressionAttributeNames() + mapOf("#mappingDigest" to "mappingSha256",
            "#expectedRecognition" to "expectedRecognitionVersion", "#parentPlan" to "publicationPlan")
        val values = original.expressionAttributeValues().toMutableMap()
        values[":mappingDigest"] = checkNotNull(parent["mappingSha256"])
        values[":expectedRecognition"] = checkNotNull(parent["expectedRecognitionVersion"])
        val plan = parent["publicationPlan"]
        val planCondition = if (plan == null) "attribute_not_exists(#parentPlan)" else {
            values[":parentPlan"] = plan
            "#parentPlan = :parentPlan"
        }
        return original.toBuilder().conditionExpression(original.conditionExpression() +
            " AND #mappingDigest = :mappingDigest AND #expectedRecognition = :expectedRecognition AND $planCondition")
            .expressionAttributeNames(names).expressionAttributeValues(values).build()
    }

    /** Dedicated six-action shape; existing transition/replay bounds stay unchanged. */
    private fun boundedReconciliationTransaction(
        parent: Map<String, AttributeValue>,
        observation: Map<String, AttributeValue>,
        recorded: List<Map<String, AttributeValue>>,
        actions: List<TransactWriteItem>,
    ) {
        if (recorded.size != 3 || actions.size != 6) unavailable()
        val json = SupporterCatalogFormat.mapper
        val encodedActions = json.createArrayNode()
        for (action in actions) {
            val put = action.put()
            val condition = action.conditionCheck()
            if ((put == null) == (condition == null) || action.delete() != null || action.update() != null) unavailable()
            val body = json.createObjectNode()
            val table: String
            val expression: String
            val names: Map<String, String>
            val values: Map<String, AttributeValue>
            if (put != null) {
                table = put.tableName()
                expression = put.conditionExpression()
                names = put.expressionAttributeNames()
                values = put.expressionAttributeValues()
                body.set("Item", attributeJson(put.item()))
            } else {
                val check = checkNotNull(condition)
                table = check.tableName()
                expression = check.conditionExpression()
                names = check.expressionAttributeNames()
                values = check.expressionAttributeValues()
                body.set("Key", attributeJson(check.key()))
            }
            body.put("TableName", table).put("ConditionExpression", expression)
            if (names.isNotEmpty()) {
                val aliases = json.createObjectNode()
                for ((alias, name) in names) aliases.put(alias, name)
                body.set("ExpressionAttributeNames", aliases)
            }
            if (values.isNotEmpty()) body.set("ExpressionAttributeValues", attributeJson(values))
            val framed = json.createObjectNode()
            framed.set(if (put != null) "Put" else "ConditionCheck", body)
            encodedActions.add(framed)
        }
        val request = json.createObjectNode()
        request.set("TransactItems", encodedActions)
        // Count actual items plus their encoded actions, keys, conditions and
        // aliases; also reserve the maximal header and protocol/token overhead.
        val budget = (listOf(parent, observation) + recorded).sumOf { wireBytes(it).toLong() } +
            catalogHeadWireBound() + SupporterCatalogFormat.encode(request).size + 16_384L
        if (budget > 524_288L) unavailable()
    }

    /** Match the source-owned catalog header, using its existing transactional read shape. */

    private fun verifyWriterEpoch(expectedWriterEpoch: Long?) {
        if (!validWriterEpoch(expectedWriterEpoch)) conflict()
        if (!phase.publication) return
        val rows = client.transactGetItems(TransactGetItemsRequest.builder().transactItems(
            TransactGetItem.builder().get(Get.builder().tableName(settings.catalogTable).key(key("head")).build()).build(),
        ).build()).responses()
        if (rows.size != 1) unavailable()
        val head = rows.single().item()
        if (head.keys != catalogHeadFields || wireBytes(head) > catalogHeadWireBound() ||
            text(head, "pk") != settings.namespace || text(head, "sk") != "head" ||
            text(head, "kind") != catalogHeadKind) unavailable()
        val epoch = number(head, "writerEpoch")
        val version = number(head, "catalogVersion")
        val bytes = number(head, "snapshotBytes")
        val chunks = number(head, "chunkCount")
        if (epoch < 1L || version < 0L || !text(head, "snapshotId").matches(Regex("[A-Za-z0-9-]{1,100}")) ||
            !text(head, "snapshotSha256").matches(digestPattern) ||
            bytes !in 1L..SupporterStoreSnapshot.maxSnapshotBytes.toLong() ||
            chunks !in 1L..SupporterStoreSnapshot.maxChunks.toLong() ||
            chunks != (bytes + SupporterStoreSnapshot.chunkBytes - 1L) / SupporterStoreSnapshot.chunkBytes) unavailable()
        // This known mismatch precedes every metadata write; it must not leave
        // a stale claim which blocks an otherwise legitimate current writer.
        if (epoch != expectedWriterEpoch) conflict()
    }

    private fun catalogEpochFence(expectedWriterEpoch: Long): ConditionCheck = ConditionCheck.builder()
        .tableName(settings.catalogTable).key(key("head"))
        .conditionExpression("#kind = :kind AND #epoch = :epoch")
        .expressionAttributeNames(mapOf("#kind" to "kind", "#epoch" to "writerEpoch"))
        .expressionAttributeValues(mapOf(":kind" to s(catalogHeadKind), ":epoch" to n(expectedWriterEpoch))).build()

    /** Exact maximal encoded header shape from DynamoSupporterStore's bounded v1 format. */
    private fun catalogHeadWireBound(): Int = wireBytes(linkedMapOf(
        "pk" to s(settings.namespace), "sk" to s("head"), "kind" to s(catalogHeadKind),
        "writerEpoch" to n(Long.MAX_VALUE), "catalogVersion" to n(Long.MAX_VALUE),
        "snapshotId" to s("x".repeat(100)), "snapshotSha256" to s("f".repeat(64)),
        "snapshotBytes" to n(SupporterStoreSnapshot.maxSnapshotBytes.toLong()),
        "chunkCount" to n(SupporterStoreSnapshot.maxChunks.toLong()),
    ))

    private fun headKey(event: SupporterEventKey): String = if (phase.publication) encodedKey("retry#", event) else SupporterVerificationKeys.headKey(event)
    private fun eventKey(event: SupporterEventKey): String = encodedKey("event#", event)
    private fun runKey(id: String): String = "${phase.prefix}-run#$id"
    private fun attemptKey(id: String): String = "${phase.prefix}-attempt#$id"
    private fun replayKey(id: String): String = "${phase.prefix}-replay#$id"

    private fun encodedKey(prefix: String, event: SupporterEventKey): String {
        if (event.eventId.isEmpty()) unavailable()
        val bytes = try {
            val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(event.eventId))
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (_: Exception) { unavailable() }
        val encoded = "$prefix${event.platform.wireName}#" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        if (encoded.toByteArray(Charsets.UTF_8).size > 1024) unavailable()
        return encoded
    }

    private fun key(sortKey: String): Map<String, AttributeValue> = mapOf("pk" to s(settings.namespace), "sk" to s(sortKey))
    private fun text(item: Map<String, AttributeValue>, name: String): String = item[name]?.s() ?: unavailable()
    private fun number(item: Map<String, AttributeValue>, name: String): Long {
        val value = item[name]?.n() ?: unavailable()
        if (!value.matches(Regex("0|[1-9][0-9]{0,18}"))) unavailable()
        return value.toLongOrNull() ?: unavailable()
    }

    private fun attributeJson(item: Map<String, AttributeValue>): ObjectNode {
        val json = SupporterCatalogFormat.mapper.createObjectNode()
        for ((name, value) in item) {
            val encoded = when {
                value.s() != null -> SupporterCatalogFormat.mapper.createObjectNode().put("S", value.s())
                value.n() != null -> SupporterCatalogFormat.mapper.createObjectNode().put("N", value.n())
                value.b() != null -> SupporterCatalogFormat.mapper.createObjectNode()
                    .put("B", Base64.getEncoder().encodeToString(value.b().asByteArray()))
                else -> unavailable()
            }
            json.set(name, encoded)
        }
        return json
    }

    private fun wireBytes(item: Map<String, AttributeValue>): Int = SupporterCatalogFormat.encode(attributeJson(item)).size

    private fun boundedTransaction(
        items: List<Map<String, AttributeValue>>,
        actions: Int,
        catalogHead: Boolean = false,
        replay: Boolean = false,
        eventBudget: Int = 327_680,
    ) {
        // Reserve the whole original inbox item used by ConditionCheck, not only
        // its expression, and the bounded catalog header for claim transactions.
        val expectedActions = when {
            replay && catalogHead && items.size == 6 -> 7
            replay -> unavailable()
            catalogHead && (items.size == 3 || items.size == 5) -> 5
            catalogHead && items.size == 6 -> 6
            !catalogHead && items.size == 4 -> 3
            !catalogHead && items.size == 6 -> 4
            else -> unavailable()
        }
        val adjustedActions = expectedActions - if (catalogHead && !phase.publication) 1 else 0
        val header = if (catalogHead && phase.publication) catalogHeadWireBound() else 0
        if (eventBudget < 0 || actions != adjustedActions || items.sumOf(::wireBytes) + eventBudget + header + 16_384 > 524_288) unavailable()
    }

    private fun add(value: Long, delta: Long): Long = try { Math.addExact(value, delta) }
    catch (_: ArithmeticException) { unavailable() }
    private fun admissionTime(now: Instant): Long {
        val at = SupporterRecoveryPolicy.epochMillis(now)
        SupporterRecoveryPolicy.reservationDeadline(at)
        return at
    }
    private fun replayHeadroom(base: Long) {
        // Pending plus all three attempts/outcomes and a late APPLIED promotion.
        if (base < 1L) unavailable()
        add(base, add(Math.multiplyExact(SupporterRecoveryPolicy.maxAttempts, 2L), 1L))
    }
    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun n(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun unavailable(): Nothing = throw SupportersUnavailableException()
    private fun unconfirmed(): Nothing = throw SupporterStoreUnconfirmedException()
    private fun conflict(): Nothing = throw SupporterStoreConflictException()
    private inline fun <T> available(operation: () -> T): T = try { operation() }
    catch (error: SupportersUnavailableException) { throw error }
    catch (error: SupporterStoreConflictException) { throw error }
    catch (error: SupporterStoreUnconfirmedException) { throw error }
    catch (_: Exception) { unconfirmed() }

    companion object {
        private const val catalogHeadKind = "supporter-head-v1"
        private const val maxMetadataWireBytes = 16_384
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val publicationCommonFields = setOf("pk", "sk", "kind", "schemaVersion", "platform", "eventId", "rawPayloadSha256",
            "state", "revision", "runId", "attemptCount", "expectedWriterEpoch")
        private val attemptFields = setOf("attemptId", "admittedAtEpochMillis")
        private val replayRunFields = setOf("previousRunId", "runBaseRevision", "replayRequestId")
        private val publicationReplayAckFields = setOf("pk", "sk", "kind", "schemaVersion", "platform", "eventId", "rawPayloadSha256",
            "requestId", "fromRevision", "toRevision", "newRunId", "previousRunId", "expectedWriterEpoch")
        private val backoffFields = setOf("reasonCode", "backoffAtEpochMillis", "nextAttemptAtEpochMillis")
        private val quarantineFields = setOf("reasonCode", "quarantinedAtEpochMillis", "alertKind", "alertDelivery")
        private val publicationOptionalFields = backoffFields + quarantineFields + attemptFields + replayRunFields +
            setOf("previousAttemptId", "recognitionVersion", "catalogVersion")
        private val catalogHeadFields = setOf("pk", "sk", "kind", "writerEpoch", "catalogVersion", "snapshotId",
            "snapshotSha256", "snapshotBytes", "chunkCount")
    }
}
