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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import tools.jackson.databind.json.JsonMapper

/** Fresh immutable publication through the actual formal operator; never a copied serving artifact. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleasePublicationHttpTest {
    @Test
    fun `a formal release publishes missing A into an empty artifact directory before activating its pointer`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val expectedBytes = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${Artifact.A.resource}"))
            .use { it.readAllBytes() }
        assertEquals(Artifact.A.sha256, sha256(expectedBytes), "The independent expected A bytes must remain pinned.")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        // Preserve the proven short formal-tool/venv path budget on Windows.
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifact = serving.resolve("${Artifact.A.sha256}.json")
        // Expected resource bytes stay in memory. The test must never seed the serving directory.
        assertFalse(Files.exists(artifact, NOFOLLOW_LINKS))
        assertTrue(Files.list(serving).use { it.findAny().isEmpty })

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("publication")).toRealPath()
            val declaration = work.resolve("d.json")
            saveJson(declaration, linkedMapOf(
                "formatVersion" to 1, "endpoint" to database.endpoint.toString(),
                "table" to catalogTable, "namespace" to configNamespace,
                "operationId" to operationId, "expectedGeneration" to 0,
                "artifactDirectory" to serving.toString(), "artifactSha256" to Artifact.A.sha256,
                "schemaSha256" to schemaSha256, "sourceCommit" to Artifact.A.sourceCommit,
                "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
            ))
            val declarationBytes = Files.readAllBytes(declaration)
            saveJson(evidence.resolve("owned-work.json"), mapOf(
                "workDirectory" to work.toString(), "artifactDirectory" to serving.toString(),
                "expectedArtifact" to artifact.toString(), "declaration" to fileRef(declaration),
                "qualification" to "EMPTY_SERVING_DIRECTORY_NO_ARTIFACT_OR_CONFIG_STATE_SEED",
            ))
            fun observeArtifact(label: String): ByteArray? {
                val entries = Files.list(serving).use { paths -> paths.map { it.fileName.toString() }.sorted().toList() }
                val exists = Files.exists(artifact, NOFOLLOW_LINKS)
                val regular = Files.isRegularFile(artifact, NOFOLLOW_LINKS)
                val symbolic = Files.isSymbolicLink(artifact)
                val raw = if (regular && !symbolic) Files.readAllBytes(artifact) else null
                val retained = raw?.let { Files.write(evidence.resolve("$label-artifact.bin"), it, CREATE_NEW) }
                saveJson(evidence.resolve("$label-artifact.json"), mapOf(
                    "directory" to serving.toString(), "entries" to entries, "target" to artifact.toString(),
                    "existsNoFollow" to exists, "regularNoFollow" to regular, "symbolicLink" to symbolic,
                    "actualBytes" to retained?.let(::fileRef), "observedUtc" to Instant.now().toString(),
                ))
                return raw
            }
            LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                fun observe(label: String): Map<String, GetItemResponse> =
                    linkedMapOf("active" to "active", "history" to "activation#$operationId").mapValues { (name, sort) ->
                        val request = GetItemRequest.builder().tableName(catalogTable)
                            .key(mapOf("pk" to string(configNamespace), "sk" to string(sort))).consistentRead(true).build()
                        val began = Instant.now().toString()
                        val response = sdk.getItem(request)
                        val raw = evidence.resolve("$label-$name-sdk.txt")
                        Files.writeString(raw, response.toString() + "\n", CREATE_NEW)
                        saveJson(evidence.resolve("$label-$name.json"), mapOf(
                            "endpoint" to database.endpoint.toString(), "request" to request.toString(),
                            "consistentRead" to request.consistentRead(), "status" to response.sdkHttpResponse().statusCode(),
                            "startedUtc" to began, "endedUtc" to Instant.now().toString(), "actualSdkResponse" to fileRef(raw),
                            "qualification" to "ACTUAL_TYPED_SDK_RESPONSE_NOT_RAW_HTTP_WIRE",
                        ))
                        response
                    }
                val before = observe("0")
                before.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()); assertTrue(it.item().isEmpty()) }
                SpringApplicationBuilder(CoreApplication::class.java).run(
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                    "--local.supporters-store.endpoint=${database.endpoint}",
                    "--local.supporters-store.inbox-table=$inboxTable", "--local.supporters-store.catalog-table=$catalogTable",
                    "--local.supporters-store.namespace=$namespace", "--local.runtime-config-store.endpoint=${database.endpoint}",
                    "--local.runtime-config-store.table=$catalogTable", "--local.runtime-config-store.namespace=$configNamespace",
                    "--local.runtime-config-store.artifact-directory=$serving", "--local.runtime-config-store.schema-sha256=$schemaSha256",
                ).use { context ->
                    context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                    val server = context as ServletWebServerApplicationContext
                    val port = checkNotNull(server.webServer).port
                    val serverPid = ProcessHandle.current().pid()
                    val endpoint = URI("http://127.0.0.1:$port/v1/config")
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                        fun read(label: String, uri: URI = endpoint, condition: String? = null): HttpResponse<ByteArray> {
                            val began = Instant.now().toString()
                            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                            if (condition != null) request.header("If-None-Match", condition)
                            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                            val raw = evidence.resolve("$label-body.bin")
                            Files.write(raw, response.body(), CREATE_NEW)
                            saveJson(evidence.resolve("$label-http.json"), mapOf(
                                "url" to uri.toString(), "requestIfNoneMatch" to condition, "status" to response.statusCode(),
                                "headers" to response.headers().map(), "actualBody" to fileRef(raw),
                                "startedUtc" to began, "endedUtc" to Instant.now().toString(), "pid" to ProcessHandle.current().pid(),
                                "contextId" to context.id, "port" to checkNotNull(server.webServer).port,
                            ))
                            assertTrue(context.isActive)
                            assertEquals(serverPid, ProcessHandle.current().pid())
                            assertEquals(port, checkNotNull(server.webServer).port)
                            return response
                        }
                        val supporters = read("supporters", URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                        assertEquals(200, supporters.statusCode())
                        assertEquals(0, json.readTree(supporters.body()).get("items").size())
                        assertUnavailable(read("0"))
                        assertEquals(null, observeArtifact("0"))
                        assertFalse(Files.exists(artifact, NOFOLLOW_LINKS), "No digest-named file may exist before the operator runs.")
                        assertTrue(Files.list(serving).use { it.findAny().isEmpty }, "The real serving directory must start empty.")

                        val result = RuntimeConfigFormalReleaseTestProcess.release(work, declaration)
                        // Keep all actual post-call state before either the publication or successful-formal assertions.
                        val after = observe("1")
                        val response = read("1")
                        val published = observeArtifact("1")
                        saveJson(evidence.resolve("workflow-process.json"), mapOf(
                            "exitCode" to result.exit, "actualResult" to result.body, "declaration" to fileRef(declaration),
                            "processEvidence" to result.artifacts.toString(), "operatorEvidence" to result.operatorEvidence.toString(),
                            "stdout" to fileRef(result.artifacts.resolve("stdout.log")),
                            "stderr" to fileRef(result.artifacts.resolve("stderr.log")),
                            "processReceipt" to fileRef(result.artifacts.resolve("process-receipt.json")),
                            "processCommand" to fileRef(result.artifacts.resolve("process-command.json")),
                            "operatorReceipt" to result.operatorEvidence.resolve("receipt.json").let {
                                if (Files.isRegularFile(it, NOFOLLOW_LINKS)) fileRef(it) else null
                            },
                        ))
                        if (result.exit != 0) saveJson(evidence.resolve("non-success-observations.json"), mapOf(
                            "actualExit" to result.exit, "actualResult" to result.body,
                            "artifactPresentNoFollow" to Files.exists(artifact, NOFOLLOW_LINKS),
                            "activeAbsent" to after.getValue("active").item().isEmpty(),
                            "historyAbsent" to after.getValue("history").item().isEmpty(), "configStatus" to response.statusCode(),
                            "qualification" to "ACTUAL_NON_SUCCESS_OBSERVATIONS_NOT_A_PASSED_FORMAL_OR_PUBLICATION_RUN",
                        ))
                        assertEquals(0, result.exit, "The standalone release must publish missing immutable A and activate it; an existing-file precondition is not the requested behavior.")
                        // On GREEN the unchanged original formal-build/verify/activation proof must all pass.
                        RuntimeConfigPublicationEvidence.assertPublished(result,
                            Artifact.A.sha256, schemaSha256, Artifact.A.sourceCommit, schemaCommit)
                        assertEquals(setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"),
                            result.body.properties().map { it.key }.toSet())
                        assertEquals("CONFIRMED", result.body.get("outcome").stringValue())
                        assertEquals(operationId, result.body.get("operationId").stringValue())
                        assertEquals("1", result.body.get("generation").toString())
                        assertEquals("1", result.body.get("activeGeneration").toString())
                        assertTrue(result.body.get("replayed").isBoolean)
                        assertFalse(result.body.get("replayed").booleanValue())
                        assertTrue(Files.isRegularFile(artifact, NOFOLLOW_LINKS) && !Files.isSymbolicLink(artifact))
                        assertTrue(published != null, "The complete digest-named artifact must have actually appeared.")
                        assertArrayEquals(expectedBytes, published, "Only independently pinned complete A bytes may be published.")
                        assertEquals(Artifact.A.sha256, sha256(Files.readAllBytes(artifact)))
                        after.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
                        val shared = mapOf("pk" to string(configNamespace), "generation" to number(1),
                            "operationId" to string(operationId), "artifactSha256" to string(Artifact.A.sha256),
                            "schemaSha256" to string(schemaSha256), "sourceCommit" to string(Artifact.A.sourceCommit),
                            "schemaCommit" to string(schemaCommit))
                        assertEquals(shared + mapOf("sk" to string("active"), "kind" to string("runtime-config-active-v1")),
                            after.getValue("active").item())
                        assertEquals(shared + mapOf("sk" to string("activation#$operationId"), "kind" to string("runtime-config-activation-v1"),
                            "expectedGeneration" to number(0)), after.getValue("history").item())
                        val validator = assertPolicy(response, Artifact.A)
                        val body = String(response.body(), Charsets.UTF_8)
                        for (privateValue in listOf(configNamespace, operationId, Artifact.A.sha256, Artifact.A.sourceCommit,
                            schemaSha256, schemaCommit, "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit", "expectedGeneration")) {
                            assertFalse(body.contains(privateValue), "Private publication/activation metadata reached public HTTP.")
                        }
                        assertNotModified(read("1-c", condition = validator), validator)
                        assertArrayEquals(expectedBytes, Files.readAllBytes(artifact))
                        assertArrayEquals(declarationBytes, Files.readAllBytes(declaration), "The operator declaration stays immutable.")
                    }
                }
            }
        }
    }

    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(),
        "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun sha256(raw: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))

    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val operationId = "publish-a-01"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
