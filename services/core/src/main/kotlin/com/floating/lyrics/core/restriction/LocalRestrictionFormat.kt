package com.floating.lyrics.core.restriction

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal data class LocalRestrictionStatus(
    val restricted: Boolean,
    val confirmedOperationCount: Int,
    val unconfirmedOperationCount: Int,
)

internal data class LocalDisableResult(
    val operationId: String,
    val recordedAt: String,
    val confirmed: Boolean,
    val receiptSha256: String?,
)

internal class LocalRestrictionUnavailableException : RuntimeException()
internal class LocalRestrictionConflictException : RuntimeException()
internal class LocalRestrictionCommandException : RuntimeException()

internal data class LocalAuditEvent(val operationId: String, val recordedAt: String, val reasonCode: String)
internal data class LocalSnapshot(val storeId: String, val events: List<LocalAuditEvent>)

/** Private synthetic format only; not an AWS authorization or journal protocol. */
internal object LocalRestrictionFormat {
    const val maxEvents = 1_024
    private val token = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val reason = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun validateCommand(operationId: String, reasonCode: String) {
        if (!token.matches(operationId) || !reason.matches(reasonCode)) throw LocalRestrictionCommandException()
    }

    fun read(path: Path, limit: Int = 1_048_576): JsonNode {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw LocalRestrictionUnavailableException()
        val bytes = Files.newInputStream(path).use { it.readNBytes(limit + 1) }
        if (bytes.size > limit) throw LocalRestrictionUnavailableException()
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return mapper.readTree(text)
    }

    fun snapshot(value: JsonNode): LocalSnapshot {
        fields(value, setOf("formatVersion", "synthetic", "storeId", "events"))
        marker(value)
        val storeId = storeId(value)
        val eventsNode = value.get("events")
        if (!eventsNode.isArray || eventsNode.size() > maxEvents) throw LocalRestrictionUnavailableException()
        val events = (0 until eventsNode.size()).map { event(eventsNode.get(it)) }
        if (events.map { it.operationId }.toSet().size != events.size) throw LocalRestrictionUnavailableException()
        return LocalSnapshot(storeId, events)
    }

    fun snapshotBytes(snapshot: LocalSnapshot): ByteArray {
        val node = base(snapshot.storeId)
        val events = node.putArray("events")
        snapshot.events.forEach { events.add(eventNode(it)) }
        return bytes(node)
    }

    fun journalMarkerBytes(storeId: String): ByteArray = bytes(base(storeId))

    fun validateJournalMarker(value: JsonNode, expectedStoreId: String) {
        fields(value, setOf("formatVersion", "synthetic", "storeId"))
        marker(value)
        if (storeId(value) != expectedStoreId) throw LocalRestrictionUnavailableException()
    }

    fun journalBytes(storeId: String, event: LocalAuditEvent): ByteArray {
        val node = base(storeId)
        node.set("event", eventNode(event))
        return bytes(node)
    }

    fun journalFileName(event: LocalAuditEvent): String =
        "event-" + sha256(event.operationId.toByteArray(Charsets.UTF_8)) + ".json"

    fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun event(value: JsonNode): LocalAuditEvent {
        fields(value, setOf("operationId", "action", "actor", "recordedAt", "reasonCode"))
        val operationId = text(value, "operationId")
        val reasonCode = text(value, "reasonCode")
        if (!token.matches(operationId) || !reason.matches(reasonCode) ||
            text(value, "action") != "DISABLE_AI" || text(value, "actor") != "synthetic-local-operator"
        ) throw LocalRestrictionUnavailableException()
        val at = text(value, "recordedAt")
        if (at.length > 64 || Instant.parse(at).toString() != at) throw LocalRestrictionUnavailableException()
        return LocalAuditEvent(operationId, at, reasonCode)
    }

    private fun eventNode(event: LocalAuditEvent): ObjectNode = mapper.createObjectNode()
        .put("operationId", event.operationId).put("action", "DISABLE_AI")
        .put("actor", "synthetic-local-operator").put("recordedAt", event.recordedAt).put("reasonCode", event.reasonCode)

    private fun base(storeId: String): ObjectNode = mapper.createObjectNode()
        .put("formatVersion", 1).put("synthetic", true).put("storeId", storeId)

    private fun bytes(value: JsonNode): ByteArray = (value.toString() + "\n").toByteArray(Charsets.UTF_8)

    private fun fields(value: JsonNode?, names: Set<String>) {
        if (value?.isObject != true || value.properties().map { it.key }.toSet() != names) {
            throw LocalRestrictionUnavailableException()
        }
    }

    private fun marker(value: JsonNode) {
        if (!value.get("formatVersion").isInt || value.get("formatVersion").intValue() != 1 ||
            !value.get("synthetic").isBoolean || !value.get("synthetic").booleanValue()
        ) throw LocalRestrictionUnavailableException()
    }

    private fun storeId(value: JsonNode): String {
        val id = text(value, "storeId")
        if (id.length != 36 || UUID.fromString(id).toString() != id) throw LocalRestrictionUnavailableException()
        return id
    }

    private fun text(value: JsonNode, field: String): String {
        val text = value.get(field)
        if (text?.isString != true) throw LocalRestrictionUnavailableException()
        return text.stringValue()
    }
}
