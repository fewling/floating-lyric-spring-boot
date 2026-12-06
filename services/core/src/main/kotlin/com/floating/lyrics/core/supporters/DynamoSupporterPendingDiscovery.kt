package com.floating.lyrics.core.supporters

import java.time.Duration
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.QueryRequest

/** One read-only raw-event Query. The caller owns the existing client. */
internal class DynamoSupporterPendingDiscovery(
    private val client: DynamoDbClient,
    private val settings: SupporterDynamoSettings,
) : SupporterPendingDiscovery {
    override fun discover(
        request: SupporterPendingRequest,
        budget: SupporterPendingDiscoveryBudget,
    ): SupporterPendingPage = available {
        require(request.maxEvaluatedItems in 1..SupporterPendingLimits.maxEvaluatedItems)
        request.cursor?.requireScope(settings.inboxTable, settings.namespace, request.platform)
        budget.remainingNanos()
        val values = mutableMapOf(":namespace" to s(settings.namespace),
            ":prefix" to s(SupporterPendingKeys.prefix(request.platform)), ":received" to s("RECEIVED"))
        if (request.platform == SupporterPlatform.AFDIAN) values[":unverified"] = s(AuthenticatedSupporterHint.state)
        val filter = if (request.platform == SupporterPlatform.AFDIAN) "(#state = :received OR #state = :unverified)"
            else "#state = :received"
        val query = QueryRequest.builder().tableName(settings.inboxTable).consistentRead(true)
            .scanIndexForward(true).limit(request.maxEvaluatedItems)
            .keyConditionExpression("#pk = :namespace AND begins_with(#sk, :prefix)")
            .filterExpression(filter)
            .projectionExpression("#pk, #sk, #kind, #platform, #event, #digest, #state")
            .expressionAttributeNames(mapOf("#pk" to "pk", "#sk" to "sk", "#kind" to "kind",
                "#platform" to "platform", "#event" to "eventId", "#digest" to "rawPayloadSha256", "#state" to "receiptState"))
            .expressionAttributeValues(values)
        request.cursor?.let { query.exclusiveStartKey(mapOf("pk" to s(it.partitionKey), "sk" to s(it.sortKey))) }
        val remaining = budget.remainingNanos()
        val apiNanos = minOf(remaining, 5_000_000_000L)
        val attemptNanos = minOf(apiNanos, 4_000_000_000L)
        query.overrideConfiguration { it.apiCallTimeout(Duration.ofNanos(apiNanos))
            .apiCallAttemptTimeout(Duration.ofNanos(attemptNanos)) }
        // No paginator, retries, receipt reads or second request are hidden here.
        val response = client.query(query.build())
        budget.remainingNanos()
        val rows = response.items()
        val evaluated = response.scannedCount() ?: unavailable()
        val count = response.count() ?: unavailable()
        if (evaluated !in 0..request.maxEvaluatedItems || count < 0 || count != rows.size || count > evaluated) unavailable()

        var previousKey = request.cursor?.sortKey
        val candidates = rows.map { row ->
            budget.remainingNanos()
            if (row.keys != projectedFields || wireBytes(row) > SupporterPendingLimits.maxProjectedRowEncodedBytes ||
                text(row, "pk") != settings.namespace || text(row, "platform") != request.platform.wireName) unavailable()
            val mapped = text(row, "kind") == "supporter-event-v1" && text(row, "receiptState") == "RECEIVED"
            val unverified = request.platform == SupporterPlatform.AFDIAN &&
                text(row, "kind") == AuthenticatedSupporterHint.kind && text(row, "receiptState") == AuthenticatedSupporterHint.state
            if (!mapped && !unverified) unavailable()
            val key = SupporterEventKey(request.platform, text(row, "eventId"))
            val sortKey = text(row, "sk")
            if (SupporterPendingKeys.sortKey(key) != sortKey || previousKey?.let { sortKey <= it } == true) unavailable()
            previousKey = sortKey
            SupporterPendingCandidate(key, text(row, "rawPayloadSha256"))
        }
        budget.remainingNanos()
        val lastKey = response.lastEvaluatedKey()
        val continuation = if (lastKey.isEmpty()) null else {
            if (lastKey.keys != setOf("pk", "sk")) unavailable()
            val cursor = SupporterPendingCursor(settings.inboxTable, settings.namespace, request.platform,
                text(lastKey, "pk"), text(lastKey, "sk"))
            if (request.cursor?.let { cursor.sortKey <= it.sortKey } == true ||
                previousKey?.let { cursor.sortKey < it } == true) unavailable()
            SupporterPendingCursorCodec.encode(cursor)
        }
        budget.remainingNanos()
        // The root CLI admits exact full-envelope bytes with this same budget.
        SupporterPendingPage(request.platform, candidates, evaluated, continuation)
    }

    private fun text(item: Map<String, AttributeValue>, name: String): String {
        val value = item[name] ?: unavailable()
        if (value.type() != AttributeValue.Type.S || value.n() != null || value.b() != null ||
            value.bool() != null || value.nul() != null || value.hasSs() || value.hasNs() || value.hasBs() ||
            value.hasM() || value.hasL()) unavailable()
        return value.s() ?: unavailable()
    }

    private fun wireBytes(item: Map<String, AttributeValue>): Int {
        val encoded = SupporterCatalogFormat.mapper.createObjectNode()
        for (name in item.keys) {
            encoded.set(name, SupporterCatalogFormat.mapper.createObjectNode().put("S", text(item, name)))
        }
        return SupporterCatalogFormat.encode(encoded).size
    }

    private fun s(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun unavailable(): Nothing = throw SupportersUnavailableException()
    private inline fun <T> available(operation: () -> T): T = try { operation() }
    catch (error: SupportersUnavailableException) { throw error }
    catch (_: Exception) { unavailable() } // Read-only failure, never write-UNCONFIRMED.

    companion object {
        private val projectedFields = setOf("pk", "sk", "kind", "platform", "eventId", "rawPayloadSha256", "receiptState")
    }
}
