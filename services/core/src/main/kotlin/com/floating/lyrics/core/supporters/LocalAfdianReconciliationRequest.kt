package com.floating.lyrics.core.supporters

import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Immutable local observation identity; never a provider order or a new payment. */
internal data class LocalAfdianReconciliationRequest(
    val requestId: String,
    val writerEpoch: Long,
    val original: SupporterHintIdentity,
    val expectedRecoveryRevision: Long,
) {
    val observationKey = SupporterEventKey(SupporterPlatform.AFDIAN, "afdian-reconciliation:$requestId")

    init {
        val canonical = try { UUID.fromString(requestId).toString() } catch (_: Exception) { conflict() }
        if (canonical != requestId || writerEpoch < 1L || expectedRecoveryRevision < 1L ||
            original.key == observationKey) conflict()
        SupporterPendingKeys.sortKey(observationKey)
    }

    fun toJson(): ObjectNode {
        val json = SupporterCatalogFormat.mapper
        val value = json.createObjectNode().put("schemaVersion", 1).put("synthetic", true)
            .put("kind", kind).put("requestId", requestId).put("writerEpoch", writerEpoch)
        value.set("original", json.createObjectNode().put("platform", original.key.platform.wireName)
            .put("eventId", original.key.eventId).put("rawPayloadSha256", original.rawPayloadSha256))
        value.put("expectedRecoveryRevision", expectedRecoveryRevision)
        return value
    }

    fun rawPayloadBytes(): ByteArray = SupporterCatalogFormat.encode(toJson())

    companion object {
        const val mappingField = "_afdianReconciliation"
        private const val kind = "AFDIAN_RECONCILIATION_OBSERVATION"

        /** Only a private mapping marker selects this codec; ordinary raw callbacks stay opaque. */
        fun decode(marker: JsonNode, rawPayload: ByteArray, observationKey: SupporterEventKey): LocalAfdianReconciliationRequest = try {
            fields(marker, setOf("schemaVersion", "synthetic", "kind", "requestId", "writerEpoch",
                "original", "expectedRecoveryRevision"))
            if (integer(marker.get("schemaVersion")) != 1L || marker.get("synthetic")?.isBoolean != true ||
                !marker.get("synthetic").booleanValue() || text(marker, "kind") != kind) unavailable()
            val parent = marker.get("original")
            fields(parent, setOf("platform", "eventId", "rawPayloadSha256"))
            if (text(parent, "platform") != SupporterPlatform.AFDIAN.wireName) unavailable()
            val request = LocalAfdianReconciliationRequest(text(marker, "requestId"), integer(marker.get("writerEpoch")),
                SupporterHintIdentity(SupporterEventKey(SupporterPlatform.AFDIAN, text(parent, "eventId")),
                    text(parent, "rawPayloadSha256")), integer(marker.get("expectedRecoveryRevision")))
            // Every field was decoded above. Canonical raw bytes bind those exact values;
            // Jackson IntNode/LongNode equality would reject a valid serialized1/2 round-trip.
            if (request.observationKey != observationKey || !request.rawPayloadBytes().contentEquals(rawPayload)) unavailable()
            request
        } catch (_: Exception) {
            unavailable()
        }

        private fun fields(value: JsonNode, expected: Set<String>) {
            if (!value.isObject || value.properties().map { it.key }.toSet() != expected) unavailable()
        }

        private fun integer(value: JsonNode?): Long {
            if (value?.isIntegralNumber != true) unavailable()
            return SupporterCatalogFormat.exactLong(value)
        }

        private fun text(value: JsonNode, name: String): String {
            val field = value.get(name)
            if (field?.isString != true) unavailable()
            return field.stringValue()
        }

        private fun conflict(): Nothing = throw SupporterStoreConflictException()
        private fun unavailable(): Nothing = throw SupportersUnavailableException()
    }
}
