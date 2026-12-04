package com.floating.lyrics.core.supporters

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.OffsetDateTime
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** One strict public allowlist/date/integer/order authority for file and shared store. */
internal object SupporterCatalogFormat {
    const val maxSourceBytes = 1_048_576
    const val maxItems = 10_000
    val mapper: JsonMapper = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()

    fun decodeCatalog(bytes: ByteArray): SupporterCatalog {
        val source = decodeJson(bytes, maxSourceBytes)
        if (!source.isObject || exactLong(source.get("schemaVersion")) != 1L) throw SupportersUnavailableException()
        val items = source.get("items")
        if (items?.isArray != true) throw SupportersUnavailableException()
        val refresh = if (source.has("pollAfterSeconds")) exactLong(source.get("pollAfterSeconds")) else 300L
        if (refresh !in 30L..300L) throw SupportersUnavailableException()
        return catalog(items.toList(), refresh.toInt())
    }

    fun catalog(items: List<JsonNode>, refreshAfterSeconds: Int = 300): SupporterCatalog {
        if (items.size > maxItems || refreshAfterSeconds !in 30..300) throw SupportersUnavailableException()
        val seen = mutableSetOf<Pair<String, String>>()
        val projected = items.map { item ->
            val recognition = project(item)
            if (!seen.add(recognition.platform to recognition.key)) throw SupportersUnavailableException()
            recognition
        }.sortedWith(
            compareBy<Recognition> { if (it.platform == "afdian") 0 else 1 }
                .thenByDescending { it.rank }
                .thenByDescending { it.orderingInstant }
                .thenBy { it.key },
        )
        return SupporterCatalog(projected.map { it.publicValue }, refreshAfterSeconds)
    }

    fun project(source: JsonNode): Recognition {
        if (!source.isObject) throw SupportersUnavailableException()
        val platform = text(source, "platform")
        val public = mapper.createObjectNode().put("platform", platform)
        val recognition = when (platform) {
            "afdian" -> {
                val key = nonemptyText(source, "userId")
                val tier = nonemptyText(source, "tier")
                val rank = exactLong(source.get("rank"))
                val since = instant(source, "supporterSince")
                instant(source, "lastSupportAt")
                val active = source.get("active")
                if (active?.isBoolean != true) throw SupportersUnavailableException()
                public.put("userId", key).put("tier", tier).put("rank", rank)
                    .put("supporterSince", text(source, "supporterSince"))
                    .put("lastSupportAt", text(source, "lastSupportAt")).put("active", active.booleanValue())
                Recognition(platform, key, rank, since, public)
            }
            "kofi" -> {
                val key = nonemptyText(source, "id")
                val supported = instant(source, "supportedAt")
                public.put("id", key).put("supportedAt", text(source, "supportedAt"))
                Recognition(platform, key, 0L, supported, public)
            }
            else -> throw SupportersUnavailableException()
        }
        for (name in listOf("displayName", "avatarUrl")) {
            if (source.has(name)) {
                val optional = source.get(name)
                if (optional.isNull) public.putNull(name)
                else if (optional.isString) public.put(name, optional.stringValue())
                else throw SupportersUnavailableException()
            }
        }
        return recognition
    }

    fun decodeJson(bytes: ByteArray, maxBytes: Int): JsonNode {
        if (bytes.size > maxBytes) throw SupportersUnavailableException()
        return mapper.readTree(Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString())
    }

    fun encode(value: JsonNode): ByteArray = mapper.writeValueAsBytes(value)

    fun exactLong(value: JsonNode?): Long {
        if (value?.isNumber != true) throw SupportersUnavailableException()
        return value.decimalValue().longValueExact()
    }

    private fun instant(source: JsonNode, name: String): Instant {
        val value = text(source, name)
        if (!utcRfc3339.matches(value)) throw SupportersUnavailableException()
        return OffsetDateTime.parse(value).toInstant()
    }

    private fun nonemptyText(source: JsonNode, name: String): String = text(source, name).also {
        if (it.isEmpty()) throw SupportersUnavailableException()
    }

    private fun text(source: JsonNode, name: String): String {
        val value = source.get(name)
        if (value?.isString != true) throw SupportersUnavailableException()
        return value.stringValue()
    }

    data class Recognition(
        val platform: String,
        val key: String,
        val rank: Long,
        val orderingInstant: Instant,
        val publicValue: ObjectNode,
    )

    private val utcRfc3339 = Regex(
        "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-5][0-9](?:\\.[0-9]{1,6})?(?:Z|\\+00:00)",
    )
}
