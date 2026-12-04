package com.floating.lyrics.core.supporters

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@RestController
internal class SupportersController(private val catalog: SupporterCatalogReadPort) {
    @GetMapping("/v1/supporters", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun read(
        @RequestParam parameters: MultiValueMap<String, String>,
        @RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<ByteArray> {
        val requestedLimit = single(parameters, "limit")
        val limit = if (requestedLimit == null) 50 else {
            if (!Regex("[0-9]{1,3}").matches(requestedLimit)) throw InvalidSupportersRequestException()
            requestedLimit.toInt().also { if (it !in 1..100) throw InvalidSupportersRequestException() }
        }
        val cursor = single(parameters, "cursor")
        val selected = catalog.read()
        val items = mapper.createArrayNode().addAll(selected.items)
        val catalogBytes = mapper.writeValueAsBytes(items)
        if (catalogBytes.size > maxPublicBytes) throw SupportersUnavailableException()
        val revision = sha256(catalogBytes)
        val offset = if (cursor == null) 0 else offset(cursor, revision, limit, selected.items.size)
        val end = minOf(offset + limit, selected.items.size)
        val page = mapper.createArrayNode().addAll(selected.items.subList(offset, end))
        val next = if (end < selected.items.size) {
            val payload = mapper.createObjectNode().put("version", 1).put("revision", revision)
                .put("limit", limit).put("offset", end)
            Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(payload))
        } else null
        val representation = mapper.createObjectNode().put("schemaVersion", 1).put("revision", revision).set("items", page)
        if (next == null) representation.putNull("nextCursor") else representation.put("nextCursor", next)
        val body = mapper.writeValueAsBytes(
            representation,
        )
        if (body.size > maxPublicBytes) throw SupportersUnavailableException()
        // Spring Web 7's automatic GET comparison handles concrete/weak tags,
        // but not the existence wildcard. Validate source/cursor/bytes first.
        val wildcard = ifNoneMatch?.trim() == "*"
        val response = ResponseEntity.status(if (wildcard) HttpStatus.NOT_MODIFIED else HttpStatus.OK)
            .contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noCache())
            .header("Supporters-Refresh-After", selected.refreshAfterSeconds.toString())
            .eTag("\"${sha256(body)}\"")
        return if (wildcard) response.build() else response.body(body)
    }

    private fun single(parameters: MultiValueMap<String, String>, name: String): String? {
        val values = parameters[name] ?: return null
        if (values.size != 1) throw InvalidSupportersRequestException()
        return values.single()
    }

    private fun offset(cursor: String, revision: String, limit: Int, size: Int): Int = try {
        if (cursor.length !in 1..4096 || !Regex("[A-Za-z0-9_-]+").matches(cursor)) {
            throw InvalidSupportersRequestException()
        }
        val bytes = Base64.getUrlDecoder().decode(cursor)
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != cursor) {
            throw InvalidSupportersRequestException()
        }
        val payload = mapper.readTree(Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString())
        if (!payload.isObject || payload.properties().map { it.key }.toSet() != setOf("version", "revision", "limit", "offset") ||
            exactInt(payload.get("version")) != 1 || exactInt(payload.get("limit")) != limit ||
            payload.get("revision")?.isString != true || payload.get("revision").stringValue() != revision
        ) throw InvalidSupportersRequestException()
        exactInt(payload.get("offset")).also {
            if (it <= 0 || it >= size || it % limit != 0) throw InvalidSupportersRequestException()
        }
    } catch (_: Exception) {
        throw InvalidSupportersRequestException()
    }

    private fun exactInt(value: JsonNode?): Int {
        if (value?.isNumber != true) throw InvalidSupportersRequestException()
        return value.decimalValue().intValueExact()
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    companion object {
        private const val maxPublicBytes = 1_048_576
        private val mapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()
    }
}
