package com.floating.lyrics.core.restriction

/** Exact synthetic local identity; never normalize or concatenate its fields. */
internal data class LocalModelTarget(val provider: String, val family: String, val id: String) {
    init {
        if (provider !in setOf("ai_logic", "cloud_function") || family !in setOf("gpt", "gemini", "deepseek") ||
            id.isEmpty() || id.length > 512 || id.toByteArray(Charsets.UTF_8).size > 1_024
        ) throw LocalRestrictionCommandException()
        var index = 0
        while (index < id.length) {
            val character = id[index++]
            if (Character.isISOControl(character) || Character.isLowSurrogate(character)) {
                throw LocalRestrictionCommandException()
            }
            if (Character.isHighSurrogate(character)) {
                if (index >= id.length || !Character.isLowSurrogate(id[index++])) throw LocalRestrictionCommandException()
            }
        }
    }
}
