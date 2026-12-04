package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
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

/** Fresh synthetic metadata only. The caller, not this adapter, owns the client. */
internal class DynamoSupporterRecoveryJournal(
    private val client: DynamoDbClient,
    private val settings: SupporterDynamoSettings,
) : SupporterRecoveryJournal {
    override fun read(receipt: SupporterEventReceipt): SupporterRecoverySnapshot? = available {
        validateReceipt(receipt)
        val selected = client.getItem(GetItemRequest.builder().tableName(settings.inboxTable)
            .key(key(headKey(receipt.key))).consistentRead(true).build()).item()
        if (selected.isEmpty()) return@available null
        val head = decode(selected, headKind, headKey(receipt.key), receipt)
        val keys = listOf(headKey(receipt.key), runKey(head.runId), attemptKey(head.attemptId))
        val rows = client.transactGetItems(TransactGetItemsRequest.builder().transactItems(keys.map {
            TransactGetItem.builder().get(Get.builder().tableName(settings.inboxTable).key(key(it)).build()).build()
        }).build()).responses()
        if (rows.size != 3) unavailable()
        val confirmed = decode(rows[0].item(), headKind, keys[0], receipt)
        if (confirmed != head) unconfirmed()
        if (decode(rows[1].item(), runKind, keys[1], receipt) != head ||
            decode(rows[2].item(), attemptKind, keys[2], receipt) != head) unavailable()
        head
    }

    override fun admit(
        receipt: SupporterEventReceipt,
        expectedWriterEpoch: Long,
        now: Instant,
    ): SupporterRecoveryAdmission = available {
        validateReceipt(receipt)
        if (receipt.state != SupporterReceiptState.RECEIVED || expectedWriterEpoch < 1L) conflict()
        val at = try { now.toEpochMilli() } catch (_: ArithmeticException) { unavailable() }
        if (at < 0L) unavailable()
        val proposed = SupporterRecoverySnapshot(receipt.key, receipt.rawPayloadSha256,
            SupporterRecoveryState.RUNNING, 1L, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            1L, expectedWriterEpoch, at)
        val items = items(proposed)
        val actions = items.map { item ->
            TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(item)
                .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build()
        } + TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build()
        boundedTransaction(items)
        try {
            // The initial head CAS consumes 0 -> 1 atomically with both audit rows.
            // A competing or late identical admission cannot consume another slot.
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // Exact durable readback, never absence, establishes ownership below.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        SupporterRecoveryAdmission(confirmed, confirmed == proposed)
    }

    override fun complete(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
    ): SupporterRecoverySnapshot = available {
        validateReceipt(receipt)
        validate(snapshot)
        if (receipt.key != snapshot.key || receipt.rawPayloadSha256 != snapshot.rawPayloadSha256 ||
            receipt.state != SupporterReceiptState.APPLIED) conflict()
        if (snapshot.state == SupporterRecoveryState.APPLIED) {
            if (snapshot.recognitionVersion != receipt.recognitionVersion || snapshot.catalogVersion != receipt.catalogVersion) conflict()
            return@available snapshot
        }
        val applied = snapshot.copy(state = SupporterRecoveryState.APPLIED,
            revision = Math.addExact(snapshot.revision, 1L), recognitionVersion = receipt.recognitionVersion,
            catalogVersion = receipt.catalogVersion)
        val oldItems = items(snapshot)
        val nextItems = items(applied)
        val actions = nextItems.zip(oldItems).map { (next, old) ->
            val aliases = old.keys.filterNot { it == "pk" || it == "sk" }.mapIndexed { index, name -> "#a$index" to name }.toMap()
            val values = aliases.entries.associate { (alias, name) -> ":${alias.drop(1)}" to checkNotNull(old[name]) }
            val comparison = aliases.keys.joinToString(" AND ") { "$it = :${it.drop(1)}" }
            TransactWriteItem.builder().put(Put.builder().tableName(settings.inboxTable).item(next)
                .conditionExpression("$comparison AND attribute_not_exists(recognitionVersion) AND attribute_not_exists(catalogVersion)")
                .expressionAttributeNames(aliases).expressionAttributeValues(values).build()).build()
        } + TransactWriteItem.builder().conditionCheck(eventFence(receipt)).build()
        boundedTransaction(nextItems)
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build())
        } catch (_: Exception) {
            // A competing completion or discarded acknowledgement is read back.
        }
        val confirmed = read(receipt) ?: unconfirmed()
        if (confirmed != applied) unconfirmed()
        confirmed
    }

    private fun items(snapshot: SupporterRecoverySnapshot): List<Map<String, AttributeValue>> {
        validate(snapshot)
        return listOf(headKind to headKey(snapshot.key), runKind to runKey(snapshot.runId),
            attemptKind to attemptKey(snapshot.attemptId)).map { (kind, sortKey) ->
            val item = linkedMapOf(
                "pk" to s(settings.namespace), "sk" to s(sortKey), "kind" to s(kind), "schemaVersion" to n(1L),
                "platform" to s(snapshot.key.platform.wireName), "eventId" to s(snapshot.key.eventId),
                "rawPayloadSha256" to s(snapshot.rawPayloadSha256), "state" to s(snapshot.state.name),
                "revision" to n(snapshot.revision), "runId" to s(snapshot.runId), "attemptId" to s(snapshot.attemptId),
                "attemptCount" to n(snapshot.attemptCount), "expectedWriterEpoch" to n(snapshot.expectedWriterEpoch),
                "admittedAtEpochMillis" to n(snapshot.admittedAtEpochMillis),
            )
            if (snapshot.state == SupporterRecoveryState.APPLIED) {
                item["recognitionVersion"] = n(checkNotNull(snapshot.recognitionVersion))
                item["catalogVersion"] = n(checkNotNull(snapshot.catalogVersion))
            }
            if (wireBytes(item) > maxMetadataWireBytes) unavailable()
            item
        }
    }

    private fun decode(
        item: Map<String, AttributeValue>,
        kind: String,
        sortKey: String,
        receipt: SupporterEventReceipt,
    ): SupporterRecoverySnapshot {
        val state = when (text(item, "state")) {
            "RUNNING" -> SupporterRecoveryState.RUNNING
            "APPLIED" -> SupporterRecoveryState.APPLIED
            else -> unavailable()
        }
        val fields = commonFields + if (state == SupporterRecoveryState.APPLIED) setOf("recognitionVersion", "catalogVersion") else emptySet()
        if (item.keys != fields || wireBytes(item) > maxMetadataWireBytes || text(item, "pk") != settings.namespace ||
            text(item, "sk") != sortKey || text(item, "kind") != kind || number(item, "schemaVersion") != 1L ||
            text(item, "platform") != receipt.key.platform.wireName || text(item, "eventId") != receipt.key.eventId ||
            text(item, "rawPayloadSha256") != receipt.rawPayloadSha256) unavailable()
        return SupporterRecoverySnapshot(receipt.key, receipt.rawPayloadSha256, state, number(item, "revision"),
            text(item, "runId"), text(item, "attemptId"), number(item, "attemptCount"), number(item, "expectedWriterEpoch"),
            number(item, "admittedAtEpochMillis"),
            if (state == SupporterRecoveryState.APPLIED) number(item, "recognitionVersion") else null,
            if (state == SupporterRecoveryState.APPLIED) number(item, "catalogVersion") else null).also(::validate)
    }

    private fun validate(snapshot: SupporterRecoverySnapshot) {
        headKey(snapshot.key)
        if (!snapshot.rawPayloadSha256.matches(digestPattern) || !snapshot.runId.matches(uuidPattern) ||
            !snapshot.attemptId.matches(uuidPattern) || snapshot.attemptCount != 1L || snapshot.expectedWriterEpoch < 1L ||
            snapshot.admittedAtEpochMillis < 0L) unavailable()
        when (snapshot.state) {
            SupporterRecoveryState.RUNNING -> if (snapshot.revision != 1L || snapshot.recognitionVersion != null || snapshot.catalogVersion != null) unavailable()
            SupporterRecoveryState.APPLIED -> if (snapshot.revision != 2L || (snapshot.recognitionVersion ?: 0L) < 1L ||
                (snapshot.catalogVersion ?: 0L) < 1L) unavailable()
            SupporterRecoveryState.UNCONFIRMED -> unavailable() // An observation, never a fabricated durable write outcome.
        }
    }

    private fun validateReceipt(receipt: SupporterEventReceipt) {
        headKey(receipt.key)
        if (!receipt.rawPayloadSha256.matches(digestPattern)) unavailable()
        when (receipt.state) {
            SupporterReceiptState.RECEIVED -> if (receipt.recognitionVersion != null || receipt.catalogVersion != null) unavailable()
            SupporterReceiptState.APPLIED -> if ((receipt.recognitionVersion ?: 0L) < 1L || (receipt.catalogVersion ?: 0L) < 1L) unavailable()
        }
    }

    private fun eventFence(receipt: SupporterEventReceipt): ConditionCheck {
        val values = linkedMapOf(":kind" to s("supporter-event-v1"), ":platform" to s(receipt.key.platform.wireName),
            ":event" to s(receipt.key.eventId), ":digest" to s(receipt.rawPayloadSha256), ":state" to s(receipt.state.name))
        val versions = if (receipt.state == SupporterReceiptState.APPLIED) {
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

    private fun headKey(event: SupporterEventKey): String = encodedKey("retry#", event)
    private fun eventKey(event: SupporterEventKey): String = encodedKey("event#", event)
    private fun runKey(id: String): String = "retry-run#$id"
    private fun attemptKey(id: String): String = "retry-attempt#$id"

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

    private fun wireBytes(item: Map<String, AttributeValue>): Int {
        val json = SupporterCatalogFormat.mapper.createObjectNode()
        for ((name, value) in item) {
            val encoded = when {
                value.s() != null -> SupporterCatalogFormat.mapper.createObjectNode().put("S", value.s())
                value.n() != null -> SupporterCatalogFormat.mapper.createObjectNode().put("N", value.n())
                else -> unavailable()
            }
            json.set(name, encoded)
        }
        return SupporterCatalogFormat.encode(json).size
    }

    private fun boundedTransaction(items: List<Map<String, AttributeValue>>) {
        // Reserve the whole original inbox item used by ConditionCheck, not only
        // its expression, plus metadata/action overhead below the real 4 MiB cap.
        if (items.size != 3 || items.sumOf(::wireBytes) + 327_680 + 16_384 > 524_288) unavailable()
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
        private const val headKind = "supporter-recovery-head-v1"
        private const val runKind = "supporter-recovery-run-v1"
        private const val attemptKind = "supporter-recovery-attempt-v1"
        private const val maxMetadataWireBytes = 16_384
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val commonFields = setOf("pk", "sk", "kind", "schemaVersion", "platform", "eventId", "rawPayloadSha256",
            "state", "revision", "runId", "attemptId", "attemptCount", "expectedWriterEpoch", "admittedAtEpochMillis")
    }
}
