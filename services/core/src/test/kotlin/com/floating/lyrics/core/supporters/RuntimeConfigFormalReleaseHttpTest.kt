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

/** One real formal release; the test never seeds a configuration pointer or history. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleaseHttpTest {
    @Test
    fun `a separate formally verified release activates A and the same HTTP process observes it`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val artifactBytes = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/artifact-a.json"))
            .use { it.readAllBytes() }
        assertEquals(artifactASha256, sha256(artifactBytes), "Use the exact previously verified immutable A resource.")
        // Keep the formal tool/venv tree short on Windows, outside the deeper database dataset path.
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        val work = Files.createTempDirectory(scratch, "r5rel-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifact = serving.resolve("$artifactASha256.json")
        Files.write(artifact, artifactBytes, CREATE_NEW)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("config-formal-release"))
            saveJson(evidence.resolve("owned-work.json"), mapOf(
                "workDirectory" to work.toString(), "artifact" to fileRef(artifact),
                "qualification" to "EXISTING_VERIFIED_A_COPY_NOT_AN_ACTIVATION_SEED",
            ))
            val activeKey = mapOf("pk" to string(configNamespace), "sk" to string("active"))
            val historyKey = mapOf("pk" to string(configNamespace), "sk" to string("activation#$operationId"))
            val declaration = work.resolve("d.json")
            saveJson(declaration, linkedMapOf(
                "formatVersion" to 1, "endpoint" to database.endpoint.toString(),
                "table" to catalogTable, "namespace" to configNamespace,
                "operationId" to operationId, "expectedGeneration" to 0,
                "artifactDirectory" to serving.toString(), "artifactSha256" to artifactASha256,
                "schemaSha256" to schemaSha256, "sourceCommit" to sourceCommitA,
                "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
            ))
            LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                fun observe(label: String, key: Map<String, AttributeValue>): GetItemResponse {
                    val request = GetItemRequest.builder().tableName(catalogTable).key(key).consistentRead(true).build()
                    val started = Instant.now().toString()
                    val response = sdk.getItem(request)
                    // Complete actual SDK representation; this is not a raw HTTP-wire capture.
                    Files.writeString(evidence.resolve("$label-sdk.txt"), response.toString() + "\n", CREATE_NEW)
                    saveJson(evidence.resolve("$label.json"), mapOf(
                        "endpoint" to database.endpoint.toString(), "request" to request.toString(),
                        "consistentRead" to request.consistentRead(), "status" to response.sdkHttpResponse().statusCode(),
                        "startedUtc" to started, "endedUtc" to Instant.now().toString(),
                        "actualSdkResponse" to fileRef(evidence.resolve("$label-sdk.txt")),
                    ))
                    assertEquals(200, response.sdkHttpResponse().statusCode())
                    return response
                }
                val beforeActive = observe("before-active", activeKey)
                val beforeHistory = observe("before-history", historyKey)
                assertTrue(beforeActive.item().isEmpty(), "Fresh config active key must actually be absent.")
                assertTrue(beforeHistory.item().isEmpty(), "Fresh operation history must actually be absent.")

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
                    // DDL alone does not create the independent supporter projection head.
                    context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                    val serverContext = context as ServletWebServerApplicationContext
                    val port = checkNotNull(serverContext.webServer).port
                    val supporterRequest = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                        .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache").GET().build()
                    val supporters = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                        client.send(supporterRequest, HttpResponse.BodyHandlers.ofString())
                    }
                    Files.writeString(evidence.resolve("supporters-before-body.json"), supporters.body(), CREATE_NEW)
                    saveJson(evidence.resolve("supporters-before.json"), mapOf(
                        "status" to supporters.statusCode(), "headers" to supporters.headers().map(),
                        "actualBody" to fileRef(evidence.resolve("supporters-before-body.json")),
                        "pid" to ProcessHandle.current().pid(), "contextId" to context.id,
                    ))
                    assertEquals(200, supporters.statusCode())
                    val supporterBody = json.readTree(supporters.body())
                    assertEquals(1, supporterBody.get("schemaVersion").intValue())
                    assertTrue(supporterBody.get("nextCursor").isNull)
                    assertTrue(Regex("[0-9a-f]{64}").matches(supporterBody.get("revision").stringValue()))
                    assertTrue(Regex("\"[0-9a-f]{64}\"").matches(supporters.headers().firstValue("ETag").orElseThrow()))
                    assertEquals(0, supporterBody.get("items").size())
                    val endpoint = URI("http://127.0.0.1:$port/v1/config")
                    val serverPid = ProcessHandle.current().pid()
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                        fun read(label: String, condition: String? = null): HttpResponse<ByteArray> {
                            assertTrue(context.isActive)
                            assertEquals(serverPid, ProcessHandle.current().pid())
                            assertEquals(port, checkNotNull(serverContext.webServer).port)
                            val started = Instant.now().toString()
                            val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).GET()
                            if (condition != null) request.header("If-None-Match", condition)
                            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                            val body = evidence.resolve("$label-body.bin")
                            Files.write(body, response.body(), CREATE_NEW)
                            saveJson(evidence.resolve("$label.json"), mapOf(
                                "url" to endpoint.toString(), "requestIfNoneMatch" to condition,
                                "status" to response.statusCode(), "headers" to response.headers().map(),
                                "actualBody" to fileRef(body), "startedUtc" to started,
                                "endedUtc" to Instant.now().toString(), "pid" to serverPid,
                                "contextId" to context.id, "port" to port,
                            ))
                            return response
                        }
                        val beforeHttp = read("config-before")
                        assertUnavailable(beforeHttp)
                        println("CONFIG_FORMAL_RELEASE_BEFORE endpoint=$endpoint activeAbsent=true historyAbsent=true " +
                            "supportersStatus=${supporters.statusCode()} configStatus=${beforeHttp.statusCode()} evidence=$evidence")

                        val result = RuntimeConfigFormalReleaseTestProcess.release(work, declaration)
                        // Setup/tool/main/timeout failures must not masquerade as missing-activation RED.
                        RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(
                            result, artifactASha256, schemaSha256, sourceCommitA, schemaCommit,
                        )
                        val afterActive = observe("after-active", activeKey)
                        val afterHistory = observe("after-history", historyKey)
                        val afterHttp = read("config-after")
                        saveJson(evidence.resolve("workflow-process.json"), mapOf(
                            "exitCode" to result.exit, "processEvidence" to result.artifacts.toString(),
                            "operatorEvidence" to result.operatorEvidence.toString(),
                            "actualResult" to result.body, "declaration" to fileRef(declaration),
                        ))
                        if (result.exit != 0) {
                            assertEquals(4, result.exit, "Only the valid unavailable scaffold is the intended behavioral RED.")
                            assertEquals(setOf("outcome"), result.body.properties().map { it.key }.toSet())
                            assertEquals("ACTIVATION_UNAVAILABLE", result.body.get("outcome").stringValue())
                            assertTrue(afterActive.item().isEmpty())
                            assertTrue(afterHistory.item().isEmpty())
                            assertUnavailable(afterHttp)
                            saveJson(evidence.resolve("qualified-unavailable-checkpoint.json"), mapOf(
                                "qualification" to "REAL_FORMAL_STAGES_AND_JVM_COMPLETED_ACTIVATION_UNAVAILABLE",
                                "exitCode" to result.exit, "activeAbsent" to afterActive.item().isEmpty(),
                                "historyAbsent" to afterHistory.item().isEmpty(), "configStatus" to afterHttp.statusCode(),
                            ))
                        }
                        assertEquals(0, result.exit, "Actual formal prerequisites completed; release must activate A, not remain unavailable.")
                        assertEquals(setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"),
                            result.body.properties().map { it.key }.toSet())
                        assertEquals("CONFIRMED", result.body.get("outcome").stringValue())
                        assertEquals(operationId, result.body.get("operationId").stringValue())
                        assertTrue(result.body.get("generation").isIntegralNumber)
                        assertTrue(result.body.get("activeGeneration").isIntegralNumber)
                        assertEquals("1", result.body.get("generation").toString())
                        assertEquals("1", result.body.get("activeGeneration").toString())
                        assertEquals(1L, result.body.get("generation").longValue())
                        assertEquals(1L, result.body.get("activeGeneration").longValue())
                        assertTrue(result.body.get("replayed").isBoolean)
                        assertFalse(result.body.get("replayed").booleanValue())
                        val shared = mapOf(
                            "pk" to string(configNamespace), "generation" to number("1"),
                            "operationId" to string(operationId), "artifactSha256" to string(artifactASha256),
                            "schemaSha256" to string(schemaSha256), "sourceCommit" to string(sourceCommitA),
                            "schemaCommit" to string(schemaCommit),
                        )
                        val expectedActive = shared + mapOf("sk" to string("active"), "kind" to string("runtime-config-active-v1"))
                        val expectedHistory = shared + mapOf(
                            "sk" to string("activation#$operationId"), "kind" to string("runtime-config-activation-v1"),
                            "expectedGeneration" to number("0"),
                        )
                        assertEquals(9, expectedActive.size)
                        assertEquals(10, expectedHistory.size)
                        assertEquals(expectedActive, afterActive.item(), "The actual exact typed pointer must be generation1.")
                        assertEquals(expectedHistory, afterHistory.item(), "The actual exact immutable history must bind the release.")
                        val validator = assertPolicy(afterHttp, Artifact.A)
                        assertNotModified(read("config-conditional", validator), validator)
                        assertArrayEquals(artifactBytes, Files.readAllBytes(artifact), "Release must not overwrite the immutable A file.")
                    }
                }
            }
        }
    }

    private fun fileRef(path: Path): Map<String, Any> = mapOf(
        "path" to path.toRealPath().toString(), "bytes" to Files.size(path),
        "sha256" to sha256(Files.readAllBytes(path)),
    )
    private fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: String): AttributeValue = AttributeValue.builder().n(value).build()
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val operationId = "release-a-01"
        const val artifactASha256 = "837e34eecdf29a70b64cd5eeda3a176f2ee7bdfa85dde1d9d84a320b9e9b063c"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val sourceCommitA = "2ce3dc613e4fd18ee27cfda5eaf51dcf9bb5d290"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
