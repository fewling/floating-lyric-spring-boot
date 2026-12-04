package com.floating.lyrics.core.config

import java.math.BigDecimal
import tools.jackson.databind.JsonNode

/** Validate the existing wire schema before HTTP validators can confirm it. */
internal object RuntimeConfigPayload {
    private val revision = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val families = setOf("gpt", "gemini", "deepseek")
    private val providers = setOf("ai_logic", "cloud_function")

    fun requireSupported(value: JsonNode): JsonNode {
        if (!supported(value)) throw RuntimeConfigUnavailableException()
        return value
    }

    private fun supported(value: JsonNode): Boolean =
        value.isObject &&
            value.get("schemaVersion")?.let { it.isNumber && it.decimalValue().compareTo(BigDecimal.ONE) == 0 } == true &&
            value.get("revision")?.let { it.isString && revision.matches(it.stringValue()) } == true &&
            featureFlag(value.get("featureFlag")) &&
            optional(value, "forceUpdateConfig", ::forceUpdate)

    private fun optional(value: JsonNode, name: String, validate: (JsonNode?) -> Boolean): Boolean =
        !value.has(name) || validate(value.get(name))

    private fun string(value: JsonNode?): Boolean = value?.isString == true

    private fun boolean(value: JsonNode?): Boolean = value?.isBoolean == true

    private fun versionGate(value: JsonNode?): Boolean =
        value?.isObject == true &&
            optional(value, "minVersion", ::string) &&
            optional(value, "excludedVersions") { it?.isArray == true && it.all(::string) }

    private fun featureFlag(value: JsonNode?): Boolean =
        value?.isObject == true &&
            boolean(value.get("isAiTranslatorEnabled")) &&
            value.get("aiTranslatorProviders")?.let { it.isArray && it.all(::provider) } == true &&
            optional(value, "isLyricChoreographyEnabled", ::boolean) &&
            optional(value, "versionGate", ::versionGate)

    private fun provider(value: JsonNode?): Boolean =
        value?.isObject == true &&
            boolean(value.get("isEnabled")) &&
            string(value.get("displayName")) &&
            value.get("translators")?.let { it.isArray && it.all(::translator) } == true &&
            optional(value, "imgUrl", ::string) &&
            optional(value, "versionGate", ::versionGate)

    private fun translator(value: JsonNode?): Boolean =
        value?.isObject == true &&
            boolean(value.get("isEnabled")) &&
            string(value.get("displayName")) &&
            string(value.get("id")) &&
            value.get("family")?.let { it.isString && it.stringValue() in families } == true &&
            value.get("provider")?.let { it.isString && it.stringValue() in providers } == true &&
            optional(value, "description", ::string) &&
            optional(value, "versionGate", ::versionGate)

    private fun forceUpdate(value: JsonNode?): Boolean =
        value?.isObject == true &&
            string(value.get("minimumVersionAndroid")) &&
            optional(value, "forceUpdate", ::boolean) &&
            optional(value, "changelog", ::string)
}
