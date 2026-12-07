package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Private declaration evidence, never provider-signed attestation or a public supporter field. */
internal data class LocalAfdianSourceProvenance(
    val hintedOrderId: String,
    val canonicalOrderId: String,
    val canonicalOrderPage: Int,
) {
    init {
        identity(hintedOrderId)
        identity(canonicalOrderId)
        if (canonicalOrderPage !in 1..maxOrderPages) throw SupportersUnavailableException()
    }

    fun toJson(): ObjectNode = SupporterCatalogFormat.mapper.createObjectNode().put("schemaVersion", 1)
        .put("policy", policy).put("hintedOrderId", hintedOrderId).put("canonicalOrderId", canonicalOrderId)
        .put("canonicalOrderPage", canonicalOrderPage)

    companion object {
        const val field = "_afdianSource"
        const val maxOrderPages = 4
        private const val policy = "NEWEST_VERIFIED_PAID_ORDER_PREFIX"

        fun decode(value: JsonNode, expectedHint: String): LocalAfdianSourceProvenance {
            val fields = setOf("schemaVersion", "policy", "hintedOrderId", "canonicalOrderId", "canonicalOrderPage")
            if (!value.isObject || value.properties().map { it.key }.toSet() != fields ||
                SupporterCatalogFormat.exactLong(value.get("schemaVersion")) != 1L || text(value, "policy") != policy ||
                text(value, "hintedOrderId") != expectedHint) throw SupportersUnavailableException()
            val page = SupporterCatalogFormat.exactLong(value.get("canonicalOrderPage"))
            if (page !in 1L..maxOrderPages.toLong()) throw SupportersUnavailableException()
            return LocalAfdianSourceProvenance(expectedHint, text(value, "canonicalOrderId"), page.toInt())
        }

        private fun text(value: JsonNode, name: String): String {
            val item = value.get(name)
            if (item?.isString != true) throw SupportersUnavailableException()
            return item.stringValue()
        }

        private fun identity(value: String) {
            if (value.isEmpty()) throw SupportersUnavailableException()
            try {
                Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
            } catch (_: Exception) { throw SupportersUnavailableException() }
        }
    }
}
