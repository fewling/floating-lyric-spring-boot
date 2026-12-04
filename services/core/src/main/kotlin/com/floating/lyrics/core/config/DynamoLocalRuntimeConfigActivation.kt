package com.floating.lyrics.core.config

import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException

/** At most two admission reads, one two-item transaction and two exact strong readbacks. */
internal class DynamoLocalRuntimeConfigActivation(
    private val client: DynamoDbClient,
) : LocalRuntimeConfigActivationPort, AutoCloseable {
    // Also protects the CLI's close-failure classification after an existing exact history.
    var activationMayHaveOccurred: Boolean = false
        private set

    override fun activate(declaration: LocalRuntimeConfigDeclaration): LocalRuntimeConfigActivationResult = try {
        val generation = Math.addExact(declaration.expectedGeneration, 1L)
        if (declaration.expectedGeneration < 0L) unavailable()
        val active = activeItem(declaration, generation)
        val history = active + mapOf(
            "sk" to string("activation#${declaration.operationId}"),
            "kind" to string("runtime-config-activation-v1"),
            "expectedGeneration" to number(declaration.expectedGeneration),
        )
        val oldHistory = read(declaration, "activation#${declaration.operationId}")
        if (oldHistory.isNotEmpty()) {
            validateHistory(oldHistory, declaration)
            if (oldHistory != history) {
                LocalRuntimeConfigActivationResult.Conflict
            } else {
                activationMayHaveOccurred = true
                confirmation(declaration, active, history, oldHistory, read(declaration, "active"), replayed = true)
                    ?: LocalRuntimeConfigActivationResult.Unconfirmed
            }
        } else {
            val oldActive = read(declaration, "active")
            val oldGeneration = if (oldActive.isEmpty()) 0L else validateActive(oldActive, declaration.namespace)
            if (oldGeneration != declaration.expectedGeneration) {
                LocalRuntimeConfigActivationResult.Conflict
            } else {
                // An orphan pointer is not repaired or adopted by reusing its operation ID.
                if (oldActive.isNotEmpty() && text(oldActive, "operationId") == declaration.operationId) unavailable()
                // The CLI checks before constructing the SDK; the write boundary checks again.
                declaration.verifyArtifact()
                val request = TransactWriteItemsRequest.builder().transactItems(listOf(
                    pointerPut(declaration, active, oldActive),
                    TransactWriteItem.builder().put(Put.builder().tableName(declaration.table).item(history)
                        .conditionExpression("attribute_not_exists(#pk)")
                        .expressionAttributeNames(mapOf("#pk" to "pk")).build()).build(),
                )).build()
                activationMayHaveOccurred = true
                var conditionalConflict = false
                try {
                    client.transactWriteItems(request)
                } catch (error: Exception) {
                    conditionalConflict = error is TransactionCanceledException &&
                        error.cancellationReasons().any { it.code() == "ConditionalCheckFailed" }
                }
                // A successful SDK return is not confirmation. Neither absence nor read failure proves rollback.
                val observedHistory = read(declaration, "activation#${declaration.operationId}")
                val observedActive = read(declaration, "active")
                confirmation(declaration, active, history, observedHistory, observedActive, replayed = conditionalConflict)
                    ?: if (conditionalConflict) LocalRuntimeConfigActivationResult.Conflict
                    else LocalRuntimeConfigActivationResult.Unconfirmed
            }
        }
    } catch (_: Exception) {
        if (activationMayHaveOccurred) LocalRuntimeConfigActivationResult.Unconfirmed
        else LocalRuntimeConfigActivationResult.Unavailable
    }

    override fun close() = client.close()

    private fun confirmation(
        declaration: LocalRuntimeConfigDeclaration,
        active: Map<String, AttributeValue>,
        history: Map<String, AttributeValue>,
        observedHistory: Map<String, AttributeValue>,
        observedActive: Map<String, AttributeValue>,
        replayed: Boolean,
    ): LocalRuntimeConfigActivationResult.Confirmed? {
        if (observedHistory.isEmpty()) return null
        validateHistory(observedHistory, declaration)
        if (observedHistory != history || observedActive.isEmpty()) return null
        val activeGeneration = validateActive(observedActive, declaration.namespace)
        val generation = declaration.expectedGeneration + 1L
        if (activeGeneration < generation ||
            (activeGeneration == generation && observedActive != active) ||
            (activeGeneration != generation && text(observedActive, "operationId") == declaration.operationId)
        ) return null
        return LocalRuntimeConfigActivationResult.Confirmed(declaration.operationId, generation, activeGeneration, replayed)
    }

    private fun pointerPut(
        declaration: LocalRuntimeConfigDeclaration,
        next: Map<String, AttributeValue>,
        old: Map<String, AttributeValue>,
    ): TransactWriteItem {
        val put = Put.builder().tableName(declaration.table).item(next)
        if (old.isEmpty()) {
            put.conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(mapOf("#pk" to "pk"))
        } else {
            // Includes the exact expected generation and every observed typed pointer field.
            val fields = old.entries.sortedBy { it.key }
            put.conditionExpression(fields.indices.joinToString(" AND ") { "#f$it = :v$it" })
                .expressionAttributeNames(fields.indices.associate { "#f$it" to fields[it].key })
                .expressionAttributeValues(fields.indices.associate { ":v$it" to fields[it].value })
        }
        return TransactWriteItem.builder().put(put.build()).build()
    }

    private fun read(declaration: LocalRuntimeConfigDeclaration, sortKey: String): Map<String, AttributeValue> =
        client.getItem(GetItemRequest.builder().tableName(declaration.table)
            .key(mapOf("pk" to string(declaration.namespace), "sk" to string(sortKey)))
            .consistentRead(true).build()).item()

    private fun activeItem(declaration: LocalRuntimeConfigDeclaration, generation: Long): Map<String, AttributeValue> =
        linkedMapOf(
            "pk" to string(declaration.namespace), "sk" to string("active"), "kind" to string("runtime-config-active-v1"),
            "generation" to number(generation), "operationId" to string(declaration.operationId),
            "artifactSha256" to string(declaration.artifactSha256), "schemaSha256" to string(declaration.schemaSha256),
            "sourceCommit" to string(declaration.sourceCommit), "schemaCommit" to string(declaration.schemaCommit),
        )

    private fun validateActive(item: Map<String, AttributeValue>, namespace: String): Long =
        validateItem(item, namespace, "active", "runtime-config-active-v1", pointerFields)

    private fun validateHistory(item: Map<String, AttributeValue>, declaration: LocalRuntimeConfigDeclaration) {
        val generation = validateItem(item, declaration.namespace, "activation#${declaration.operationId}",
            "runtime-config-activation-v1", historyFields)
        val expected = numeric(item, "expectedGeneration", allowZero = true)
        if (text(item, "operationId") != declaration.operationId || generation != Math.addExact(expected, 1L)) unavailable()
    }

    private fun validateItem(
        item: Map<String, AttributeValue>,
        namespace: String,
        sortKey: String,
        kind: String,
        fields: Set<String>,
    ): Long {
        if (item.keys != fields || text(item, "pk") != namespace || text(item, "sk") != sortKey || text(item, "kind") != kind ||
            !operationId.matches(text(item, "operationId")) || !digest.matches(text(item, "artifactSha256")) ||
            !digest.matches(text(item, "schemaSha256")) || !commit.matches(text(item, "sourceCommit")) ||
            !commit.matches(text(item, "schemaCommit"))
        ) unavailable()
        return numeric(item, "generation", allowZero = false)
    }

    private fun text(item: Map<String, AttributeValue>, name: String): String {
        val value = item[name] ?: unavailable()
        val text = value.s() ?: unavailable()
        if (value != string(text)) unavailable()
        return text
    }

    private fun numeric(item: Map<String, AttributeValue>, name: String, allowZero: Boolean): Long {
        val value = item[name] ?: unavailable()
        val raw = value.n() ?: unavailable()
        if (!canonicalNumber.matches(raw)) unavailable()
        val parsed = raw.toLongOrNull() ?: unavailable()
        if ((!allowZero && parsed == 0L) || value != number(parsed)) unavailable()
        return parsed
    }

    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun unavailable(): Nothing = throw RuntimeConfigUnavailableException()

    private companion object {
        val pointerFields = setOf("pk", "sk", "kind", "generation", "operationId", "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit")
        val historyFields = pointerFields + "expectedGeneration"
        val operationId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val digest = Regex("[0-9a-f]{64}")
        val commit = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
        val canonicalNumber = Regex("(?:0|[1-9][0-9]{0,18})")
    }
}
