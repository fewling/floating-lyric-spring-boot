package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.restriction.LocalRestrictionStatus
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.Artifact
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertNotModified
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertPolicy
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertSnapshotUnchanged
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

/** Real formal releases never reset independent restrictions or require reseeding after ordinary DB restart. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleasePreservationHttpTest {
    @Test
    fun `formal rollback preserves a live disable and persisted configuration survives ordinary database restart`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifactInputs = listOf(Artifact.A, Artifact.B).map { artifact ->
            val raw = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${artifact.resource}"))
                .use { it.readAllBytes() }
            assertEquals(artifact.sha256, sha256(raw))
            serving.resolve("${artifact.sha256}.json").also { Files.write(it, raw, CREATE_NEW) }
        }

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            // The only table creation/supporter initialization; no configuration pointer/history seed.
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("preserve")).toRealPath()
            val restrictionState = evidence.resolve("restriction-state")
            val restrictionJournal = evidence.resolve("restriction-journal")
            assertFalse(Files.exists(restrictionState, NOFOLLOW_LINKS))
            assertFalse(Files.exists(restrictionJournal, NOFOLLOW_LINKS))
            val restrictions = LocalAiRestrictionStore(restrictionState, restrictionJournal)
            // Empty independent storage must exist before the selected API can serve unrestricted A/B.
            val initialized = restrictions.initializeSynthetic()
            saveJson(evidence.resolve("restriction-initialized.json"), statusFields(initialized))
            assertFalse(initialized.restricted)
            assertFalse(initialized.globalAiRestricted)
            assertEquals(0, initialized.confirmedOperationCount)
            assertEquals(0, initialized.unconfirmedOperationCount)
            assertTrue(initialized.modelTargets.isEmpty())

            fun snapshotRestrictions(label: String): Map<String, ByteArray> {
                require(Regex("[a-z0-9-]{1,48}").matches(label))
                val output = Files.createDirectory(Files.createDirectories(evidence.resolve("restriction-snapshots")).resolve(label))
                val rawFiles = linkedMapOf<String, ByteArray>()
                val manifest = linkedMapOf<String, Any>()
                for ((name, directory) in listOf("state" to restrictionState, "journal" to restrictionJournal)) {
                    assertTrue(directory.isAbsolute && directory.toRealPath().startsWith(evidence))
                    assertTrue(Files.isDirectory(directory, NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory))
                    val entries = Files.list(directory).use { it.sorted().limit(65).toList() }
                    assertTrue(entries.isNotEmpty() && entries.size <= 64)
                    val copied = Files.createDirectory(output.resolve(name))
                    for (file in entries) {
                        assertTrue(Files.isRegularFile(file, NOFOLLOW_LINKS) && !Files.isSymbolicLink(file))
                        val raw = Files.readAllBytes(file)
                        val key = "$name/${file.fileName}"
                        rawFiles[key] = raw
                        Files.write(copied.resolve(file.fileName), raw, CREATE_NEW)
                        manifest[key] = mapOf("bytes" to raw.size, "sha256" to sha256(raw))
                    }
                }
                saveJson(output.resolve("manifest.json"), manifest)
                assertTrue(rawFiles.keys.any { it.startsWith("state/") } && rawFiles.keys.any { it.startsWith("journal/") })
                return rawFiles
            }
            fun unchanged(label: String, expected: Map<String, ByteArray>) =
                assertSnapshotUnchanged(expected, snapshotRestrictions(label))

            val initializedSnapshot = snapshotRestrictions("initialized")
            fun declare(file: String, artifact: Artifact, id: String, expected: Long): Release {
                val declaration = work.resolve("$file.json")
                saveJson(declaration, linkedMapOf(
                    "formatVersion" to 1, "endpoint" to database.endpoint.toString(), "table" to catalogTable,
                    "namespace" to configNamespace, "operationId" to id, "expectedGeneration" to expected,
                    "artifactDirectory" to serving.toString(), "artifactSha256" to artifact.sha256,
                    "schemaSha256" to schemaSha256, "sourceCommit" to artifact.sourceCommit,
                    "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit,
                ))
                return Release(artifact, id, expected, declaration)
            }
            val a = declare("a", Artifact.A, "preserve-a-01", 0)
            val b = declare("b", Artifact.B, "preserve-b-01", 1)
            val rollback = declare("r", Artifact.A, "preserve-rollback-a-01", 2)
            val secondB = declare("c", Artifact.B, "preserve-b-02", 3)
            val releases = listOf(a, b, rollback, secondB)
            val immutableInputs = (artifactInputs + releases.map { it.declaration }).associateWith { Files.readAllBytes(it) }
            saveJson(evidence.resolve("inputs-before.json"), mapOf("workDirectory" to work.toString(),
                "files" to immutableInputs.keys.map(::fileRef), "qualification" to "IMMUTABLE_A_B_COPIES_NOT_CONFIG_SEEDS"))
            val keys = linkedMapOf("active" to "active") + releases.associate { it.operationId to "activation#${it.operationId}" }
            fun observe(label: String): Map<String, GetItemResponse> =
                LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                    keys.mapValues { (name, sort) ->
                        val request = GetItemRequest.builder().tableName(catalogTable).consistentRead(true)
                            .key(mapOf("pk" to string(configNamespace), "sk" to string(sort))).build()
                        val began = Instant.now().toString()
                        val response = sdk.getItem(request)
                        val raw = evidence.resolve("$label-$name-sdk.txt")
                        Files.writeString(raw, response.toString() + "\n", CREATE_NEW)
                        saveJson(evidence.resolve("$label-$name.json"), mapOf("endpoint" to database.endpoint.toString(),
                            "request" to request.toString(), "consistentRead" to request.consistentRead(),
                            "status" to response.sdkHttpResponse().statusCode(), "startedUtc" to began,
                            "endedUtc" to Instant.now().toString(), "actualSdkResponse" to fileRef(raw),
                            "qualification" to "ACTUAL_FRESH_STRONG_SDK_REPRESENTATION_NOT_RAW_HTTP_WIRE"))
                        response
                    }
                }
            fun assertState(state: Map<String, GetItemResponse>, current: Release, recorded: List<Release>) {
                state.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
                assertEquals(activeItem(current), state.getValue("active").item())
                for (release in releases) assertEquals(if (release in recorded) historyItem(release) else emptyMap(),
                    state.getValue(release.operationId).item(), "Every immutable history must survive later releases and restart.")
            }
            val empty = observe("0")
            empty.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()); assertTrue(it.item().isEmpty()) }
            unchanged("after-empty-observer", initializedSnapshot)

            SpringApplicationBuilder(CoreApplication::class.java).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=${database.endpoint}", "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=$namespace",
                "--local.runtime-config-store.endpoint=${database.endpoint}", "--local.runtime-config-store.table=$catalogTable",
                "--local.runtime-config-store.namespace=$configNamespace", "--local.runtime-config-store.artifact-directory=$serving",
                "--local.runtime-config-store.schema-sha256=$schemaSha256",
                "--local.ai-restriction-state-directory=$restrictionState", "--local.ai-restriction-journal-directory=$restrictionJournal",
            ).use { context ->
                context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                val server = context as ServletWebServerApplicationContext
                val port = checkNotNull(server.webServer).port
                val pid = ProcessHandle.current().pid()
                val endpoint = URI("http://127.0.0.1:$port/v1/config")
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    fun read(label: String, expected: Map<String, ByteArray>, condition: String? = null,
                             uri: URI = endpoint): HttpResponse<ByteArray> {
                        val beforeHttp = snapshotRestrictions("$label-before-http")
                        val began = Instant.now().toString()
                        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                        if (condition != null) request.header("If-None-Match", condition)
                        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                        val raw = evidence.resolve("$label-body.bin")
                        Files.write(raw, response.body(), CREATE_NEW)
                        saveJson(evidence.resolve("$label-http.json"), mapOf("url" to uri.toString(),
                            "requestIfNoneMatch" to condition, "status" to response.statusCode(), "headers" to response.headers().map(),
                            "actualBody" to fileRef(raw), "startedUtc" to began, "endedUtc" to Instant.now().toString(),
                            "pid" to ProcessHandle.current().pid(), "contextId" to context.id, "port" to checkNotNull(server.webServer).port))
                        val afterHttp = snapshotRestrictions("$label-after-http")
                        assertSnapshotUnchanged(expected, beforeHttp)
                        assertSnapshotUnchanged(expected, afterHttp)
                        assertTrue(context.isActive)
                        assertEquals(pid, ProcessHandle.current().pid())
                        assertEquals(port, checkNotNull(server.webServer).port)
                        return response
                    }
                    val supporters = read("supporters", initializedSnapshot, uri = URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                    assertEquals(200, supporters.statusCode())
                    assertEquals(0, json.readTree(supporters.body()).get("items").size())
                    assertUnavailable(read("0", initializedSnapshot))

                    fun invoke(label: String, release: Release, recorded: List<Release>, expected: Map<String, ByteArray>,
                               effectiveAi: Boolean): Checkpoint {
                        unchanged("$label-before-release", expected)
                        val result = RuntimeConfigFormalReleaseTestProcess.release(Files.createDirectory(work.resolve(label)).toRealPath(), release.declaration)
                        saveJson(evidence.resolve("$label-process.json"), mapOf("exitCode" to result.exit, "actualResult" to result.body,
                            "processEvidence" to result.artifacts.toString(), "operatorEvidence" to result.operatorEvidence.toString(),
                            "declaration" to fileRef(release.declaration), "stdout" to fileRef(result.artifacts.resolve("stdout.log")),
                            "stderr" to fileRef(result.artifacts.resolve("stderr.log"))))
                        val afterRelease = snapshotRestrictions("$label-after-release")
                        val state = observe(label)
                        val response = read(label, expected)
                        assertSnapshotUnchanged(expected, afterRelease)
                        RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(result,
                            release.artifact.sha256, schemaSha256, release.artifact.sourceCommit, schemaCommit)
                        assertEquals(0, result.exit)
                        assertEquals(setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"),
                            result.body.properties().map { it.key }.toSet())
                        assertEquals("CONFIRMED", result.body.get("outcome").stringValue())
                        assertEquals(release.operationId, result.body.get("operationId").stringValue())
                        assertEquals(release.generation.toString(), result.body.get("generation").toString())
                        assertEquals(release.generation.toString(), result.body.get("activeGeneration").toString())
                        assertTrue(result.body.get("replayed").isBoolean)
                        assertFalse(result.body.get("replayed").booleanValue())
                        assertState(state, release, recorded)
                        val validator = assertPolicy(response, release.artifact, aiEnabled = effectiveAi)
                        assertPrivateMetadataAbsent(response)
                        assertNotModified(read("$label-c", expected, validator), validator)
                        return Checkpoint(state, response, validator)
                    }
                    val firstA = invoke("1", a, listOf(a), initializedSnapshot, effectiveAi = false)
                    val firstB = invoke("2", b, listOf(a, b), initializedSnapshot, effectiveAi = true)
                    assertNotEquals(firstA.validator, firstB.validator)

                    // The only restriction mutation after initialization occurs while B/gen2 was observably true.
                    unchanged("before-independent-disable", initializedSnapshot)
                    val disableId = "synthetic-formal-release-disable"
                    val receipt = restrictions.disableAi(disableId, "synthetic-formal-release-preservation")
                    val disabledSnapshot = snapshotRestrictions("disabled")
                    saveJson(evidence.resolve("disable-receipt.json"), mapOf("operationId" to receipt.operationId,
                        "recordedAt" to receipt.recordedAt, "confirmed" to receipt.confirmed, "receiptSha256" to receipt.receiptSha256))
                    assertEquals(disableId, receipt.operationId)
                    assertTrue(receipt.confirmed)
                    assertTrue(receipt.receiptSha256?.matches(Regex("[0-9a-f]{64}")) == true)
                    fun statusUnchanged(label: String): LocalRestrictionStatus {
                        unchanged("$label-before-status", disabledSnapshot)
                        val status = restrictions.status()
                        saveJson(evidence.resolve("$label-status.json"), statusFields(status))
                        unchanged("$label-after-status", disabledSnapshot)
                        return status
                    }
                    val disabledStatus = statusUnchanged("disabled")
                    assertTrue(disabledStatus.restricted)
                    assertTrue(disabledStatus.globalAiRestricted)
                    assertEquals(1, disabledStatus.confirmedOperationCount)
                    assertEquals(0, disabledStatus.unconfirmedOperationCount)
                    assertTrue(disabledStatus.modelTargets.isEmpty())
                    val disabledB = read("disabled-b", disabledSnapshot, firstB.validator)
                    val disabledValidator = assertPolicy(disabledB, Artifact.B, aiEnabled = false)
                    assertNotEquals(firstB.validator, disabledValidator)
                    val disabledState = observe("disabled")
                    assertState(disabledState, b, listOf(a, b))
                    assertEquals(firstB.state.mapValues { it.value.item() }, disabledState.mapValues { it.value.item() })
                    assertNotModified(read("disabled-c", disabledSnapshot, disabledValidator), disabledValidator)

                    val rolledBack = invoke("3", rollback, listOf(a, b, rollback), disabledSnapshot, effectiveAi = false)
                    assertArrayEquals(firstA.response.body(), rolledBack.response.body())
                    assertEquals(firstA.validator, rolledBack.validator)
                    assertEquals(disabledStatus, statusUnchanged("after-rollback"))
                    val restrictedB = invoke("4", secondB, releases, disabledSnapshot, effectiveAi = false)
                    assertArrayEquals(disabledB.body(), restrictedB.response.body())
                    assertEquals(disabledValidator, restrictedB.validator)
                    assertEquals(disabledStatus, statusUnchanged("after-b-again"))

                    val persistedPath = database.database.toRealPath()
                    val ownerPath = database.artifacts.resolve("dataset/owner.manifest")
                    val ownerBytes = Files.readAllBytes(ownerPath)
                    unchanged("before-db-stop", disabledSnapshot)
                    saveJson(evidence.resolve("database-stop-intent.json"), mapOf("database" to persistedPath.toString(),
                        "owner" to fileRef(ownerPath), "endpoint" to database.endpoint.toString(), "pid" to pid, "port" to port))
                    database.stop()
                    val stopReceipt = database.artifacts.resolve("launch-001.json")
                    val stopped = json.readTree(Files.readAllBytes(stopReceipt))
                    val stoppedOwnerCopy = evidence.resolve("ordinary-stop-owner-marker.bin")
                    Files.write(stoppedOwnerCopy, Files.readAllBytes(database.artifacts.resolve("dataset/clean-stop.manifest")), CREATE_NEW)
                    saveJson(evidence.resolve("database-stopped.json"), mapOf("actualStopReceipt" to fileRef(stopReceipt),
                        "actualCleanStopMarkerCopy" to fileRef(stoppedOwnerCopy)))
                    unchanged("after-db-stop", disabledSnapshot)
                    val unavailable = read("outage", disabledSnapshot, restrictedB.validator)
                    assertUnavailable(unavailable)
                    assertTrue(stopped.get("cleanStopConfirmed").booleanValue())
                    assertTrue(stopped.get("stopAcknowledgement").booleanValue())
                    assertFalse(stopped.get("forcedStop").booleanValue())
                    assertFalse(stopped.get("processAlive").booleanValue())
                    assertEquals(0, stopped.get("exitCode").intValue())
                    assertArrayEquals(ownerBytes, Files.readAllBytes(stoppedOwnerCopy))

                    // Resume this exact ordinarily stopped dataset. Do not create tables or initialize again.
                    database.restart()
                    val readyCopy = evidence.resolve("restart-ready-log-copy.txt")
                    Files.write(readyCopy, Files.readAllBytes(database.artifacts.resolve("launch-002.log")), CREATE_NEW)
                    val readyLine = Files.readAllLines(readyCopy).single { it.startsWith("LOOPBACK_READY ") }
                    val ready = json.readTree(readyLine.removePrefix("LOOPBACK_READY "))
                    val resumed = observe("restarted")
                    val restored = read("restarted", disabledSnapshot)
                    val restoredStatus = statusUnchanged("restarted")
                    saveJson(evidence.resolve("database-restarted.json"), mapOf("database" to database.database.toRealPath().toString(),
                        "owner" to fileRef(ownerPath), "actualReadyLogSnapshot" to fileRef(readyCopy),
                        "endpoint" to database.endpoint.toString(), "pid" to ProcessHandle.current().pid(), "port" to checkNotNull(server.webServer).port))
                    assertEquals(persistedPath, database.database.toRealPath())
                    assertArrayEquals(ownerBytes, Files.readAllBytes(ownerPath))
                    assertNotEquals(stopped.get("pid").longValue(), ready.get("pid").longValue())
                    assertTrue(ready.get("persisted").booleanValue())
                    assertEquals("127.0.0.1", ready.get("host").stringValue())
                    assertEquals(database.port, ready.get("port").intValue())
                    assertEquals(persistedPath, Path.of(ready.get("dbPath").stringValue()).toRealPath())
                    assertState(resumed, secondB, releases)
                    assertEquals(restrictedB.state.mapValues { it.value.item() }, resumed.mapValues { it.value.item() })
                    assertEquals(disabledStatus, restoredStatus)
                    assertArrayEquals(restrictedB.response.body(), restored.body())
                    assertEquals(restrictedB.validator, assertPolicy(restored, Artifact.B, aiEnabled = false))
                    assertPrivateMetadataAbsent(restored)
                    assertNotModified(read("restarted-c", disabledSnapshot, restrictedB.validator), restrictedB.validator)
                    unchanged("final", disabledSnapshot)
                }
            }
            saveJson(evidence.resolve("inputs-after.json"), mapOf("files" to immutableInputs.keys.map(::fileRef)))
            for ((path, raw) in immutableInputs) assertArrayEquals(raw, Files.readAllBytes(path))
        }
    }

    private data class Release(val artifact: Artifact, val operationId: String, val expected: Long, val declaration: Path) {
        val generation: Long get() = expected + 1
    }
    private data class Checkpoint(val state: Map<String, GetItemResponse>, val response: HttpResponse<ByteArray>, val validator: String)
    private fun activeItem(release: Release): Map<String, AttributeValue> = mapOf(
        "pk" to string(configNamespace), "sk" to string("active"), "kind" to string("runtime-config-active-v1"),
        "generation" to number(release.generation), "operationId" to string(release.operationId),
        "artifactSha256" to string(release.artifact.sha256), "schemaSha256" to string(schemaSha256),
        "sourceCommit" to string(release.artifact.sourceCommit), "schemaCommit" to string(schemaCommit))
    private fun historyItem(release: Release): Map<String, AttributeValue> = activeItem(release) + mapOf(
        "sk" to string("activation#${release.operationId}"), "kind" to string("runtime-config-activation-v1"),
        "expectedGeneration" to number(release.expected))
    private fun statusFields(status: LocalRestrictionStatus): Map<String, Any> = mapOf(
        "restricted" to status.restricted, "globalAiRestricted" to status.globalAiRestricted,
        "confirmedOperationCount" to status.confirmedOperationCount, "unconfirmedOperationCount" to status.unconfirmedOperationCount,
        "modelTargets" to status.modelTargets.map { mapOf("provider" to it.provider, "family" to it.family, "id" to it.id) })
    private fun assertPrivateMetadataAbsent(response: HttpResponse<ByteArray>) {
        val body = String(response.body(), Charsets.UTF_8)
        for (privateValue in listOf(configNamespace, Artifact.A.sha256, Artifact.B.sha256, Artifact.A.sourceCommit,
            Artifact.B.sourceCommit, schemaSha256, schemaCommit, "artifactSha256", "schemaSha256", "sourceCommit", "schemaCommit",
            "operationId", "expectedGeneration", "synthetic-formal-release-disable", "confirmedOperationCount")) {
            assertFalse(body.contains(privateValue), "Private release/restriction metadata reached public HTTP.")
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
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
