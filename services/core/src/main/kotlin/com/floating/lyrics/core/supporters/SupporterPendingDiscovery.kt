package com.floating.lyrics.core.supporters

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import tools.jackson.databind.JsonNode

/** Reversible local limits, not production throughput, transport or latency promises. */
internal object SupporterPendingLimits {
    const val maxEvaluatedItems = 10
    const val maxCursorEncodedBytes = 8_192
    const val maxProjectedRowEncodedBytes = 16_384
    const val maxPageEncodedBytes = 262_144
    const val elapsedBudgetNanos = 10_000_000_000L
}

internal data class SupporterPendingRequest(
    val platform: SupporterPlatform,
    val maxEvaluatedItems: Int,
    val cursor: SupporterPendingCursor? = null,
) {
    init {
        require(maxEvaluatedItems in 1..SupporterPendingLimits.maxEvaluatedItems)
        require(cursor == null || cursor.platform == platform)
    }
}

/** A projected identity/digest candidate, never a validated original receipt. */
internal data class SupporterPendingCandidate(
    val key: SupporterEventKey,
    val rawPayloadSha256: String,
) {
    init {
        SupporterPendingKeys.sortKey(key)
        require(rawPayloadSha256.matches(Regex("[0-9a-f]{64}")))
    }
}

internal data class SupporterPendingPage(
    val platform: SupporterPlatform,
    val candidates: List<SupporterPendingCandidate>,
    val evaluatedCount: Int,
    val continuation: String?,
) {
    init {
        require(evaluatedCount in 0..SupporterPendingLimits.maxEvaluatedItems)
        require(candidates.size <= evaluatedCount && candidates.all { it.key.platform == platform })
    }

    val returnedCount: Int get() = candidates.size
    val queryCount: Int get() = 1
    val endOfPass: Boolean get() = continuation == null
}

internal interface SupporterPendingDiscovery {
    fun discover(request: SupporterPendingRequest, budget: SupporterPendingDiscoveryBudget): SupporterPendingPage
}

/** One invocation's monotonic admission budget, shared with the final CLI encoder. */
internal class SupporterPendingDiscoveryBudget(
    private val monotonicNanos: () -> Long = System::nanoTime,
) {
    private val started = readNanos()
    private var last = started

    fun remainingNanos(): Long {
        val now = readNanos()
        // nanoTime has an arbitrary signed origin. Subtraction also handles its
        // wrap for intervals far shorter than half the Long range, as this is.
        val elapsed = now - started
        if (now - last < 0L || elapsed < 0L || elapsed >= SupporterPendingLimits.elapsedBudgetNanos) unavailable()
        last = now
        return SupporterPendingLimits.elapsedBudgetNanos - elapsed
    }

    fun acceptEncodedPage(actualByteCount: Int) {
        if (actualByteCount !in 1..SupporterPendingLimits.maxPageEncodedBytes) unavailable()
        remainingNanos()
    }

    private fun readNanos(): Long = try { monotonicNanos() } catch (_: Exception) { unavailable() }
    private fun unavailable(): Nothing = throw SupportersUnavailableException()
}

/** Plain key values only: no SDK response, expiry or authentication claim. */
internal data class SupporterPendingCursor(
    val inboxTable: String,
    val namespace: String,
    val platform: SupporterPlatform,
    val partitionKey: String,
    val sortKey: String,
) {
    init {
        SupporterPendingCursorCodec.validateScope(inboxTable, namespace)
        require(partitionKey == namespace)
        SupporterPendingKeys.decode(platform, sortKey)
    }

    fun requireScope(inboxTable: String, namespace: String, platform: SupporterPlatform) {
        require(this.inboxTable == inboxTable && this.namespace == namespace && this.platform == platform)
    }
}

/** Pure pre-client parsing and lossless actual-LastEvaluatedKey encoding. */
internal object SupporterPendingCursorCodec {
    private val json = SupporterCatalogFormat
    private val fields = setOf("schemaVersion", "inboxTable", "namespace", "platform", "direction", "lastEvaluatedKey")

    fun decode(token: String?, inboxTable: String, namespace: String, platform: SupporterPlatform): SupporterPendingCursor? = input {
        validateScope(inboxTable, namespace)
        if (token == null) return@input null
        require(token.isNotEmpty() && token.length <= SupporterPendingLimits.maxCursorEncodedBytes)
        val bytes = SupporterPendingKeys.decodeBase64Url(token)
        val root = json.decodeJson(bytes, SupporterPendingLimits.maxCursorEncodedBytes)
        require(root.isObject && root.properties().map { it.key }.toSet() == fields)
        val version = root.get("schemaVersion")
        require(version?.isIntegralNumber == true && json.exactLong(version) == 1L)
        require(text(root, "direction") == "ASC" && text(root, "platform") == platform.wireName)
        val key = requireNotNull(root.get("lastEvaluatedKey"))
        require(key.isObject && key.properties().map { it.key }.toSet() == setOf("pk", "sk"))
        val cursor = SupporterPendingCursor(text(root, "inboxTable"), text(root, "namespace"), platform,
            text(key, "pk"), text(key, "sk"))
        cursor.requireScope(inboxTable, namespace, platform)
        require(encode(cursor) == token)
        cursor
    }

    fun encode(cursor: SupporterPendingCursor): String {
        val value = json.mapper.createObjectNode().put("schemaVersion", 1).put("inboxTable", cursor.inboxTable)
            .put("namespace", cursor.namespace).put("platform", cursor.platform.wireName).put("direction", "ASC")
        value.set("lastEvaluatedKey", json.mapper.createObjectNode().put("pk", cursor.partitionKey).put("sk", cursor.sortKey))
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(json.encode(value))
        require(token.length <= SupporterPendingLimits.maxCursorEncodedBytes)
        return token
    }

    internal fun validateScope(inboxTable: String, namespace: String) {
        require(inboxTable.matches(Regex("[A-Za-z0-9_.-]{3,255}")))
        require(namespace.matches(Regex("synthetic[A-Za-z0-9._-]{0,64}#supporters#v1")))
    }

    private fun text(value: JsonNode, name: String): String {
        val field = requireNotNull(value.get(name))
        require(field.isString)
        return field.stringValue()
    }

    private inline fun <T> input(operation: () -> T): T = try { operation() }
    catch (_: Exception) { throw IllegalArgumentException("Invalid pending discovery cursor.") }
}

/** The existing raw event key format, without normalizing or shortening identity. */
internal object SupporterPendingKeys {
    fun prefix(platform: SupporterPlatform): String = "event#${platform.wireName}#"

    fun sortKey(key: SupporterEventKey): String {
        require(key.eventId.isNotEmpty())
        val encoded = prefix(key.platform) + Base64.getUrlEncoder().withoutPadding().encodeToString(utf8(key.eventId))
        require(encoded.length <= 1_024)
        return encoded
    }

    fun decode(platform: SupporterPlatform, sortKey: String): SupporterEventKey {
        val expectedPrefix = prefix(platform)
        require(sortKey.length <= 1_024 && sortKey.startsWith(expectedPrefix))
        val bytes = decodeBase64Url(sortKey.substring(expectedPrefix.length))
        val id = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val key = SupporterEventKey(platform, id)
        require(SupporterPendingKeys.sortKey(key) == sortKey)
        return key
    }

    fun decodeBase64Url(value: String): ByteArray {
        require(value.isNotEmpty() && value.matches(Regex("[A-Za-z0-9_-]+")))
        val bytes = Base64.getUrlDecoder().decode(value)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value)
        return bytes
    }

    private fun utf8(value: String): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(encoded.remaining()).also { encoded.get(it) }
    }
}
