package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import tools.jackson.databind.json.JsonMapper

/** Fixed real-store HTTP fixture plumbing. Its pointer writes are NOT release/CAS operations. */
internal object RuntimeConfigActiveReaderTestSupport {
    enum class Artifact(val sha256: String, val sourceCommit: String, val revision: String,
                        val aiEnabled: Boolean, val resource: String) {
        A("837e34eecdf29a70b64cd5eeda3a176f2ee7bdfa85dde1d9d84a320b9e9b063c",
            "2ce3dc613e4fd18ee27cfda5eaf51dcf9bb5d290", "synthetic-release-a", false, "artifact-a.json"),
        B("9837c8041d96e9880c6314b3e4e31fe800bf44aa2237bb4649624131b4e551c5",
            "9128fc2e86c4c02af0411228653042bc7c32fc92", "synthetic-release-b", true, "artifact-b.json"),
    }

    fun withFixture(label: String, action: (Fixture) -> Unit) {
        literalLabel(label)
        val bytes = Artifact.entries.associateWith { artifact ->
            checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${artifact.resource}"))
                .use { it.readAllBytes() }.also {
                    assertEquals(artifact.sha256, sha256(it), "Use the exact formally verified immutable resource.")
                }
        }
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("config-active-reader-$label")).toRealPath()
            val serving = Files.createDirectory(evidence.resolve("immutable-artifacts")).toRealPath()
            for ((artifact, raw) in bytes) Files.write(serving.resolve("${artifact.sha256}.json"), raw, CREATE_NEW)
            LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                action(Fixture(database, evidence, serving, bytes, sdk))
            }
        }
    }

    class Fixture internal constructor(
        private val database: LocalDynamoFixture,
        val evidence: Path,
        private val serving: Path,
        private val artifactBytes: Map<Artifact, ByteArray>,
        private val sdk: DynamoDbClient,
    ) {
        private var fixtureGeneration = 0L

        /** Intentional fixture seed/update only: no conditional activation, journal or operator proof. */
        fun select(artifact: Artifact, label: String, sourceCommit: String = artifact.sourceCommit,
                   schemaCommit: String = contractCommit) {
            literalLabel(label)
            val directory = Files.createDirectories(evidence.resolve("pointer-fixtures"))
            val key = mapOf("pk" to string(configNamespace), "sk" to string("active"))
            fixtureGeneration++
            val pointer = key + mapOf(
                "kind" to string("runtime-config-active-v1"),
                "generation" to AttributeValue.builder().n(fixtureGeneration.toString()).build(),
                "operationId" to string("fixture-$label"),
                "artifactSha256" to string(artifact.sha256), "schemaSha256" to string(schemaSha256),
                "sourceCommit" to string(sourceCommit), "schemaCommit" to string(schemaCommit),
            )
            Files.writeString(directory.resolve("$label-intent.json"), json.writeValueAsString(mapOf(
                "qualification" to "FIXTURE_SEED_NOT_OPERATOR_RELEASE_OR_CAS_PROOF",
                "table" to catalogTable, "namespace" to configNamespace,
                "generation" to fixtureGeneration, "artifactSha256" to artifact.sha256,
                "sourceCommit" to sourceCommit, "schemaCommit" to schemaCommit,
            )) + "\n", CREATE_NEW)
            val written = sdk.putItem(PutItemRequest.builder().tableName(catalogTable).item(pointer).build())
            Files.writeString(directory.resolve("$label-put-sdk.txt"), written.toString() + "\n", CREATE_NEW)
            assertEquals(200, written.sdkHttpResponse().statusCode())
            val observed = sdk.getItem(GetItemRequest.builder().tableName(catalogTable)
                .key(key).consistentRead(true).build())
            Files.writeString(directory.resolve("$label-get-sdk.txt"), observed.toString() + "\n", CREATE_NEW)
            assertEquals(200, observed.sdkHttpResponse().statusCode())
            assertEquals(pointer, observed.item(), "The exact fixture pointer must reach the real database.")
        }

        fun artifactPath(artifact: Artifact): Path = serving.resolve("${artifact.sha256}.json")

        /** Restore exact copied fixture bytes after a deliberate test-only storage fault. */
        fun restoreArtifact(artifact: Artifact) {
            Files.write(artifactPath(artifact), artifactBytes.getValue(artifact))
            assertEquals(artifact.sha256, sha256(Files.readAllBytes(artifactPath(artifact))))
        }

        fun withServer(restrictionState: Path? = null, restrictionJournal: Path? = null,
                       action: (Server) -> Unit) {
            require((restrictionState == null) == (restrictionJournal == null))
            val restrictionOptions = if (restrictionState == null) emptyList() else listOf(
                "--local.ai-restriction-state-directory=$restrictionState",
                "--local.ai-restriction-journal-directory=$restrictionJournal",
            )
            // The canonical existing artifact root is a startup prerequisite, not a repair test.
            assertEquals(serving, serving.toRealPath())
            SpringApplicationBuilder(CoreApplication::class.java).run(
                *(listOf(
                    "--server.port=0", "--server.address=127.0.0.1",
                    "--spring.profiles.active=local-supporter-store",
                    "--local.supporters-store.endpoint=${database.endpoint}",
                    "--local.supporters-store.inbox-table=$inboxTable",
                    "--local.supporters-store.catalog-table=$catalogTable",
                    "--local.supporters-store.namespace=$namespace",
                    "--local.runtime-config-store.endpoint=${database.endpoint}",
                    "--local.runtime-config-store.table=$catalogTable",
                    "--local.runtime-config-store.namespace=$configNamespace",
                    "--local.runtime-config-store.artifact-directory=$serving",
                    "--local.runtime-config-store.schema-sha256=$schemaSha256",
                ) + restrictionOptions).toTypedArray(),
            ).use { context ->
                context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                val supporters = publicPage(context)
                assertEquals(0, json.readTree(supporters.body()).get("items").size())
                Files.writeString(evidence.resolve("server-supporter-checkpoint.json"), json.writeValueAsString(mapOf(
                    "status" to supporters.statusCode(), "actualBody" to supporters.body(),
                    "pid" to ProcessHandle.current().pid(), "contextId" to context.id,
                )) + "\n", CREATE_NEW)
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    action(Server(context, client, evidence))
                }
            }
        }

        fun snapshotRestrictions(label: String, state: Path, journal: Path): Map<String, ByteArray> {
            literalLabel(label)
            val snapshots = Files.createDirectories(evidence.resolve("restriction-snapshots"))
            val output = Files.createDirectory(snapshots.resolve(label))
            val result = linkedMapOf<String, ByteArray>()
            val manifest = linkedMapOf<String, Any>()
            for ((part, directory) in listOf("state" to state, "journal" to journal)) {
                assertTrue(directory.isAbsolute && directory.toRealPath().startsWith(evidence))
                assertTrue(Files.isDirectory(directory, NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory))
                val paths = Files.list(directory).use { it.sorted().toList() }
                assertTrue(paths.isNotEmpty() && paths.size <= 64, "A raw snapshot must cover real bounded files in both stores.")
                val copyDirectory = Files.createDirectory(output.resolve(part))
                for (path in paths) {
                    assertTrue(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
                    val raw = Files.readAllBytes(path)
                    val key = "$part/${path.fileName}"
                    result[key] = raw
                    Files.write(copyDirectory.resolve(path.fileName), raw, CREATE_NEW)
                    manifest[key] = mapOf("bytes" to raw.size, "sha256" to sha256(raw))
                }
            }
            assertTrue(result.keys.any { it.startsWith("state/") } && result.keys.any { it.startsWith("journal/") })
            Files.writeString(output.resolve("manifest.json"), json.writeValueAsString(manifest) + "\n", CREATE_NEW)
            return result
        }
    }

    class Server internal constructor(
        private val context: ConfigurableApplicationContext,
        private val client: HttpClient,
        private val evidence: Path,
    ) {
        private val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val endpoint: URI = URI("http://127.0.0.1:$port/v1/config")
        val processId: Long = ProcessHandle.current().pid()

        fun read(label: String, condition: String? = null): HttpResponse<ByteArray> {
            literalLabel(label)
            assertTrue(context.isActive)
            assertEquals(port, checkNotNull((context as ServletWebServerApplicationContext).webServer).port)
            assertEquals(processId, ProcessHandle.current().pid())
            val output = Files.createDirectories(evidence.resolve("http"))
            val started = Instant.now().toString()
            Files.writeString(output.resolve("$label-intent.json"), json.writeValueAsString(mapOf(
                "url" to endpoint.toString(), "ifNoneMatch" to condition, "startedUtc" to started,
            )) + "\n", CREATE_NEW)
            val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).GET()
            if (condition != null) request.header("If-None-Match", condition)
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
            Files.write(output.resolve("$label-body.bin"), response.body(), CREATE_NEW)
            Files.writeString(output.resolve("$label.json"), json.writeValueAsString(mapOf(
                "url" to endpoint.toString(), "requestIfNoneMatch" to condition,
                "status" to response.statusCode(), "headers" to response.headers().map(),
                "actualBodyBytes" to response.body().size, "actualBodySha256" to sha256(response.body()),
                "startedUtc" to started, "endedUtc" to Instant.now().toString(),
                "pid" to ProcessHandle.current().pid(), "contextId" to context.id, "port" to port,
            )) + "\n", CREATE_NEW)
            return response
        }
    }

    fun assertPolicy(response: HttpResponse<ByteArray>, artifact: Artifact, aiEnabled: Boolean = artifact.aiEnabled): String {
        assertEquals(200, response.statusCode())
        val policy = json.readTree(response.body())
        assertEquals(setOf("schemaVersion", "revision", "featureFlag", "forceUpdateConfig"), policy.properties().map { it.key }.toSet())
        assertEquals(1, policy.get("schemaVersion").intValue())
        assertEquals(artifact.revision, policy.get("revision").stringValue())
        assertEquals(aiEnabled, policy.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
        assertFalse(policy.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
        assertEquals(0, policy.get("featureFlag").get("aiTranslatorProviders").size())
        assertEquals("6.0.0", policy.get("forceUpdateConfig").get("minimumVersionAndroid").stringValue())
        assertFalse(policy.get("forceUpdateConfig").get("forceUpdate").booleanValue())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("30", response.headers().firstValue("Configuration-Refresh-After").orElseThrow())
        val tag = response.headers().firstValue("ETag").orElseThrow()
        assertEquals("\"${sha256(response.body())}\"", tag, "ETag fingerprints actual public HTTP bytes, not the artifact envelope.")
        return tag
    }

    fun assertNotModified(response: HttpResponse<ByteArray>, validator: String) {
        assertEquals(304, response.statusCode())
        assertEquals(0, response.body().size)
        assertEquals(validator, response.headers().firstValue("ETag").orElseThrow())
        assertEquals("30", response.headers().firstValue("Configuration-Refresh-After").orElseThrow())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
    }

    fun assertUnavailable(response: HttpResponse<ByteArray>) {
        assertEquals(503, response.statusCode())
        assertTrue(response.headers().firstValue("ETag").isEmpty)
        assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty)
        val error = json.readTree(response.body())
        assertEquals("POLICY_UNAVAILABLE", error.get("code").stringValue())
        assertEquals("Runtime configuration is unavailable.", error.get("message").stringValue())
    }

    fun assertSnapshotUnchanged(before: Map<String, ByteArray>, after: Map<String, ByteArray>) {
        assertTrue(before.isNotEmpty())
        assertEquals(before.keys, after.keys)
        for ((path, raw) in before) assertArrayEquals(raw, after.getValue(path), "Restriction bytes changed: $path")
    }

    private fun literalLabel(label: String) = require(Regex("[a-z0-9][a-z0-9-]{0,79}").matches(label))
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private val json = JsonMapper.builder().build()
    private const val configNamespace = "synthetic-config-activation-317#config#v1"
    private const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
    private const val contractCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
}
