package com.floating.lyrics.core.config

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import java.net.URI
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest

/** One exact local active pointer read; not an activation/release authority or paginator. */
internal class LocalActiveRuntimeConfigAdapter private constructor(
    private val client: DynamoDbClient?,
    private val settings: Settings?,
) : RuntimeConfigReadPort, AutoCloseable {
    private data class Settings(
        val table: String,
        val namespace: String,
        val directory: Path,
        val schemaDigest: String,
        val restrictions: LocalAiRestrictionStore?,
    )

    override fun read(): RuntimeConfigSelection = try {
        val selected = settings ?: unavailableRead()
        val sdk = client ?: unavailableRead()
        val item = sdk.getItem(GetItemRequest.builder().tableName(selected.table)
            .key(mapOf("pk" to string(selected.namespace), "sk" to string("active")))
            .consistentRead(true).build()).item()
        if (item.keys != pointerFields || text(item, "pk") != selected.namespace ||
            text(item, "sk") != "active" || text(item, "kind") != "runtime-config-active-v1"
        ) unavailableRead()
        generation(item.getValue("generation"))
        if (!operationId.matches(text(item, "operationId"))) unavailableRead()
        val artifactDigest = text(item, "artifactSha256")
        val schemaDigest = text(item, "schemaSha256")
        val sourceCommit = text(item, "sourceCommit")
        val schemaCommit = text(item, "schemaCommit")
        if (!digest.matches(artifactDigest) || schemaDigest != selected.schemaDigest ||
            !objectId.matches(sourceCommit) || !objectId.matches(schemaCommit)
        ) unavailableRead()
        val directory = safeDirectory(selected.directory.toString())
        if (directory != selected.directory) unavailableRead()
        val file = directory.resolve(artifactDigest + ".json")
        if (file.parent != directory || Files.isSymbolicLink(file) ||
            !Files.isRegularFile(file, NOFOLLOW_LINKS) || file.toRealPath() != file
        ) unavailableRead()
        val baseline = Files.newByteChannel(file, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            Channels.newInputStream(channel).use { stream ->
                RuntimeConfigArtifactReader.read(stream.readNBytes(RuntimeConfigArtifactReader.maxArtifactBytes + 1),
                    artifactDigest, schemaDigest, expectedSourceCommit = sourceCommit, expectedSchemaCommit = schemaCommit)
            }
        }
        if (file.toRealPath() != file || safeDirectory(directory.toString()) != directory) unavailableRead()
        val restrictions = selected.restrictions
        if (restrictions == null) {
            baseline
        } else {
            val status = restrictions.status(baseline.baselineIdentity)
            val effective = if (status.globalAiRestricted) baseline.restrictAi() else baseline
            effective.restrictModels(status.modelTargets)
        }
    } catch (_: Exception) {
        // Do not expose SDK/parser/path/provenance data or turn absence into a fallback.
        throw RuntimeConfigUnavailableException()
    }

    override fun close() {
        client?.close()
    }

    companion object {
        private val digest = Regex("[0-9a-f]{64}")
        private val objectId = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
        private val operationId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val positiveLong = Regex("[1-9][0-9]{0,18}")
        private val pointerFields = setOf("pk", "sk", "kind", "generation", "operationId",
            "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit")

        fun unavailable(): LocalActiveRuntimeConfigAdapter = LocalActiveRuntimeConfigAdapter(null, null)

        fun selected(
            endpoint: String,
            table: String,
            namespace: String,
            artifactDirectory: String,
            schemaDigest: String,
            supporterEndpoint: String,
            restrictionStateDirectory: String,
            restrictionJournalDirectory: String,
        ): LocalActiveRuntimeConfigAdapter = try {
            val uri = loopbackEndpoint(endpoint)
            if (uri.port != loopbackEndpoint(supporterEndpoint).port ||
                !table.matches(Regex("[A-Za-z0-9_.-]{3,255}")) ||
                !namespace.matches(Regex("synthetic[A-Za-z0-9._-]{0,64}#config#v1")) || !digest.matches(schemaDigest)
            ) unavailableRead()
            val directory = safeDirectory(artifactDirectory)
            val restrictionSelected = listOf(restrictionStateDirectory, restrictionJournalDirectory).any { it.isNotEmpty() }
            val restrictions = if (!restrictionSelected) null else {
                if (restrictionStateDirectory.isBlank() || restrictionJournalDirectory.isBlank()) unavailableRead()
                val state = Path.of(restrictionStateDirectory)
                val journal = Path.of(restrictionJournalDirectory)
                if (!state.isAbsolute || !journal.isAbsolute) unavailableRead()
                LocalAiRestrictionStore(state, journal)
            }
            val settings = Settings(table, namespace, directory, schemaDigest, restrictions)
            LocalActiveRuntimeConfigAdapter(LocalSupporterDynamoClient.connect(uri), settings)
        } catch (_: Exception) {
            // Bad/partial options leave this bean available only to report HTTP503.
            unavailable()
        }

        private fun loopbackEndpoint(value: String): URI {
            val uri = URI(value)
            if (uri.scheme != "http" || uri.host != "127.0.0.1" || uri.port !in 1..65535 ||
                uri.rawAuthority != "127.0.0.1:" + uri.port || uri.rawPath !in setOf("", "/") ||
                uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null
            ) unavailableRead()
            return uri
        }

        private fun safeDirectory(value: String): Path {
            val path = Path.of(value)
            if (!path.isAbsolute || path != path.normalize()) unavailableRead()
            var current = path.root ?: unavailableRead()
            for (part in path) {
                current = current.resolve(part)
                if (Files.isSymbolicLink(current)) unavailableRead()
            }
            if (!Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path) unavailableRead()
            return path
        }

        private fun text(item: Map<String, AttributeValue>, name: String): String {
            val value = item[name] ?: unavailableRead()
            if (value.type() != AttributeValue.Type.S || value.n() != null || value.b() != null ||
                value.bool() != null || value.nul() != null || value.hasSs() || value.hasNs() ||
                value.hasBs() || value.hasM() || value.hasL()
            ) unavailableRead()
            return value.s() ?: unavailableRead()
        }

        private fun generation(value: AttributeValue): Long {
            if (value.type() != AttributeValue.Type.N || value.s() != null || value.b() != null ||
                value.bool() != null || value.nul() != null || value.hasSs() || value.hasNs() ||
                value.hasBs() || value.hasM() || value.hasL()
            ) unavailableRead()
            val number = value.n() ?: unavailableRead()
            if (!positiveLong.matches(number)) unavailableRead()
            return number.toLongOrNull() ?: unavailableRead()
        }

        private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
        private fun unavailableRead(): Nothing = throw RuntimeConfigUnavailableException()
    }
}
