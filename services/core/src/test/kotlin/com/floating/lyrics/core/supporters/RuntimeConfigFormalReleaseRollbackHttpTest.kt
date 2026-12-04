package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.Artifact
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertNotModified
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertPolicy
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertUnavailable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import tools.jackson.databind.json.JsonMapper

/** Real formal A/B/A releases and historical replay, never a fixture pointer write. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleaseRollbackHttpTest {
    @Test
    fun `rollback is a new generation while exact historical replays leave the current release unchanged`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        // Each numbered invocation stays as short as the existing first-workflow child path.
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifacts = listOf(Artifact.A, Artifact.B).associateWith { artifact ->
            checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${artifact.resource}"))
                .use { it.readAllBytes() }.also { raw ->
                    assertEquals(artifact.sha256, sha256(raw), "Use the exact formally verified A/B resources.")
                    Files.write(serving.resolve("${artifact.sha256}.json"), raw, CREATE_NEW)
                }
        }

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            // Only table DDL/supporter initialization are fixtures; no config pointer/history is seeded.
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("rollback")).toRealPath()
            fun declare(name: String, artifact: Artifact, operationId: String, expected: Long): Release {
                val path = work.resolve("$name.json")
                saveJson(path, linkedMapOf(
                    "formatVersion" to 1, "endpoint" to database.endpoint.toString(),
                    "table" to catalogTable, "namespace" to configNamespace,
                    "operationId" to operationId, "expectedGeneration" to expected,
                    "artifactDirectory" to serving.toString(), "artifactSha256" to artifact.sha256,
                    "schemaSha256" to schemaSha256, "sourceCommit" to artifact.sourceCommit,
                    "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
                ))
                return Release(artifact, operationId, expected, path)
            }
            val a = declare("a", Artifact.A, "release-a-01", 0)
            val b = declare("b", Artifact.B, "release-b-01", 1)
            val rollback = declare("r", Artifact.A, "rollback-a-01", 2)
            val releases = listOf(a, b, rollback)
            val immutableInputs = (artifacts.keys.map { serving.resolve("${it.sha256}.json") } +
                releases.map { it.declaration }).associateWith { Files.readAllBytes(it) }
            saveJson(evidence.resolve("inputs-before.json"), mapOf(
                "workDirectory" to work.toString(), "files" to immutableInputs.keys.map(::fileRef),
                "qualification" to "COMPLETE_IMMUTABLE_ARTIFACT_COPIES_NOT_CONFIG_SEEDS",
            ))

            LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                val keys = linkedMapOf("active" to "active") +
                    releases.associate { it.operationId to "activation#${it.operationId}" }
                fun observe(label: String): Map<String, GetItemResponse> = keys.mapValues { (name, sortKey) ->
                    val request = GetItemRequest.builder().tableName(catalogTable)
                        .key(mapOf("pk" to string(configNamespace), "sk" to string(sortKey))).consistentRead(true).build()
                    val started = Instant.now().toString()
                    val response = sdk.getItem(request)
                    val raw = evidence.resolve("$label-$name-sdk.txt")
                    Files.writeString(raw, response.toString() + "\n", CREATE_NEW)
                    saveJson(evidence.resolve("$label-$name.json"), mapOf(
                        "endpoint" to database.endpoint.toString(), "request" to request.toString(),
                        "consistentRead" to request.consistentRead(), "status" to response.sdkHttpResponse().statusCode(),
                        "startedUtc" to started, "endedUtc" to Instant.now().toString(), "actualSdkResponse" to fileRef(raw),
                        "qualification" to "ACTUAL_SDK_REPRESENTATION_NOT_RAW_HTTP_WIRE",
                    ))
                    response
                }
                val before = observe("0")
                before.values.forEach { response ->
                    assertEquals(200, response.sdkHttpResponse().statusCode())
                    assertTrue(response.item().isEmpty(), "All four exact config keys must start absent.")
                }

                SpringApplicationBuilder(CoreApplication::class.java).run(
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
                ).use { context ->
                    context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                    val serverContext = context as ServletWebServerApplicationContext
                    val port = checkNotNull(serverContext.webServer).port
                    val serverPid = ProcessHandle.current().pid()
                    val endpoint = URI("http://127.0.0.1:$port/v1/config")
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                        fun read(label: String, uri: URI = endpoint, condition: String? = null): HttpResponse<ByteArray> {
                            val started = Instant.now().toString()
                            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                            if (condition != null) request.header("If-None-Match", condition)
                            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                            val raw = evidence.resolve("$label-body.bin")
                            Files.write(raw, response.body(), CREATE_NEW)
                            saveJson(evidence.resolve("$label-http.json"), mapOf(
                                "url" to uri.toString(), "requestIfNoneMatch" to condition,
                                "status" to response.statusCode(), "headers" to response.headers().map(),
                                "actualBody" to fileRef(raw), "startedUtc" to started, "endedUtc" to Instant.now().toString(),
                                "pid" to ProcessHandle.current().pid(), "contextId" to context.id,
                                "port" to checkNotNull(serverContext.webServer).port,
                            ))
                            assertTrue(context.isActive)
                            assertEquals(serverPid, ProcessHandle.current().pid())
                            assertEquals(port, checkNotNull(serverContext.webServer).port)
                            return response
                        }
                        val supporters = read("s", URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                        assertEquals(200, supporters.statusCode())
                        assertEquals(0, json.readTree(supporters.body()).get("items").size())
                        assertUnavailable(read("0"))

                        fun invoke(label: String, release: Release, current: Release,
                                   recorded: List<Release>, replayed: Boolean): Checkpoint {
                            val directory = Files.createDirectory(work.resolve(label)).toRealPath()
                            val result = RuntimeConfigFormalReleaseTestProcess.release(directory, release.declaration)
                            // Retain post-call real state/HTTP before asserting the formal or business result.
                            val state = observe(label)
                            val response = read(label)
                            saveJson(evidence.resolve("$label-process.json"), mapOf(
                                "exitCode" to result.exit, "processEvidence" to result.artifacts.toString(),
                                "operatorEvidence" to result.operatorEvidence.toString(), "actualResult" to result.body,
                                "declaration" to fileRef(release.declaration),
                                "stdout" to fileRef(result.artifacts.resolve("stdout.log")),
                                "stderr" to fileRef(result.artifacts.resolve("stderr.log")),
                            ))
                            RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(result,
                                release.artifact.sha256, schemaSha256, release.artifact.sourceCommit, schemaCommit)
                            assertEquals(0, result.exit, "No missing-adapter RED is expected or manufactured here.")
                            assertEquals(setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"),
                                result.body.properties().map { it.key }.toSet())
                            assertEquals("CONFIRMED", result.body.get("outcome").stringValue())
                            assertEquals(release.operationId, result.body.get("operationId").stringValue())
                            assertEquals(release.generation.toString(), result.body.get("generation").toString())
                            assertEquals(current.generation.toString(), result.body.get("activeGeneration").toString())
                            assertEquals(replayed, result.body.get("replayed").booleanValue())
                            state.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
                            assertEquals(activeItem(current), state.getValue("active").item())
                            for (declared in releases) {
                                val expected = if (declared in recorded) historyItem(declared) else emptyMap()
                                assertEquals(expected, state.getValue(declared.operationId).item(),
                                    "Exact historical records must survive every later operation and replay.")
                            }
                            val validator = assertPolicy(response, current.artifact)
                            val publicBody = String(response.body(), Charsets.UTF_8)
                            for (privateValue in listOf(configNamespace, schemaSha256, schemaCommit,
                                Artifact.A.sha256, Artifact.B.sha256, Artifact.A.sourceCommit, Artifact.B.sourceCommit,
                                "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit", "operationId", "expectedGeneration")) {
                                assertFalse(publicBody.contains(privateValue), "Private activation metadata reached public HTTP.")
                            }
                            assertNotModified(read("$label-c", condition = validator), validator)
                            return Checkpoint(state, response, validator)
                        }

                        val firstA = invoke("1", a, a, listOf(a), replayed = false)
                        val firstB = invoke("2", b, b, listOf(a, b), replayed = false)
                        assertNotEquals(firstA.validator, firstB.validator)
                        assertEquals(firstA.state.getValue(a.operationId).item(), firstB.state.getValue(a.operationId).item())

                        val replayA = invoke("3", a, b, listOf(a, b), replayed = true)
                        assertSameObservedSelection(firstB, replayA)
                        assertHistoriesUnchanged(firstB, replayA, listOf(a, b))

                        val rolledBack = invoke("4", rollback, rollback, releases, replayed = false)
                        assertArrayEquals(firstA.response.body(), rolledBack.response.body())
                        assertEquals(firstA.validator, rolledBack.validator)
                        assertHistoriesUnchanged(firstB, rolledBack, listOf(a, b))

                        val replayB = invoke("5", b, rollback, releases, replayed = true)
                        assertSameObservedSelection(rolledBack, replayB)
                        assertHistoriesUnchanged(rolledBack, replayB, releases)
                        val replayRollback = invoke("6", rollback, rollback, releases, replayed = true)
                        assertSameObservedSelection(rolledBack, replayRollback)
                        assertHistoriesUnchanged(rolledBack, replayRollback, releases)
                    }
                }
            }
            saveJson(evidence.resolve("inputs-after.json"), mapOf("files" to immutableInputs.keys.map(::fileRef)))
            for ((path, original) in immutableInputs) {
                assertArrayEquals(original, Files.readAllBytes(path), "Immutable artifact/declaration bytes changed: $path")
            }
        }
    }

    private data class Release(val artifact: Artifact, val operationId: String, val expectedGeneration: Long, val declaration: Path) {
        val generation: Long get() = expectedGeneration + 1
    }
    private data class Checkpoint(val state: Map<String, GetItemResponse>, val response: HttpResponse<ByteArray>, val validator: String)

    private fun assertSameObservedSelection(before: Checkpoint, after: Checkpoint) {
        assertEquals(before.state.getValue("active").item(), after.state.getValue("active").item())
        assertArrayEquals(before.response.body(), after.response.body())
        assertEquals(before.validator, after.validator)
    }
    private fun assertHistoriesUnchanged(before: Checkpoint, after: Checkpoint, releases: List<Release>) {
        for (release in releases) assertEquals(before.state.getValue(release.operationId).item(), after.state.getValue(release.operationId).item())
    }
    private fun activeItem(release: Release): Map<String, AttributeValue> = mapOf(
        "pk" to string(configNamespace), "sk" to string("active"), "kind" to string("runtime-config-active-v1"),
        "generation" to number(release.generation), "operationId" to string(release.operationId),
        "artifactSha256" to string(release.artifact.sha256), "schemaSha256" to string(schemaSha256),
        "sourceCommit" to string(release.artifact.sourceCommit), "schemaCommit" to string(schemaCommit),
    )
    private fun historyItem(release: Release): Map<String, AttributeValue> = activeItem(release) + mapOf(
        "sk" to string("activation#${release.operationId}"), "kind" to string("runtime-config-activation-v1"),
        "expectedGeneration" to number(release.expectedGeneration),
    )
    private fun fileRef(path: Path): Map<String, Any> = mapOf(
        "path" to path.toRealPath().toString(), "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)),
    )
    private fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
