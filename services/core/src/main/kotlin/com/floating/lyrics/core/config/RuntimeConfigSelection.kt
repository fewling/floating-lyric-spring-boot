package com.floating.lyrics.core.config

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** One request's public policy and separate, storage-only delivery metadata. */
internal class RuntimeConfigSelection private constructor(
    val policy: JsonNode,
    val refreshAfterSeconds: Int,
) {
    companion object {
        fun fromLocalFixture(value: JsonNode): RuntimeConfigSelection {
            if (value !is ObjectNode) throw RuntimeConfigUnavailableException()
            val refreshAfterSeconds = if (value.has("pollAfterSeconds")) {
                val metadata = value.get("pollAfterSeconds")
                if (!metadata.isNumber) throw RuntimeConfigUnavailableException()
                // Exact conversion accepts 60.0 / 6e1, but never truncates a
                // fraction or overflows a large JSON number into this bound.
                val seconds = metadata.decimalValue().intValueExact()
                if (seconds !in 30..300) throw RuntimeConfigUnavailableException()
                seconds
            } else {
                300
            }
            val policy = value.deepCopy().without("pollAfterSeconds")
            return RuntimeConfigSelection(RuntimeConfigPayload.requireSupported(policy), refreshAfterSeconds)
        }
    }
}
