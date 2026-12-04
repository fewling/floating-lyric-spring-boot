package com.floating.lyrics.core.supporters

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal data class StoredSupporterRecognition(
    val platform: String,
    val key: String,
    val version: Long,
    val publicValue: ObjectNode,
)

/** Internal versions never enter the existing public representation. */
internal object SupporterStoreSnapshot {
    // Eight 192 KiB chunks leave generous reserve below 100 actions/4 MiB and each
    // real 400 KiB item limit, including binary Base64 in our stricter wire bound.
    const val chunkBytes = 196_608
    const val maxChunks = 8
    const val maxSnapshotBytes = chunkBytes * maxChunks
    private val json = SupporterCatalogFormat

    fun encode(entries: List<StoredSupporterRecognition>): ByteArray {
        validate(entries)
        val values = json.mapper.createArrayNode()
        for (entry in entries.sortedWith(compareBy<StoredSupporterRecognition> { it.platform }.thenBy { it.key })) {
            values.add(json.mapper.createObjectNode().put("platform", entry.platform).put("key", entry.key)
                .put("version", entry.version).set("value", entry.publicValue))
        }
        val bytes = json.encode(json.mapper.createObjectNode().put("schemaVersion", 1).set("recognitions", values))
        if (bytes.size > maxSnapshotBytes) throw SupportersUnavailableException()
        return bytes
    }

    fun decode(bytes: ByteArray): List<StoredSupporterRecognition> {
        val source = json.decodeJson(bytes, maxSnapshotBytes)
        fields(source, setOf("schemaVersion", "recognitions"))
        if (json.exactLong(source.get("schemaVersion")) != 1L) throw SupportersUnavailableException()
        val values = source.get("recognitions")
        if (values?.isArray != true || values.size() > json.maxItems) throw SupportersUnavailableException()
        val entries = values.toList().map { item ->
            fields(item, setOf("platform", "key", "version", "value"))
            val public = json.project(item.get("value"))
            val platform = item.get("platform")
            val key = item.get("key")
            if (platform?.isString != true || key?.isString != true ||
                platform.stringValue() != public.platform || key.stringValue() != public.key ||
                !samePublicValue(public.publicValue, item.get("value"))) throw SupportersUnavailableException()
            StoredSupporterRecognition(public.platform, public.key, json.exactLong(item.get("version")), public.publicValue)
        }
        validate(entries)
        return entries
    }

    fun catalog(entries: List<StoredSupporterRecognition>): SupporterCatalog =
        json.catalog(entries.map { it.publicValue })

    private fun validate(entries: List<StoredSupporterRecognition>) {
        if (entries.size > json.maxItems || entries.any { it.version < 1L } ||
            entries.map { it.platform to it.key }.toSet().size != entries.size) throw SupportersUnavailableException()
        val public = catalog(entries)
        val array = json.mapper.createArrayNode().addAll(public.items)
        // The server's bounded generated cursor/envelope needs room too. Never
        // commit a projection which is already too large to serve publicly.
        if (json.encode(array).size > json.maxSourceBytes - 1024) throw SupportersUnavailableException()
        for (entry in entries) {
            val value = json.project(entry.publicValue)
            if (entry.platform != value.platform || entry.key != value.key || !samePublicValue(entry.publicValue, value.publicValue)) {
                throw SupportersUnavailableException()
            }
        }
    }

    private fun fields(value: JsonNode, names: Set<String>) {
        if (!value.isObject || value.properties().map { it.key }.toSet() != names) throw SupportersUnavailableException()
    }

    // Compare the canonical persisted representation, not Jackson's distinct
    // IntNode/LongNode classes for the same integer token. Extra/private fields
    // and noncanonical representation still fail this internal-format check.
    private fun samePublicValue(left: JsonNode, right: JsonNode): Boolean =
        json.encode(left).contentEquals(json.encode(right))
}
