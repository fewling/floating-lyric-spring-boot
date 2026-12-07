package com.floating.lyrics.core.supporters

import java.net.URI
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck
import software.amazon.awssdk.services.dynamodb.model.Get
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItem
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.Update
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal data class SupporterDynamoSettings(
    val inboxTable: String,
    val catalogTable: String,
    val namespace: String,
) {
    init {
        require(inboxTable.matches(Regex("[A-Za-z0-9_.-]{3,255}")) &&
            catalogTable.matches(Regex("[A-Za-z0-9_.-]{3,255}")) && inboxTable != catalogTable) {
            "Explicit separate shared supporter table names are required."
        }
        require(namespace.matches(Regex("synthetic[A-Za-z0-9._-]{0,64}#supporters#v1"))) {
            "The local driver requires an explicit synthetic supporter namespace."
        }
    }
}

/** One detached, validated ordinary parent; its actual bytes fence observation intake. */
internal data class AfdianReconciliationParent(
    val ingress: SupporterIngressRecord.Mapped,
    val recognition: SupporterCatalogFormat.Recognition,
    internal val attributes: Map<String, AttributeValue>,
)

@Configuration
internal class LocalSharedSupporterSource {
    @Bean(destroyMethod = "close")
    @Profile("local-supporter-store")
    fun sharedSupporterStore(
        environment: Environment,
        @Value("\${local.supporters-store.endpoint:}") endpoint: String,
        @Value("\${local.supporters-store.inbox-table:}") inboxTable: String,
        @Value("\${local.supporters-store.catalog-table:}") catalogTable: String,
        @Value("\${local.supporters-store.namespace:}") namespace: String,
        @Value("\${local.supporters-file:}") fileSource: String,
    ): DynamoSupporterStore {
        require(environment.activeProfiles.contentEquals(arrayOf("local-supporter-store")) && fileSource.isEmpty()) {
            "Synthetic shared supporter storage requires its one explicit unambiguous local profile."
        }
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        return DynamoSupporterStore(LocalSupporterDynamoClient.connect(URI(endpoint)), settings)
    }
}

/** Shared local DynamoDB receipt/projection authority; never a provider verifier. */
internal class DynamoSupporterStore(
    private val client: DynamoDbClient,
    private val settings: SupporterDynamoSettings,
) : SharedSupporterStore, AuthenticatedSupporterInbox, SupporterCatalogReadPort, AutoCloseable {
    private val json = SupporterCatalogFormat

    override fun initializeSynthetic(writerEpoch: Long): Unit = available {
        if (writerEpoch < 1L) conflict()
        val existing = discoverHead()
        if (existing != null) {
            val current = currentSnapshot()
            if (current.head.writerEpoch != writerEpoch) conflict()
            return@available
        }
        val bytes = SupporterStoreSnapshot.encode(emptyList())
        val head = Head(writerEpoch, 0L, "initial-$writerEpoch", sha(bytes), bytes.size, chunks(bytes).size)
        val actions = chunkPuts(head, bytes) + TransactWriteItem.builder().put(Put.builder()
            .tableName(settings.catalogTable).item(headItem(head))
            .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build()
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions)
                .clientRequestToken(sha(utf8("initialize:${settings.namespace}:$writerEpoch")).take(32)).build())
        } catch (_: Exception) {
            // This can race an identical initializer or lose an acknowledgement.
            // Read exact durable state; no absent read is called a rollback.
            val confirmed = try { currentSnapshot() } catch (_: Exception) { unconfirmed() }
            if (confirmed.head.writerEpoch != writerEpoch) conflict()
            return@available
        }
        val confirmed = try { currentSnapshot() } catch (_: Exception) { unconfirmed() }
        if (confirmed.head != head || confirmed.entries.isNotEmpty()) unconfirmed()
    }

    override fun receive(event: SyntheticMappedSupporterEvent): SupporterEventReceipt = available {
        val item = prepareMappedInboxItem(event)
        val payload = event.rawPayloadBytes()
        val mapping = utf8(event.recognitionJson)
        try {
            client.putItem(PutItemRequest.builder().tableName(settings.inboxTable).item(item)
                .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build())
        } catch (_: Exception) {
            // A conditional conflict or unknown write is resolved only by exact
            // strongly consistent receipt readback below, never blind overwrite.
        }
        val stored = try { inbox(event.key) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
        if (!stored.payload.contentEquals(payload) || !stored.mapping.contentEquals(mapping) ||
            stored.expectedRecognitionVersion != event.expectedRecognitionVersion) conflict()
        // Receive always returns the original durable acknowledgement. Current
        // publication state is separately available through receipt(key).
        stored.receipt.copy(state = SupporterReceiptState.RECEIVED, recognitionVersion = null, catalogVersion = null)
    }

    /** Pure validated declaration factory; the verification journal owns its atomic handoff. */
    internal fun prepareMappedInboxItem(event: SyntheticMappedSupporterEvent): Map<String, AttributeValue> {
        val key = eventKey(event.key)
        val payload = event.rawPayloadBytes()
        val mapping = utf8(event.recognitionJson)
        if (payload.size > maxPayloadBytes || mapping.size > maxMappingBytes || event.expectedRecognitionVersion < 0L) {
            throw SupportersUnavailableException()
        }
        val recognition = json.project(json.decodeJson(mapping, maxMappingBytes))
        if (recognition.platform != event.key.platform.wireName) conflict()
        val item = linkedMapOf(
            "pk" to s(settings.namespace), "sk" to s(key), "kind" to s("supporter-event-v1"),
            "platform" to s(event.key.platform.wireName), "eventId" to s(event.key.eventId),
            "rawPayload" to b(payload), "rawPayloadSha256" to s(sha(payload)),
            "mappingDeclaration" to b(mapping), "mappingSha256" to s(sha(mapping)),
            "expectedRecognitionVersion" to n(event.expectedRecognitionVersion), "receiptState" to s("RECEIVED"),
        )
        boundedItem(item)
        return item
    }

    internal fun verificationJournal(): SupporterVerificationJournal =
        DynamoSupporterVerificationJournal(client, settings, ::prepareMappedInboxItem)

    override fun receiveAuthenticated(hint: AuthenticatedSupporterHint): SupporterIngressRecord = available {
        val item = linkedMapOf("pk" to s(settings.namespace), "sk" to s(eventKey(hint.key)),
            "kind" to s(AuthenticatedSupporterHint.kind), "platform" to s(hint.key.platform.wireName),
            "eventId" to s(hint.key.eventId), "rawPayload" to b(hint.rawPayloadBytes()),
            "rawPayloadSha256" to s(hint.identity.rawPayloadSha256), "receiptState" to s(AuthenticatedSupporterHint.state))
        boundedItem(item)
        try {
            client.putItem(PutItemRequest.builder().tableName(settings.inboxTable).item(item)
                .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build())
        } catch (_: Exception) {
            // A conditional conflict or lost acknowledgement is resolved only by exact durable readback.
        }
        val stored = try { ingress(hint.key) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
        when (stored) {
            is SupporterIngressRecord.Unverified -> if (stored.hint.identity != hint.identity ||
                !stored.hint.rawPayloadBytes().contentEquals(hint.rawPayloadBytes())) conflict()
            is SupporterIngressRecord.Mapped -> if (stored.receipt.key != hint.key ||
                stored.receipt.rawPayloadSha256 != hint.identity.rawPayloadSha256) conflict()
        }
        stored
    }

    override fun ingress(key: SupporterEventKey): SupporterIngressRecord? = available {
        if (key.platform != SupporterPlatform.AFDIAN) conflict()
        val item = client.getItem(GetItemRequest.builder().tableName(settings.inboxTable).key(inboxKey(key))
            .consistentRead(true).build()).item()
        if (item.isEmpty()) return@available null
        if (text(item, "kind") == "supporter-event-v1") {
            val original = inbox(key, item) ?: unconfirmed()
            return@available mappedIngress(original)
        }
        return@available SupporterIngressRecord.Unverified(authenticatedHint(key, item))
    }

    private fun mappedIngress(original: InboxEvent): SupporterIngressRecord.Mapped {
        val declaration = json.decodeJson(original.mapping, maxMappingBytes)
        // An ordinary callback may have arbitrary top-level fields. Only this
        // private mapper-owned marker selects strict observation payload decoding.
        val reconciliation = declaration.get(LocalAfdianReconciliationRequest.mappingField)?.let {
            LocalAfdianReconciliationRequest.decode(it, original.payload, original.receipt.key)
        }
        val source = declaration.get(LocalAfdianSourceProvenance.field)
        if (reconciliation != null && source == null) throw SupportersUnavailableException()
        val expectedHint = reconciliation?.original?.key?.eventId ?: original.receipt.key.eventId
        return SupporterIngressRecord.Mapped(original.receipt,
            SupporterVerificationDeclaration.sha256(sha(original.mapping), original.expectedRecognitionVersion),
            source?.let { LocalAfdianSourceProvenance.decode(it, expectedHint) }, reconciliation)
    }

    internal fun captureAfdianReconciliationParent(request: LocalAfdianReconciliationRequest): AfdianReconciliationParent = available {
        val original = inbox(request.original.key) ?: conflict()
        val mapped = mappedIngress(original)
        if (mapped.receipt.key != request.original.key ||
            mapped.receipt.rawPayloadSha256 != request.original.rawPayloadSha256 || mapped.reconciliation != null) conflict()
        AfdianReconciliationParent(mapped, original.recognition.copy(publicValue = original.recognition.publicValue.deepCopy()),
            original.attributes.toMap())
    }

    /** New immutable intake, never a replay/rebase of the conflicted parent. */
    internal fun receiveAfdianReconciliation(
        request: LocalAfdianReconciliationRequest,
        parent: AfdianReconciliationParent,
        snapshot: SupporterRecoverySnapshot,
        event: SyntheticMappedSupporterEvent,
    ): SupporterIngressRecord.Mapped = available {
        val original = parent.ingress
        if (original.reconciliation != null || original.receipt.key != request.original.key ||
            original.receipt.rawPayloadSha256 != request.original.rawPayloadSha256 ||
            original.receipt.state != SupporterReceiptState.RECEIVED ||
            snapshot.revision != request.expectedRecoveryRevision || snapshot.expectedWriterEpoch != request.writerEpoch ||
            event.key != request.observationKey || event.key == original.receipt.key ||
            !event.rawPayloadBytes().contentEquals(request.rawPayloadBytes())) conflict()
        val item = prepareMappedInboxItem(event)
        val proposed = mappedIngress(inbox(event.key, item) ?: throw SupportersUnavailableException())
        if (proposed.reconciliation != request) conflict()
        DynamoSupporterRecoveryJournal(client, settings).receiveAfdianReconciliation(snapshot, original.receipt,
            parent.attributes, item)
        // The transaction may have committed despite an exception. Only an exact
        // typed winning observation acknowledges intake; no absent/invalid read
        // or subsequently APPLIED parent can prove this invocation rolled back.
        val stored = try { ingress(request.observationKey) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
        if (stored !is SupporterIngressRecord.Mapped || stored.reconciliation != request ||
            stored.receipt.rawPayloadSha256 != sha(request.rawPayloadBytes())) conflict()
        stored
    }

    private fun authenticatedHint(key: SupporterEventKey, item: Map<String, AttributeValue>): AuthenticatedSupporterHint {
        val fields = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload", "rawPayloadSha256", "receiptState")
        if (item.keys != fields || text(item, "pk") != settings.namespace || text(item, "sk") != eventKey(key) ||
            text(item, "kind") != AuthenticatedSupporterHint.kind || text(item, "platform") != key.platform.wireName ||
            text(item, "eventId") != key.eventId || text(item, "receiptState") != AuthenticatedSupporterHint.state) {
            throw SupportersUnavailableException()
        }
        boundedItem(item)
        val hint = AuthenticatedSupporterHint(key, binary(item, "rawPayload"))
        if (hint.identity.rawPayloadSha256 != text(item, "rawPayloadSha256")) throw SupportersUnavailableException()
        return hint
    }

    override fun receipt(key: SupporterEventKey): SupporterEventReceipt? = available { inbox(key)?.receipt }

    override fun publish(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterEventReceipt = available {
        var event = inbox(key) ?: throw SupportersUnavailableException()
        if (event.receipt.state == SupporterReceiptState.APPLIED) return@available event.receipt
        if (expectedWriterEpoch < 1L) conflict()
        if (event.plan == null) {
            val current = currentSnapshot()
            if (current.head.writerEpoch != expectedWriterEpoch) conflict()
            val previous = current.entries.find { it.platform == event.recognition.platform && it.key == event.recognition.key }
            if ((previous?.version ?: 0L) != event.expectedRecognitionVersion) conflict()
            val token = UUID.randomUUID().toString()
            val plan = PublicationPlan(current.head, "publication-$token", token)
            val planBytes = encodePlan(plan)
            boundedItem(event.attributes + ("publicationPlan" to b(planBytes)))
            try {
                client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(
                    TransactWriteItem.builder().conditionCheck(headFence(current.head)).build(),
                    TransactWriteItem.builder().update(Update.builder().tableName(settings.inboxTable).key(inboxKey(key))
                        .updateExpression("SET publicationPlan = :plan")
                        .conditionExpression("receiptState = :received AND attribute_not_exists(publicationPlan)")
                        .expressionAttributeValues(mapOf(":plan" to b(planBytes), ":received" to s("RECEIVED"))).build()).build(),
                ).build())
            } catch (_: Exception) {
                // Persisted operation identity makes an identical retry possible
                // even after the SDK's ten-minute request-token window expires.
            }
            event = try { inbox(key) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
            if (event.receipt.state == SupporterReceiptState.APPLIED) return@available event.receipt
        }
        event = refreshObsoletePlan(key, event, expectedWriterEpoch)
        if (event.receipt.state == SupporterReceiptState.APPLIED) return@available event.receipt
        val plan = event.plan ?: unconfirmed()
        if (plan.base.writerEpoch != expectedWriterEpoch) conflict()
        // The plan pins immutable base chunks, rather than rebuilding a different
        // transaction payload from whichever head happens to exist on a retry.
        val base = pinnedSnapshot(plan.base)
        val previous = base.find { it.platform == event.recognition.platform && it.key == event.recognition.key }
        if ((previous?.version ?: 0L) != event.expectedRecognitionVersion) conflict()
        val recognitionVersion = increment(event.expectedRecognitionVersion)
        val catalogVersion = increment(plan.base.catalogVersion)
        val replacement = StoredSupporterRecognition(event.recognition.platform, event.recognition.key,
            recognitionVersion, event.recognition.publicValue)
        val next = base.filterNot { it.platform == replacement.platform && it.key == replacement.key } + replacement
        val bytes = SupporterStoreSnapshot.encode(next)
        val target = Head(expectedWriterEpoch, catalogVersion, plan.snapshotId, sha(bytes), bytes.size, chunks(bytes).size)
        val planBytes = encodePlan(plan)
        val appliedAttributes = event.attributes + mapOf("receiptState" to s("APPLIED"),
            "recognitionVersion" to n(recognitionVersion), "catalogVersion" to n(catalogVersion))
        boundedItem(appliedAttributes)
        val head = headItem(target)
        val chunkActions = chunkPuts(target, bytes)
        val actions = chunkActions + listOf(
            TransactWriteItem.builder().put(Put.builder().tableName(settings.catalogTable).item(head)
                .conditionExpression("writerEpoch = :epoch AND catalogVersion = :version AND snapshotId = :snapshot AND snapshotSha256 = :digest")
                .expressionAttributeValues(mapOf(":epoch" to n(expectedWriterEpoch), ":version" to n(plan.base.catalogVersion),
                    ":snapshot" to s(plan.base.snapshotId), ":digest" to s(plan.base.sha256))).build()).build(),
            TransactWriteItem.builder().update(Update.builder().tableName(settings.inboxTable).key(inboxKey(key))
                .updateExpression("SET receiptState = :applied, recognitionVersion = :recognition, catalogVersion = :catalog")
                .conditionExpression("receiptState = :received AND publicationPlan = :plan")
                .expressionAttributeValues(mapOf(":applied" to s("APPLIED"), ":received" to s("RECEIVED"),
                    ":recognition" to n(recognitionVersion), ":catalog" to n(catalogVersion), ":plan" to b(planBytes))).build()).build(),
        )
        // Conservatively include the whole final receipt, not merely its update,
        // when reserving the real transaction's aggregate item-size budget.
        val budget = chunkActions.sumOf { wireBytes(it.put().item()) } + wireBytes(head) + wireBytes(appliedAttributes) + 16_384
        if (actions.size > 100 || budget > maxTransactionBudgetBytes) throw SupportersUnavailableException()
        var writeError: Exception? = null
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions)
                .clientRequestToken(plan.token).build())
        } catch (error: Exception) {
            writeError = error
        }
        val confirmed = try { inbox(key) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
        if (confirmed.receipt.state == SupporterReceiptState.APPLIED && confirmed.plan == plan &&
            confirmed.receipt.recognitionVersion == recognitionVersion && confirmed.receipt.catalogVersion == catalogVersion) {
            return@available confirmed.receipt
        }
        if (writeError is TransactionCanceledException &&
            writeError.cancellationReasons().any { it.code() == "ConditionalCheckFailed" }) conflict()
        // Even an absent/received read during an in-flight transaction cannot
        // establish rollback. Keep the same persisted plan for exact retry.
        unconfirmed()
    }

    private fun refreshObsoletePlan(
        key: SupporterEventKey,
        event: InboxEvent,
        expectedWriterEpoch: Long,
    ): InboxEvent {
        val old = event.plan ?: unconfirmed()
        if (old.base.writerEpoch != expectedWriterEpoch) conflict()
        val current = currentSnapshot()
        // Same-head uncertainty keeps the identical persisted operation/token.
        // A received/absent read alone never establishes that a write rolled back.
        if (current.head == old.base) return event
        if (current.head.writerEpoch != expectedWriterEpoch ||
            current.head.catalogVersion <= old.base.catalogVersion) conflict()
        val previous = current.entries.find { it.platform == event.recognition.platform && it.key == event.recognition.key }
        if ((previous?.version ?: 0L) != event.expectedRecognitionVersion) conflict()

        val token = UUID.randomUUID().toString()
        val next = PublicationPlan(current.head, "publication-$token", token)
        val bytes = encodePlan(next)
        boundedItem(event.attributes + ("publicationPlan" to b(bytes)))
        var writeError: Exception? = null
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(
                TransactWriteItem.builder().conditionCheck(headFence(current.head)).build(),
                TransactWriteItem.builder().update(Update.builder().tableName(settings.inboxTable).key(inboxKey(key))
                    .updateExpression("SET publicationPlan = :next")
                    .conditionExpression("receiptState = :received AND publicationPlan = :old")
                    .expressionAttributeValues(mapOf(":next" to b(bytes), ":old" to b(encodePlan(old)),
                        ":received" to s("RECEIVED"))).build()).build(),
            // The publication token belongs only to the later publication
            // payload, never to this different conditional plan transaction.
            ).build())
        } catch (error: Exception) {
            writeError = error
        }
        val confirmed = try { inbox(key) } catch (_: Exception) { unconfirmed() } ?: unconfirmed()
        if (confirmed.receipt.state == SupporterReceiptState.APPLIED || confirmed.plan == next) return confirmed
        if (writeError is TransactionCanceledException &&
            writeError.cancellationReasons().any { it.code() == "ConditionalCheckFailed" }) conflict()
        unconfirmed()
    }

    /** The head and exact old event plan fence a replan against any in-flight publication. */
    private fun headFence(head: Head): ConditionCheck = ConditionCheck.builder()
        .tableName(settings.catalogTable).key(catalogKey("head"))
        .conditionExpression("writerEpoch = :epoch AND catalogVersion = :version AND snapshotId = :snapshot AND snapshotSha256 = :digest AND snapshotBytes = :bytes AND chunkCount = :chunks AND #kind = :kind")
        .expressionAttributeNames(mapOf("#kind" to "kind"))
        .expressionAttributeValues(mapOf(":epoch" to n(head.writerEpoch), ":version" to n(head.catalogVersion),
            ":snapshot" to s(head.snapshotId), ":digest" to s(head.sha256), ":bytes" to n(head.bytes.toLong()),
            ":chunks" to n(head.chunks.toLong()), ":kind" to s("supporter-head-v1")))
        .build()

    override fun read(): SupporterCatalog = available { SupporterStoreSnapshot.catalog(currentSnapshot().entries) }

    /** Detached, validated baseline for provider work; an absent head is not an empty catalog. */
    internal fun captureRecognitionBaselines(): List<StoredSupporterRecognition> = available {
        currentSnapshot().entries.map { it.copy(publicValue = it.publicValue.deepCopy()) }
    }

    internal fun captureAfdianReconciliationBaselines(expectedWriterEpoch: Long): List<StoredSupporterRecognition> = available {
        if (expectedWriterEpoch < 1L) conflict()
        val current = currentSnapshot()
        if (current.head.writerEpoch != expectedWriterEpoch) conflict()
        current.entries.map { it.copy(publicValue = it.publicValue.deepCopy()) }
    }

    override fun close() = client.close()

    private data class Head(val writerEpoch: Long, val catalogVersion: Long, val snapshotId: String,
                            val sha256: String, val bytes: Int, val chunks: Int)
    private data class CurrentSnapshot(val head: Head, val entries: List<StoredSupporterRecognition>)
    private data class PublicationPlan(val base: Head, val snapshotId: String, val token: String)
    private data class InboxEvent(val attributes: Map<String, AttributeValue>, val payload: ByteArray, val mapping: ByteArray,
                                  val expectedRecognitionVersion: Long, val recognition: SupporterCatalogFormat.Recognition,
                                  val receipt: SupporterEventReceipt, val plan: PublicationPlan?)

    /** IAM-compatible transactional discovery; the public reader never GetItems the head. */
    private fun discoverHead(): Head? {
        val item = transactionalRead(listOf(catalogKey("head"))).single()
        return if (item.isEmpty()) null else decodeHead(item)
    }

    private fun currentSnapshot(): CurrentSnapshot {
        repeat(3) {
            val selected = discoverHead() ?: throw SupportersUnavailableException()
            val keys = listOf(catalogKey("head")) + (0 until selected.chunks).map { catalogKey(chunkKey(selected.snapshotId, it)) }
            val result = transactionalRead(keys)
            // A genuine transaction selects the head and all named immutable
            // chunks together. Query/Scan pages are not used as a snapshot.
            if (result.first().isNotEmpty() && decodeHead(result.first()) == selected) {
                return CurrentSnapshot(selected, decodeChunks(selected, result.drop(1)))
            }
        }
        throw SupportersUnavailableException()
    }

    private fun pinnedSnapshot(head: Head): List<StoredSupporterRecognition> =
        decodeChunks(head, transactionalRead((0 until head.chunks).map { catalogKey(chunkKey(head.snapshotId, it)) }))

    private fun transactionalRead(keys: List<Map<String, AttributeValue>>): List<Map<String, AttributeValue>> {
        if (keys.isEmpty() || keys.size > SupporterStoreSnapshot.maxChunks + 1) throw SupportersUnavailableException()
        val response = client.transactGetItems(TransactGetItemsRequest.builder().transactItems(keys.map { key ->
            TransactGetItem.builder().get(Get.builder().tableName(settings.catalogTable).key(key).build()).build()
        }).build()).responses()
        if (response.size != keys.size) throw SupportersUnavailableException()
        return response.map { it.item() }
    }

    private fun decodeChunks(head: Head, items: List<Map<String, AttributeValue>>): List<StoredSupporterRecognition> {
        if (items.size != head.chunks) throw SupportersUnavailableException()
        val output = java.io.ByteArrayOutputStream(head.bytes)
        for ((index, item) in items.withIndex()) {
            if (item.keys != setOf("pk", "sk", "kind", "snapshotId", "chunkIndex", "data") ||
                text(item, "pk") != settings.namespace || text(item, "sk") != chunkKey(head.snapshotId, index) ||
                text(item, "kind") != "supporter-chunk-v1" || text(item, "snapshotId") != head.snapshotId ||
                number(item, "chunkIndex") != index.toLong()) throw SupportersUnavailableException()
            val bytes = binary(item, "data")
            val expected = if (index < head.chunks - 1) SupporterStoreSnapshot.chunkBytes
                else head.bytes - SupporterStoreSnapshot.chunkBytes * index
            if (bytes.size != expected) throw SupportersUnavailableException()
            output.write(bytes)
        }
        val bytes = output.toByteArray()
        if (bytes.size != head.bytes || sha(bytes) != head.sha256) throw SupportersUnavailableException()
        return SupporterStoreSnapshot.decode(bytes)
    }

    private fun chunkPuts(head: Head, bytes: ByteArray): List<TransactWriteItem> = chunks(bytes).mapIndexed { index, data ->
        val item = linkedMapOf("pk" to s(settings.namespace), "sk" to s(chunkKey(head.snapshotId, index)),
            "kind" to s("supporter-chunk-v1"), "snapshotId" to s(head.snapshotId), "chunkIndex" to n(index.toLong()), "data" to b(data))
        boundedItem(item)
        TransactWriteItem.builder().put(Put.builder().tableName(settings.catalogTable).item(item)
            .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build()).build()
    }

    private fun headItem(head: Head): Map<String, AttributeValue> {
        val item = linkedMapOf("pk" to s(settings.namespace), "sk" to s("head"), "kind" to s("supporter-head-v1"),
            "writerEpoch" to n(head.writerEpoch), "catalogVersion" to n(head.catalogVersion), "snapshotId" to s(head.snapshotId),
            "snapshotSha256" to s(head.sha256), "snapshotBytes" to n(head.bytes.toLong()), "chunkCount" to n(head.chunks.toLong()))
        boundedItem(item)
        return item
    }

    private fun decodeHead(item: Map<String, AttributeValue>): Head {
        if (item.keys != setOf("pk", "sk", "kind", "writerEpoch", "catalogVersion", "snapshotId", "snapshotSha256", "snapshotBytes", "chunkCount") ||
            text(item, "pk") != settings.namespace || text(item, "sk") != "head" || text(item, "kind") != "supporter-head-v1") {
            throw SupportersUnavailableException()
        }
        return validatedHead(number(item, "writerEpoch"), number(item, "catalogVersion"), text(item, "snapshotId"),
            text(item, "snapshotSha256"), number(item, "snapshotBytes"), number(item, "chunkCount"))
    }

    private fun validatedHead(epoch: Long, version: Long, id: String, digest: String, bytes: Long, chunks: Long): Head {
        if (epoch < 1L || version < 0L || !id.matches(Regex("[A-Za-z0-9-]{1,100}")) ||
            !digest.matches(Regex("[0-9a-f]{64}")) || bytes !in 1L..SupporterStoreSnapshot.maxSnapshotBytes.toLong() ||
            chunks !in 1L..SupporterStoreSnapshot.maxChunks.toLong() ||
            chunks != (bytes + SupporterStoreSnapshot.chunkBytes - 1L) / SupporterStoreSnapshot.chunkBytes) {
            throw SupportersUnavailableException()
        }
        return Head(epoch, version, id, digest, bytes.toInt(), chunks.toInt())
    }

    private fun inbox(key: SupporterEventKey): InboxEvent? {
        val item = client.getItem(GetItemRequest.builder().tableName(settings.inboxTable).key(inboxKey(key))
            .consistentRead(true).build()).item()
        if (item.isEmpty()) return null
        if (text(item, "kind") == AuthenticatedSupporterHint.kind) {
            authenticatedHint(key, item) // A valid raw hint is deliberately not a mapped receipt.
            return null
        }
        return inbox(key, item)
    }

    private fun inbox(key: SupporterEventKey, item: Map<String, AttributeValue>): InboxEvent? {
        val mandatory = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload", "rawPayloadSha256",
            "mappingDeclaration", "mappingSha256", "expectedRecognitionVersion", "receiptState")
        if (!item.keys.containsAll(mandatory) || (item.keys - mandatory).any { it !in setOf("publicationPlan", "recognitionVersion", "catalogVersion") } ||
            text(item, "pk") != settings.namespace || text(item, "sk") != eventKey(key) ||
            text(item, "kind") != "supporter-event-v1" || text(item, "platform") != key.platform.wireName ||
            text(item, "eventId") != key.eventId) throw SupportersUnavailableException()
        boundedItem(item)
        val payload = binary(item, "rawPayload")
        val mapping = binary(item, "mappingDeclaration")
        if (payload.size > maxPayloadBytes || mapping.size > maxMappingBytes ||
            sha(payload) != text(item, "rawPayloadSha256") || sha(mapping) != text(item, "mappingSha256")) {
            throw SupportersUnavailableException()
        }
        val recognition = json.project(json.decodeJson(mapping, maxMappingBytes))
        if (recognition.platform != key.platform.wireName) throw SupportersUnavailableException()
        val expected = number(item, "expectedRecognitionVersion")
        if (expected < 0L) throw SupportersUnavailableException()
        val state = when (text(item, "receiptState")) {
            "RECEIVED" -> SupporterReceiptState.RECEIVED
            "APPLIED" -> SupporterReceiptState.APPLIED
            else -> throw SupportersUnavailableException()
        }
        val plan = if (item.containsKey("publicationPlan")) decodePlan(binary(item, "publicationPlan")) else null
        val version = if (state == SupporterReceiptState.APPLIED) number(item, "recognitionVersion") else null
        val catalog = if (state == SupporterReceiptState.APPLIED) number(item, "catalogVersion") else null
        if (state == SupporterReceiptState.APPLIED && (plan == null || version != increment(expected) || catalog != increment(plan.base.catalogVersion))) {
            throw SupportersUnavailableException()
        }
        if (state == SupporterReceiptState.RECEIVED && (item.containsKey("recognitionVersion") || item.containsKey("catalogVersion"))) {
            throw SupportersUnavailableException()
        }
        return InboxEvent(item, payload, mapping, expected, recognition,
            SupporterEventReceipt(key, sha(payload), state, version, catalog), plan)
    }

    private fun encodePlan(plan: PublicationPlan): ByteArray {
        val base = json.mapper.createObjectNode().put("writerEpoch", plan.base.writerEpoch)
            .put("catalogVersion", plan.base.catalogVersion).put("snapshotId", plan.base.snapshotId)
            .put("sha256", plan.base.sha256).put("bytes", plan.base.bytes).put("chunks", plan.base.chunks)
        val bytes = json.encode(json.mapper.createObjectNode().put("schemaVersion", 1).put("snapshotId", plan.snapshotId)
            .put("token", plan.token).set("base", base))
        if (bytes.size > maxPlanBytes) throw SupportersUnavailableException()
        return bytes
    }

    private fun decodePlan(bytes: ByteArray): PublicationPlan {
        val value = json.decodeJson(bytes, maxPlanBytes)
        fields(value, setOf("schemaVersion", "snapshotId", "token", "base"))
        if (json.exactLong(value.get("schemaVersion")) != 1L) throw SupportersUnavailableException()
        val base = value.get("base")
        fields(base, setOf("writerEpoch", "catalogVersion", "snapshotId", "sha256", "bytes", "chunks"))
        val head = validatedHead(json.exactLong(base.get("writerEpoch")), json.exactLong(base.get("catalogVersion")),
            jsonText(base, "snapshotId"), jsonText(base, "sha256"), json.exactLong(base.get("bytes")), json.exactLong(base.get("chunks")))
        val token = jsonText(value, "token")
        val id = jsonText(value, "snapshotId")
        if (!token.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) || id != "publication-$token") {
            throw SupportersUnavailableException()
        }
        return PublicationPlan(head, id, token)
    }

    private fun fields(value: JsonNode, expected: Set<String>) {
        if (!value.isObject || value.properties().map { it.key }.toSet() != expected) throw SupportersUnavailableException()
    }

    private fun jsonText(value: JsonNode, name: String): String {
        val field = value.get(name)
        if (field?.isString != true) throw SupportersUnavailableException()
        return field.stringValue()
    }

    private fun eventKey(key: SupporterEventKey): String {
        if (key.eventId.isEmpty()) throw SupportersUnavailableException()
        val encoded = "event#${key.platform.wireName}#" + Base64.getUrlEncoder().withoutPadding().encodeToString(utf8(key.eventId))
        if (encoded.toByteArray(Charsets.UTF_8).size > 1024) throw SupportersUnavailableException()
        return encoded
    }

    private fun inboxKey(key: SupporterEventKey): Map<String, AttributeValue> =
        mapOf("pk" to s(settings.namespace), "sk" to s(eventKey(key)))

    private fun catalogKey(sortKey: String): Map<String, AttributeValue> =
        mapOf("pk" to s(settings.namespace), "sk" to s(sortKey))

    private fun chunkKey(snapshotId: String, index: Int): String = "snapshot#$snapshotId#${index.toString().padStart(3, '0')}"

    private fun chunks(bytes: ByteArray): List<ByteArray> =
        List((bytes.size + SupporterStoreSnapshot.chunkBytes - 1) / SupporterStoreSnapshot.chunkBytes) { index ->
            val start = index * SupporterStoreSnapshot.chunkBytes
            bytes.copyOfRange(start, minOf(start + SupporterStoreSnapshot.chunkBytes, bytes.size))
        }

    private fun text(item: Map<String, AttributeValue>, name: String): String =
        item[name]?.s() ?: throw SupportersUnavailableException()

    private fun number(item: Map<String, AttributeValue>, name: String): Long {
        val value = item[name]?.n() ?: throw SupportersUnavailableException()
        if (!value.matches(Regex("0|[1-9][0-9]{0,18}"))) throw SupportersUnavailableException()
        return value.toLongOrNull() ?: throw SupportersUnavailableException()
    }

    private fun binary(item: Map<String, AttributeValue>, name: String): ByteArray =
        item[name]?.b()?.asByteArray() ?: throw SupportersUnavailableException()

    /** Conservative encoded attribute JSON is larger than the real stored item. */
    private fun wireBytes(item: Map<String, AttributeValue>): Int {
        val objectNode = json.mapper.createObjectNode()
        for ((name, value) in item) {
            val encoded: ObjectNode = when {
                value.s() != null -> json.mapper.createObjectNode().put("S", value.s())
                value.n() != null -> json.mapper.createObjectNode().put("N", value.n())
                value.b() != null -> json.mapper.createObjectNode().put("B", Base64.getEncoder().encodeToString(value.b().asByteArray()))
                else -> throw SupportersUnavailableException()
            }
            objectNode.set(name, encoded)
        }
        return json.encode(objectNode).size
    }

    private fun boundedItem(item: Map<String, AttributeValue>) {
        if (wireBytes(item) > maxItemWireBytes) throw SupportersUnavailableException()
    }

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun n(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun b(value: ByteArray): AttributeValue = AttributeValue.builder().b(SdkBytes.fromByteArray(value)).build()
    private fun sha(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun utf8(value: String): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }
    private fun increment(value: Long): Long = try { Math.addExact(value, 1L) } catch (_: ArithmeticException) { conflict() }
    private fun conflict(): Nothing = throw SupporterStoreConflictException()
    private fun unconfirmed(): Nothing = throw SupporterStoreUnconfirmedException()
    private inline fun <T> available(operation: () -> T): T = try { operation() }
    catch (error: SupporterStoreConflictException) { throw error }
    catch (error: SupporterStoreUnconfirmedException) { throw error }
    catch (_: Exception) { throw SupportersUnavailableException() }

    companion object {
        private const val maxPayloadBytes = 65_536
        private const val maxMappingBytes = 131_072
        private const val maxPlanBytes = 4096
        private const val maxItemWireBytes = 327_680
        private const val maxTransactionBudgetBytes = 3_145_728
    }
}
