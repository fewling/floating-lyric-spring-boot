package com.floating.lyrics.core.supporters

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

@Configuration
internal class SupporterCatalogSources {
    @Bean
    @Profile("local-fixture")
    fun persistedSyntheticSupporters(@Value("\${local.supporters-file:}") file: String): SupporterCatalogReadPort =
        LocalSupporterCatalogAdapter(file)

    @Bean
    @Profile("!local-fixture")
    fun unconfiguredSupporters(): SupporterCatalogReadPort = SupporterCatalogReadPort {
        throw SupportersUnavailableException()
    }
}

/** Local synthetic read only. No default catalog, cloud connection, inbox or provider writer. */
internal class LocalSupporterCatalogAdapter(private val file: String) : SupporterCatalogReadPort {
    override fun read(): SupporterCatalog = try {
        if (file.isBlank()) throw SupportersUnavailableException()
        val path = Path.of(file)
        if (!path.isAbsolute || !Files.isRegularFile(path)) throw SupportersUnavailableException()
        val bytes = Files.newInputStream(path).use { it.readNBytes(maxSourceBytes + 1) }
        if (bytes.size > maxSourceBytes) throw SupportersUnavailableException()
        val source = mapper.readTree(
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString(),
        )
        if (!source.isObject || exactLong(source.get("schemaVersion")) != 1L) throw SupportersUnavailableException()
        val items = source.get("items")
        if (items?.isArray != true || items.size() > maxItems) throw SupportersUnavailableException()
        val refresh = if (source.has("pollAfterSeconds")) exactLong(source.get("pollAfterSeconds")) else 300L
        if (refresh !in 30L..300L) throw SupportersUnavailableException()
        val seen = mutableSetOf<Pair<String, String>>()
        val projected = items.toList().map { item ->
            val recognition = project(item)
            if (!seen.add(recognition.platform to recognition.key)) throw SupportersUnavailableException()
            recognition
        }.sortedWith(
            compareBy<Recognition> { if (it.platform == "afdian") 0 else 1 }
                .thenByDescending { it.rank }
                .thenByDescending { it.orderingInstant }
                .thenBy { it.key },
        )
        SupporterCatalog(projected.map { it.publicValue }, refresh.toInt())
    } catch (_: Exception) {
        // Do not expose filesystem paths, parser content, credentials or private event values.
        throw SupportersUnavailableException()
    }

    private fun project(source: JsonNode): Recognition {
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
        // Enumerate public fields. Never serialize the source object or private event/history data.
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

    private fun instant(source: JsonNode, name: String): Instant {
        val value = text(source, name)
        if (!utcRfc3339.matches(value)) throw SupportersUnavailableException()
        // OffsetDateTime rejects invalid dates and leap seconds instead of normalizing them.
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

    private fun exactLong(value: JsonNode?): Long {
        if (value?.isNumber != true) throw SupportersUnavailableException()
        return value.decimalValue().longValueExact()
    }

    private data class Recognition(
        val platform: String,
        val key: String,
        val rank: Long,
        val orderingInstant: Instant,
        val publicValue: ObjectNode,
    )

    companion object {
        private const val maxSourceBytes = 1_048_576
        private const val maxItems = 10_000
        private val utcRfc3339 = Regex(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-5][0-9](?:\\.[0-9]{1,6})?(?:Z|\\+00:00)",
        )
        private val mapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()
    }
}
