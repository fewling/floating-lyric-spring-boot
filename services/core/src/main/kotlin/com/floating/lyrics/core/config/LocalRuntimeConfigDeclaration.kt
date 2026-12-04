package com.floating.lyrics.core.config

import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Private synthetic operator declaration, not a public wire DTO or release permission. */
internal data class LocalRuntimeConfigDeclaration(
    val endpoint: URI,
    val table: String,
    val namespace: String,
    val operationId: String,
    val expectedGeneration: Long,
    val artifactDirectory: Path,
    val artifactSha256: String,
    val schemaSha256: String,
    val sourceCommit: String,
    val sourcePath: String,
    val schemaCommit: String,
) {
    /** Exact artifact/compatibility validation only; never a Git or general-schema verifier. */
    fun verifyArtifact() {
        val directory = canonical(artifactDirectory, directory = true)
        val file = canonical(directory.resolve("$artifactSha256.json"), directory = false)
        val bytes = bounded(file, RuntimeConfigArtifactReader.maxArtifactBytes)
        RuntimeConfigArtifactReader.read(bytes, artifactSha256, schemaSha256,
            expectedSourceCommit = sourceCommit, expectedSchemaCommit = schemaCommit)
        val actualPath = mapper.readTree(decode(bytes)).get("source").get("path")
        if (!actualPath.isString || actualPath.stringValue() != sourcePath) {
            throw RuntimeConfigUnavailableException()
        }
        if (canonical(directory, directory = true) != directory || canonical(file, directory = false) != file) {
            throw RuntimeConfigUnavailableException()
        }
    }

    companion object {
        private const val maxDeclarationBytes = 65_536
        private val fields = setOf("formatVersion", "endpoint", "table", "namespace", "operationId", "expectedGeneration",
            "artifactDirectory", "artifactSha256", "schemaSha256", "sourceCommit", "sourcePath", "schemaCommit")
        private val digest = Regex("[0-9a-f]{64}")
        private val commit = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
        private val mapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()

        fun read(file: String): LocalRuntimeConfigDeclaration = try {
            val path = canonical(Path.of(file), directory = false)
            val text = decode(bounded(path, maxDeclarationBytes))
            rejectNegativeNumbers(text)
            val source = mapper.readTree(text)
            if (!source.isObject || source.properties().map { it.key }.toSet() != fields ||
                integer(source.get("formatVersion")) != 1L
            ) invalid()
            val generation = integer(source.get("expectedGeneration"))
            // The next generation must also fit before any future SDK write.
            if (generation < 0L || generation == Long.MAX_VALUE) invalid()
            val endpoint = URI(text(source, "endpoint"))
            if (endpoint.scheme != "http" || endpoint.host != "127.0.0.1" || endpoint.port !in 1..65535 ||
                endpoint.rawAuthority != "127.0.0.1:${endpoint.port}" || endpoint.rawPath !in setOf("", "/") ||
                endpoint.rawQuery != null || endpoint.rawFragment != null || endpoint.rawUserInfo != null
            ) invalid()
            val table = text(source, "table")
            val namespace = text(source, "namespace")
            val operation = text(source, "operationId")
            val artifactDigest = text(source, "artifactSha256")
            val schemaDigest = text(source, "schemaSha256")
            val sourceCommit = text(source, "sourceCommit")
            val sourcePath = text(source, "sourcePath")
            val schemaCommit = text(source, "schemaCommit")
            if (!Regex("[A-Za-z0-9_.-]{3,255}").matches(table) ||
                !Regex("synthetic[A-Za-z0-9._-]{0,64}#config#v1").matches(namespace) ||
                !Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(operation) ||
                !digest.matches(artifactDigest) || !digest.matches(schemaDigest) ||
                !commit.matches(sourceCommit) || !commit.matches(schemaCommit) ||
                !Regex("[A-Za-z0-9._/-]+").matches(sourcePath) ||
                sourcePath.split('/').any { it.isEmpty() || it == "." || it == ".." }
            ) invalid()
            val directory = canonical(Path.of(text(source, "artifactDirectory")), directory = true)
            LocalRuntimeConfigDeclaration(endpoint, table, namespace, operation, generation, directory,
                artifactDigest, schemaDigest, sourceCommit, sourcePath, schemaCommit)
        } catch (_: Exception) {
            throw LocalRuntimeConfigCommandException()
        }

        private fun integer(value: JsonNode?): Long {
            if (value?.isIntegralNumber != true) invalid()
            return value.decimalValue().longValueExact()
        }

        private fun rejectNegativeNumbers(text: String) {
            // The only numeric fields are nonnegative integers. Preserve the
            // lexical distinction between canonical 0 and JSON's negative zero.
            var quoted = false
            var escaped = false
            for (character in text) {
                if (quoted) {
                    if (escaped) escaped = false
                    else when (character) {
                        '\\' -> escaped = true
                        '"' -> quoted = false
                        else -> Unit
                    }
                } else when (character) {
                    '"' -> quoted = true
                    '-' -> invalid()
                    else -> Unit
                }
            }
        }

        private fun text(value: JsonNode, name: String): String {
            val field = value.get(name)
            if (field?.isString != true || field.stringValue().isEmpty()) invalid()
            val text = field.stringValue()
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text))
            return text
        }

        private fun canonical(path: Path, directory: Boolean): Path {
            if (!path.isAbsolute || path != path.normalize()) invalid()
            var current = path.root ?: invalid()
            for (part in path) {
                current = current.resolve(part)
                if (Files.isSymbolicLink(current)) invalid()
            }
            if ((if (directory) !Files.isDirectory(path, NOFOLLOW_LINKS) else !Files.isRegularFile(path, NOFOLLOW_LINKS)) ||
                path.toRealPath() != path
            ) invalid()
            return path
        }

        private fun bounded(path: Path, limit: Int): ByteArray {
            val bytes = Files.newByteChannel(path, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
                Channels.newInputStream(channel).use { it.readNBytes(limit + 1) }
            }
            if (bytes.size > limit || path.toRealPath() != path) invalid()
            return bytes
        }

        private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()

        private fun invalid(): Nothing = throw LocalRuntimeConfigCommandException()
    }
}

internal class LocalRuntimeConfigCommandException : RuntimeException()
