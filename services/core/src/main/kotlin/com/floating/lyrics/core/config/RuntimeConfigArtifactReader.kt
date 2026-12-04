package com.floating.lyrics.core.config

import com.floating.lyrics.core.restriction.LocalBaselineIdentity
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Explicitly local artifact projection; this is not a production release path. */
internal object RuntimeConfigArtifactReader {
    private val mapper = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()
    private val objectId = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
    private val digest = Regex("[0-9a-f]{64}")
    private val path = Regex("[A-Za-z0-9._/-]+")
    const val maxArtifactBytes = 1_048_576
    private const val maxConfigurationBytes = 524_288

    fun read(
        file: String,
        expectedDigest: String,
        expectedSchemaDigest: String,
        expectedSourceCommit: String? = null,
        expectedSchemaCommit: String? = null,
    ): RuntimeConfigSelection {
        requirePins(expectedDigest, expectedSchemaDigest, expectedSourceCommit, expectedSchemaCommit)
        val bytes = Files.newInputStream(Path.of(file)).use { it.readNBytes(maxArtifactBytes + 1) }
        return read(bytes, expectedDigest, expectedSchemaDigest, expectedSourceCommit, expectedSchemaCommit)
    }

    /** Same strict parse/projection for a caller-owned bounded, no-follow file read. */
    fun read(
        bytes: ByteArray,
        expectedDigest: String,
        expectedSchemaDigest: String,
        expectedSourceCommit: String? = null,
        expectedSchemaCommit: String? = null,
    ): RuntimeConfigSelection {
        requirePins(expectedDigest, expectedSchemaDigest, expectedSourceCommit, expectedSchemaCommit)
        if (bytes.size > maxArtifactBytes || sha256(bytes) != expectedDigest) {
            throw RuntimeConfigUnavailableException()
        }
        val artifact = objectWith(parse(bytes), setOf("formatVersion", "source", "schema", "configurationBase64"))
        val format = artifact.get("formatVersion")
        if (!format.isNumber || format.decimalValue().compareTo(BigDecimal.ONE) != 0) {
            throw RuntimeConfigUnavailableException()
        }
        val source = objectWith(artifact.get("source"), setOf("commit", "path", "sha256"))
        val schema = objectWith(artifact.get("schema"), setOf("commit", "path", "definition", "sha256"))
        if (!objectId.matches(text(source, "commit")) || !objectId.matches(text(schema, "commit")) ||
            (expectedSourceCommit != null && text(source, "commit") != expectedSourceCommit) ||
            (expectedSchemaCommit != null && text(schema, "commit") != expectedSchemaCommit) ||
            !portablePath(text(source, "path")) || !digest.matches(text(source, "sha256")) ||
            text(schema, "path") != "dtos/runtime_config.yaml" ||
            text(schema, "definition") != "RuntimeConfigResponseDTO" || text(schema, "sha256") != expectedSchemaDigest
        ) {
            throw RuntimeConfigUnavailableException()
        }
        val encoded = text(artifact, "configurationBase64")
        val configuration = Base64.getDecoder().decode(encoded)
        if (configuration.size > maxConfigurationBytes || Base64.getEncoder().encodeToString(configuration) != encoded ||
            sha256(configuration) != text(source, "sha256")
        ) {
            throw RuntimeConfigUnavailableException()
        }
        return RuntimeConfigSelection.fromLocalArtifact(parse(configuration),
            LocalBaselineIdentity(expectedDigest, expectedSchemaDigest, text(source, "commit")))
    }

    private fun requirePins(
        expectedDigest: String,
        expectedSchemaDigest: String,
        expectedSourceCommit: String?,
        expectedSchemaCommit: String?,
    ) {
        if (!digest.matches(expectedDigest) || !digest.matches(expectedSchemaDigest) ||
            (expectedSourceCommit != null && !objectId.matches(expectedSourceCommit)) ||
            (expectedSchemaCommit != null && !objectId.matches(expectedSchemaCommit))
        ) {
            throw RuntimeConfigUnavailableException()
        }
    }

    private fun objectWith(value: JsonNode?, fields: Set<String>): JsonNode {
        if (value?.isObject != true || value.properties().map { it.key }.toSet() != fields) {
            throw RuntimeConfigUnavailableException()
        }
        return value
    }

    private fun text(value: JsonNode, name: String): String {
        val field = value.get(name)
        if (field?.isString != true) throw RuntimeConfigUnavailableException()
        return field.stringValue()
    }

    private fun portablePath(value: String): Boolean =
        path.matches(value) && value.split('/').none { it.isEmpty() || it == "." || it == ".." }

    private fun parse(bytes: ByteArray): JsonNode = mapper.readTree(
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString(),
    )

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
