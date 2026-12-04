package com.floating.lyrics.core.supporters

import tools.jackson.databind.node.ObjectNode

/** One shared catalog authority for Afdian and Ko-fi; not an identity or payment authority. */
internal fun interface SupporterCatalogReadPort {
    fun read(): SupporterCatalog
}

/** A complete, validated, deterministically ordered public recognition snapshot. */
internal data class SupporterCatalog(
    val items: List<ObjectNode>,
    val refreshAfterSeconds: Int,
)

class SupportersUnavailableException : RuntimeException("Supporter recognition is unavailable.")

class InvalidSupportersRequestException : RuntimeException("Supporter request is invalid.")
