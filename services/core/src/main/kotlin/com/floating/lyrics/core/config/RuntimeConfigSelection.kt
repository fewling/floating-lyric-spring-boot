package com.floating.lyrics.core.config

import com.floating.lyrics.core.restriction.LocalBaselineIdentity
import com.floating.lyrics.core.restriction.LocalModelTarget
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** One request's public policy and separate, storage-only delivery metadata. */
internal class RuntimeConfigSelection private constructor(
    val policy: JsonNode,
    val refreshAfterSeconds: Int,
    val baselineIdentity: LocalBaselineIdentity? = null,
) {
    /** A local restriction only narrows already-validated baseline AI switches. */
    fun restrictAi(): RuntimeConfigSelection {
        val restricted = (policy as ObjectNode).deepCopy()
        val flags = restricted.get("featureFlag") as ObjectNode
        flags.put("isAiTranslatorEnabled", false)
        if (flags.has("isLyricChoreographyEnabled")) flags.put("isLyricChoreographyEnabled", false)
        return RuntimeConfigSelection(restricted, refreshAfterSeconds, baselineIdentity)
    }

    /** Match exact target fields without applying local operator bounds to the baseline. */
    fun restrictModels(targets: Set<LocalModelTarget>): RuntimeConfigSelection {
        if (targets.isEmpty()) return this
        val restricted = (policy as ObjectNode).deepCopy()
        for (group in restricted.get("featureFlag").get("aiTranslatorProviders")) {
            for (translator in group.get("translators")) {
                if (targets.any { target ->
                        target.provider == translator.get("provider").stringValue() &&
                            target.family == translator.get("family").stringValue() &&
                            target.id == translator.get("id").stringValue()
                    }
                ) {
                    (translator as ObjectNode).put("isEnabled", false)
                }
            }
        }
        return RuntimeConfigSelection(restricted, refreshAfterSeconds, baselineIdentity)
    }

    companion object {
        fun fromLocalArtifact(value: JsonNode, identity: LocalBaselineIdentity): RuntimeConfigSelection {
            val selected = fromLocalFixture(value)
            return RuntimeConfigSelection(selected.policy, selected.refreshAfterSeconds, identity)
        }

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
