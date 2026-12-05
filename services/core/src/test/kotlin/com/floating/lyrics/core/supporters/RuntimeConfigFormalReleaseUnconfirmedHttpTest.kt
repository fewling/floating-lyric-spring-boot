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
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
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

/** Actual post-commit ACK loss plus unavailable reconciliation, then an explicit exact retry. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleaseUnconfirmedHttpTest {
    @Test
    fun `lost committed acknowledgement stays unconfirmed until an exact retry reads its immutable history`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifact = serving.resolve("${Artifact.A.sha256}.json")
        val artifactBytes = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${Artifact.A.resource}"))
            .use { it.readAllBytes() }
        assertEquals(Artifact.A.sha256, sha256(artifactBytes))
        Files.write(artifact, artifactBytes, CREATE_NEW)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("unconfirmed")).toRealPath()
            val proxyEvidence = Files.createDirectory(evidence.resolve("proxy")).toRealPath()
            val proxy = LocalRuntimeConfigAckProxy(database.endpoint, catalogTable, configNamespace, operationId, proxyEvidence)
            val proxyEndpoint = proxy.endpoint
            proxy.use {
                val declaration = work.resolve("d.json")
                saveJson(declaration, linkedMapOf(
                    "formatVersion" to 1, "endpoint" to proxyEndpoint.toString(),
                    "table" to catalogTable, "namespace" to configNamespace,
                    "operationId" to operationId, "expectedGeneration" to 0,
                    "artifactDirectory" to serving.toString(), "artifactSha256" to Artifact.A.sha256,
                    "schemaSha256" to schemaSha256, "sourceCommit" to Artifact.A.sourceCommit,
                    "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
                ))
                val declarationBytes = Files.readAllBytes(declaration)
                saveJson(evidence.resolve("inputs-before.json"), mapOf(
                    "workDirectory" to work.toString(), "declaration" to fileRef(declaration), "artifact" to fileRef(artifact),
                    "operatorEndpoint" to proxyEndpoint.toString(), "directEndpoint" to database.endpoint.toString(),
                    "qualification" to "IMMUTABLE_ARTIFACT_COPY_NOT_CONFIG_POINTER_OR_HISTORY_SEED",
                ))
                fun observe(label: String): Map<String, GetItemResponse> =
                    LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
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
                                "qualification" to "FRESH_DIRECT_CLIENT_TYPED_READ_NOT_OPERATOR_RECONCILIATION_OR_RAW_WIRE",
                            ))
                            response
                        }
                    }
                val before = observe("0")
                before.values.forEach {
                    assertEquals(200, it.sdkHttpResponse().statusCode())
                    assertTrue(it.item().isEmpty())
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
                                "url" to uri.toString(), "requestIfNoneMatch" to condition,
                                "status" to response.statusCode(), "headers" to response.headers().map(), "actualBody" to fileRef(raw),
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

                        val fault = try {
                            RuntimeConfigFormalReleaseTestProcess.release(Files.createDirectory(work.resolve("f")).toRealPath(), declaration)
                        } finally { proxy.firstOperatorFinished() }
                        // Corroborate real committed state and public behavior before asserting the operator's outcome.
                        val committed = observe("1")
                        val selected = read("1")
                        proxy.awaitIdle()
                        val faultTraffic = proxy.snapshot("after-fault")
                        saveResult(evidence.resolve("fault-process.json"), fault, declaration)
                        RuntimeConfigUnconfirmedEvidence.assertActual(fault, declaration, artifact,
                            Artifact.A.sha256, schemaSha256, Artifact.A.sourceCommit, schemaCommit)
                        proxy.assertHealthy()
                        assertFault(faultTraffic)
                        assertEquals(0, faultTraffic.restoredReads)
                        assertEquals(0, faultTraffic.successfulRestoredResponses)
                        assertExactState(committed)
                        val validator = assertPolicy(selected, Artifact.A)
                        assertPrivateMetadataAbsent(selected)
                        assertNotModified(read("1-c", condition = validator), validator)

                        proxy.restore()
                        assertArrayEquals(declarationBytes, Files.readAllBytes(declaration))
                        val replay = RuntimeConfigFormalReleaseTestProcess.release(
                            Files.createDirectory(work.resolve("r")).toRealPath(), declaration)
                        val afterRetry = observe("2")
                        val replaySelected = read("2")
                        proxy.awaitIdle()
                        val replayTraffic = proxy.snapshot("after-retry")
                        saveResult(evidence.resolve("retry-process.json"), replay, declaration)
                        RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(replay,
                            Artifact.A.sha256, schemaSha256, Artifact.A.sourceCommit, schemaCommit)
                        proxy.assertHealthy()
                        assertEquals(0, replay.exit)
                        assertEquals(setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"),
                            replay.body.properties().map { it.key }.toSet())
                        assertEquals("CONFIRMED", replay.body.get("outcome").stringValue())
                        assertEquals(operationId, replay.body.get("operationId").stringValue())
                        assertEquals("1", replay.body.get("generation").toString())
                        assertEquals("1", replay.body.get("activeGeneration").toString())
                        assertTrue(replay.body.get("replayed").isBoolean && replay.body.get("replayed").booleanValue())
                        assertFault(replayTraffic)
                        assertEquals(2, replayTraffic.restoredReads)
                        assertEquals(2, replayTraffic.successfulRestoredResponses)
                        assertExactState(afterRetry)
                        assertEquals(committed.mapValues { it.value.item() }, afterRetry.mapValues { it.value.item() })
                        assertArrayEquals(selected.body(), replaySelected.body())
                        assertEquals(validator, assertPolicy(replaySelected, Artifact.A))
                        assertPrivateMetadataAbsent(replaySelected)
                        assertNotModified(read("2-c", condition = validator), validator)
                        saveJson(evidence.resolve("inputs-after.json"), mapOf("declaration" to fileRef(declaration), "artifact" to fileRef(artifact)))
                        assertArrayEquals(declarationBytes, Files.readAllBytes(declaration))
                        assertArrayEquals(artifactBytes, Files.readAllBytes(artifact))
                    }
                }
            }
            // The held listener is closed only after both independently verified operator invocations finish.
            var refused = false
            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", proxyEndpoint.port), 1000) } }
            catch (_: ConnectException) { refused = true }
            saveJson(evidence.resolve("proxy-port-closed.json"), mapOf(
                "endpoint" to proxyEndpoint.toString(), "connectionRefused" to refused, "observedUtc" to Instant.now().toString()))
            assertTrue(refused, "Owned test proxy port must refuse after its retained listener and workers close.")
        }
    }

    private fun assertFault(traffic: LocalRuntimeConfigAckProxy.Snapshot) {
        assertEquals(1, traffic.observedTransactions, "An observed duplicate TX is a fixture failure even when not forwarded.")
        assertEquals(1, traffic.forwardedTransactions)
        assertEquals(1, traffic.completedTransactions)
        assertEquals(1, traffic.withheldAcknowledgements)
        assertEquals(0, traffic.transactionDownstreamBytes)
        assertEquals(2, traffic.admissionReads)
        assertEquals(2, traffic.successfulAdmissionResponses)
        assertEquals(1, traffic.blockedHistoryReads)
        assertEquals(0, traffic.blockedActiveReads)
        assertTrue(traffic.transactionRequestBody != null && traffic.transactionResponse != null)
        fun event(kind: String) = traffic.events.single { it.kind == kind }
        assertTrue(event("transaction-upstream-complete").sequence < event("transaction-ack-withheld").sequence)
        assertTrue(event("transaction-ack-withheld").sequence < event("readback-blocked").sequence)
        assertTrue(event("readback-negative-response-sent").sequence < event("first-operator-finished").sequence)
        assertTrue(event("readback-blocked").sequence < event("held-transaction-socket-closed").sequence)
    }

    private fun assertExactState(state: Map<String, GetItemResponse>) {
        state.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
        val shared = mapOf("pk" to string(configNamespace), "generation" to number(1), "operationId" to string(operationId),
            "artifactSha256" to string(Artifact.A.sha256), "schemaSha256" to string(schemaSha256),
            "sourceCommit" to string(Artifact.A.sourceCommit), "schemaCommit" to string(schemaCommit))
        assertEquals(shared + mapOf("sk" to string("active"), "kind" to string("runtime-config-active-v1")), state.getValue("active").item())
        assertEquals(shared + mapOf("sk" to string("activation#$operationId"), "kind" to string("runtime-config-activation-v1"),
            "expectedGeneration" to number(0)), state.getValue("history").item())
    }

    private fun assertPrivateMetadataAbsent(response: HttpResponse<ByteArray>) {
        val body = String(response.body(), Charsets.UTF_8)
        for (privateValue in listOf(configNamespace, operationId, Artifact.A.sha256, Artifact.A.sourceCommit, schemaSha256, schemaCommit,
            "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit", "expectedGeneration", "operationId")) {
            assertFalse(body.contains(privateValue), "Private activation metadata reached public HTTP.")
        }
    }

    private fun saveResult(path: Path, result: RuntimeConfigFormalReleaseTestProcess.Result, declaration: Path) = saveJson(path, mapOf(
        "exitCode" to result.exit, "actualResult" to result.body, "declaration" to fileRef(declaration),
        "processEvidence" to result.artifacts.toString(), "operatorEvidence" to result.operatorEvidence.toString(),
        "stdout" to fileRef(result.artifacts.resolve("stdout.log")), "stderr" to fileRef(result.artifacts.resolve("stderr.log")),
    ))
    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(),
        "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun sha256(raw: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))

    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val operationId = "uncertain-a-01"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
