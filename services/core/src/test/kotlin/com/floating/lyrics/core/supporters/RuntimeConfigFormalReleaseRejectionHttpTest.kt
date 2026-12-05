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
import java.util.Base64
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Rejections use the actual wrapper, never the frozen successful-release checker on invalid input. */
@Tag("local-dynamodb")
class RuntimeConfigFormalReleaseRejectionHttpTest {
    @Test
    fun `invalid formal release inputs never replace the live baseline or create candidate histories`() {
        require(!System.getProperty("local.config.release.inputs").isNullOrBlank()) {
            "Explicit -PlocalConfigReleaseInputs is required for this workflow test."
        }
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required." })
        require(scratch.isAbsolute && scratch == scratch.toRealPath() &&
            Files.isDirectory(scratch, NOFOLLOW_LINKS) && !Files.isSymbolicLink(scratch))
        val work = Files.createTempDirectory(scratch, "r5-").toRealPath()
        val serving = Files.createDirectory(work.resolve("a")).toRealPath()
        val artifactBytes = listOf(Artifact.A, Artifact.B).associateWith { artifact ->
            checkNotNull(javaClass.getResourceAsStream("/local-config-activation/${artifact.resource}"))
                .use { it.readAllBytes() }.also { assertEquals(artifact.sha256, sha256(it)) }
        }
        val baselineArtifact = serving.resolve("${Artifact.A.sha256}.json")
        Files.write(baselineArtifact, artifactBytes.getValue(Artifact.A), CREATE_NEW)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("rejection")).toRealPath()
            fun declare(path: Path, artifactDirectory: Path, id: String, expected: Any,
                        artifactDigest: String = Artifact.B.sha256, schemaDigest: String = schemaSha256,
                        sourceCommit: String = Artifact.B.sourceCommit): Path {
                saveJson(path, linkedMapOf("formatVersion" to 1, "endpoint" to database.endpoint.toString(),
                    "table" to catalogTable, "namespace" to configNamespace, "operationId" to id,
                    "expectedGeneration" to expected, "artifactDirectory" to artifactDirectory.toString(),
                    "artifactSha256" to artifactDigest, "schemaSha256" to schemaDigest, "sourceCommit" to sourceCommit,
                    "sourcePath" to "config/runtime-config.json", "schemaCommit" to schemaCommit))
                return path
            }
            val baselineDeclaration = declare(work.resolve("a.json"), serving, baselineId, 0,
                Artifact.A.sha256, schemaSha256, Artifact.A.sourceCommit)
            val candidateArtifacts = mutableListOf<Path>()
            fun candidate(label: String, bytes: ByteArray, namedDigest: String = Artifact.B.sha256): Path {
                val directory = Files.createDirectory(work.resolve(label)).toRealPath()
                val file = directory.resolve("$namedDigest.json")
                Files.write(file, bytes, CREATE_NEW)
                candidateArtifacts.add(file)
                return directory
            }
            // All input mutations below are isolated, frozen before the baseline is activated.
            val malformedDirectory = candidate("m", artifactBytes.getValue(Artifact.B))
            val malformed = Rejection("m", "reject-boolean-01",
                declare(work.resolve("m.json"), malformedDirectory, "reject-boolean-01", true),
                64, "INVALID_COMMAND", null)
            val mismatchedDirectory = candidate("d", artifactBytes.getValue(Artifact.A))
            val mismatch = Rejection("d", "reject-digest-01",
                declare(work.resolve("d.json"), mismatchedDirectory, "reject-digest-01", 1),
                64, "INVALID_COMMAND", null)
            // Existing wrapper classifies this present-file checksum disagreement as INVALID_COMMAND64.
            assertFalse(Artifact.A.sha256 == Artifact.B.sha256)
            val pinsDirectory = candidate("s", artifactBytes.getValue(Artifact.B))
            val pins = Rejection("s", "reject-pins-01",
                declare(work.resolve("s.json"), pinsDirectory, "reject-pins-01", 1,
                    schemaDigest = "0".repeat(64), sourceCommit = Artifact.A.sourceCommit),
                4, "ARTIFACT_REJECTED", Artifact.A)
            // This combines source/schema pin disagreement; it does not isolate the two guards.
            val incompatible = (json.readTree(artifactBytes.getValue(Artifact.B)) as ObjectNode).deepCopy()
            val configuration = (json.readTree(Base64.getDecoder().decode(incompatible.get("configurationBase64").stringValue())) as ObjectNode).deepCopy()
            configuration.put("schemaVersion", 2)
            incompatible.put("configurationBase64", Base64.getEncoder().encodeToString(json.writeValueAsBytes(configuration)))
            val incompatibleBytes = (json.writeValueAsString(incompatible) + "\n").toByteArray(Charsets.UTF_8)
            val incompatibleDigest = sha256(incompatibleBytes)
            assertEquals(2, json.readTree(Base64.getDecoder().decode(incompatible.get("configurationBase64").stringValue())).get("schemaVersion").intValue())
            val wireDirectory = candidate("w", incompatibleBytes, incompatibleDigest)
            val wire = Rejection("w", "reject-wire-01",
                declare(work.resolve("w.json"), wireDirectory, "reject-wire-01", 1, incompatibleDigest),
                4, "ARTIFACT_REJECTED", Artifact.B)
            val rejections = listOf(malformed, mismatch, pins, wire)
            val immutable = (listOf(baselineArtifact, baselineDeclaration) + candidateArtifacts + rejections.map { it.declaration })
                .associateWith { Files.readAllBytes(it) }
            saveJson(evidence.resolve("inputs-before.json"), mapOf("workDirectory" to work.toString(),
                "files" to immutable.keys.map(::fileRef), "qualification" to "FOUR_FROZEN_INVALID_CASES_NO_CONFIG_STATE_SEEDS"))
            val keys = linkedMapOf("active" to "active", baselineId to "activation#$baselineId") +
                rejections.associate { it.id to "activation#${it.id}" }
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
                            "qualification" to "ACTUAL_STRONG_SDK_REPRESENTATION_NOT_RAW_HTTP_WIRE"))
                        response
                    }
                }
            fun assertBaseline(state: Map<String, GetItemResponse>) {
                state.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()) }
                val common = mapOf("pk" to string(configNamespace), "generation" to number(1), "operationId" to string(baselineId),
                    "artifactSha256" to string(Artifact.A.sha256), "schemaSha256" to string(schemaSha256),
                    "sourceCommit" to string(Artifact.A.sourceCommit), "schemaCommit" to string(schemaCommit))
                assertEquals(common + mapOf("sk" to string("active"), "kind" to string("runtime-config-active-v1")), state.getValue("active").item())
                assertEquals(common + mapOf("sk" to string("activation#$baselineId"), "kind" to string("runtime-config-activation-v1"),
                    "expectedGeneration" to number(0)), state.getValue(baselineId).item())
                rejections.forEach { assertTrue(state.getValue(it.id).item().isEmpty(), "Rejected candidate history must remain absent.") }
            }
            val empty = observe("0")
            empty.values.forEach { assertEquals(200, it.sdkHttpResponse().statusCode()); assertTrue(it.item().isEmpty()) }

            SpringApplicationBuilder(CoreApplication::class.java).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=${database.endpoint}", "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable", "--local.supporters-store.namespace=$namespace",
                "--local.runtime-config-store.endpoint=${database.endpoint}", "--local.runtime-config-store.table=$catalogTable",
                "--local.runtime-config-store.namespace=$configNamespace", "--local.runtime-config-store.artifact-directory=$serving",
                "--local.runtime-config-store.schema-sha256=$schemaSha256",
            ).use { context ->
                context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                val server = context as ServletWebServerApplicationContext
                val port = checkNotNull(server.webServer).port
                val pid = ProcessHandle.current().pid()
                val endpoint = URI("http://127.0.0.1:$port/v1/config")
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    fun read(label: String, condition: String? = null, uri: URI = endpoint): HttpResponse<ByteArray> {
                        val began = Instant.now().toString()
                        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                        if (condition != null) request.header("If-None-Match", condition)
                        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                        val raw = evidence.resolve("$label-body.bin")
                        Files.write(raw, response.body(), CREATE_NEW)
                        saveJson(evidence.resolve("$label-http.json"), mapOf("url" to uri.toString(), "requestIfNoneMatch" to condition,
                            "status" to response.statusCode(), "headers" to response.headers().map(), "actualBody" to fileRef(raw),
                            "startedUtc" to began, "endedUtc" to Instant.now().toString(), "pid" to ProcessHandle.current().pid(),
                            "contextId" to context.id, "port" to checkNotNull(server.webServer).port))
                        assertTrue(context.isActive)
                        assertEquals(pid, ProcessHandle.current().pid())
                        assertEquals(port, checkNotNull(server.webServer).port)
                        return response
                    }
                    val supporters = read("supporters", uri = URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
                    assertEquals(200, supporters.statusCode())
                    assertEquals(0, json.readTree(supporters.body()).get("items").size())
                    assertUnavailable(read("0"))
                    val accepted = RuntimeConfigFormalReleaseTestProcess.release(Files.createDirectory(work.resolve("1")).toRealPath(), baselineDeclaration)
                    saveResult(evidence.resolve("baseline-process.json"), accepted, baselineDeclaration)
                    val baselineState = observe("1")
                    val baselineHttp = read("1")
                    RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(accepted,
                        Artifact.A.sha256, schemaSha256, Artifact.A.sourceCommit, schemaCommit)
                    assertEquals(0, accepted.exit)
                    assertEquals("CONFIRMED", accepted.body.get("outcome").stringValue())
                    assertBaseline(baselineState)
                    val validator = assertPolicy(baselineHttp, Artifact.A)
                    assertNotModified(read("1-c", validator), validator)

                    for (rejected in rejections) {
                        // Invocation output parents are fresh; declarations/candidate bytes never change.
                        val result = RuntimeConfigFormalReleaseTestProcess.release(
                            Files.createDirectory(work.resolve("p${rejected.label}")).toRealPath(), rejected.declaration)
                        saveResult(evidence.resolve("${rejected.label}-process.json"), result, rejected.declaration)
                        val state = observe(rejected.label)
                        val response = read(rejected.label)
                        // Preserve real state/public results before inspecting the expected refusal.
                        assertRejection(result, rejected)
                        assertBaseline(state)
                        assertEquals(baselineState.mapValues { it.value.item() }, state.mapValues { it.value.item() })
                        assertArrayEquals(baselineHttp.body(), response.body())
                        assertEquals(validator, assertPolicy(response, Artifact.A))
                        assertNotModified(read("${rejected.label}-c", validator), validator)
                        for ((path, raw) in immutable) assertArrayEquals(raw, Files.readAllBytes(path))
                    }
                }
            }
            saveJson(evidence.resolve("inputs-after.json"), mapOf("files" to immutable.keys.map(::fileRef)))
            for ((path, raw) in immutable) assertArrayEquals(raw, Files.readAllBytes(path))
        }
    }

    private data class Rejection(val label: String, val id: String, val declaration: Path,
                                 val exit: Int, val outcome: String, val formalArtifact: Artifact?)

    private fun assertRejection(result: RuntimeConfigFormalReleaseTestProcess.Result, expected: Rejection) {
        assertEquals(expected.exit, result.exit)
        assertEquals("{\"outcome\":\"${expected.outcome}\"}\n", result.stdout)
        assertEquals(setOf("outcome"), result.body.properties().map { it.key }.toSet())
        assertEquals(expected.outcome, result.body.get("outcome").stringValue())
        val command = RuntimeConfigFormalReleaseTestProcess.assertNormalTransport(result)
        val transport = readJson(result.artifacts.resolve("process-receipt.json"))
        assertEquals(2L, long(transport, "schemaVersion"))
        assertEquals("JAVA_PRIVATE_TEST_CONTROLLER_PROCESS", text(transport, "role"))
        assertEquals(0, result.controllerExit)
        assertEquals(result.controllerExit.toLong(), long(transport, "exitCode"))
        assertFalse(bool(transport, "sampledProcessHandleControl"))
        val job = readJson(reference(transport.get("jobReceipt"), result.jobReceipt))
        assertEquals("NORMAL", text(job, "outcome"))
        assertEquals(result.exit.toLong(), long(job, "wrapperExitCode"))
        assertEquals(result.wrapperPid, long(job, "wrapperPid"))
        assertEquals(0L, long(job, "jobActiveProcesses"))
        assertFalse(bool(job, "forcedStop"))
        assertTrue(transport.get("observedProcesses").values().isNotEmpty())
        transport.get("observedProcesses").values().forEach {
            assertTrue(long(it, "pid") > 0)
            assertTrue(bool(it, "observationalOnly"))
            assertEquals("NONE", text(it, "terminationAuthority"))
        }
        val actualJavaCommand = readJson(reference(transport.get("command"), result.artifacts.resolve("process-command.json")))
        assertEquals(240L, long(command, "configuredTimeoutSeconds"))
        val manifest = Path.of(checkNotNull(System.getProperty("local.config.release.inputs"))).toRealPath()
        assertEquals(manifest, reference(actualJavaCommand.get("testManifest")))
        val outer = readJson(manifest)
        val wrapper = pinned(outer.get("wrapper"))
        val inputsFile = reference(command.get("inputsFile"))
        val inputs = readJson(inputsFile)
        val operator = outer.get("operatorInputs")
        operator.properties().forEach { assertEquals(it.value, inputs.get(it.key)) }
        val python = pinned(inputs.get("python"))
        assertEquals(wrapper, reference(command.get("wrapper")))
        assertEquals(python, reference(command.get("python")))
        assertEquals(expected.declaration, reference(command.get("declarationFile")))
        val classpath = reference(command.get("classpathFile"))
        assertEquals(classpath, Path.of(ordinary(text(inputs, "classpathFile"))).toRealPath())
        assertEquals(sha256(Files.readAllBytes(classpath)), text(inputs, "classpathSha256"))
        assertEquals(checkNotNull(System.getProperty("local.supporter.cli.classpath")), Files.readString(classpath))
        assertEquals(listOf(python.toString(), "-I", "-X", "utf8", wrapper.toString(), "release-synthetic",
            "--synthetic-local-only", "--inputs-file", inputsFile.toString(), "--declaration-file", expected.declaration.toString(),
            "--evidence-directory", result.operatorEvidence.toString()), strings(command.get("argv")))
        val receipt = readJson(result.operatorEvidence.resolve("receipt.json"))
        assertEquals(expected.exit.toLong(), long(receipt, "exitCode"))
        assertEquals(expected.outcome, text(receipt, "outcome"))
        assertFalse(bool(receipt, "formalBuildValidated"))
        assertFalse(bool(receipt, "formalVerifyValidated"))
        assertFalse(receipt.get("stages").has("activation"))
        assertFalse(Files.exists(result.operatorEvidence.resolve("activation"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(result.operatorEvidence.resolve("formal-verify"), NOFOLLOW_LINKS))
        if (expected.formalArtifact == null) {
            assertEquals("inputs", text(receipt, "failureStage"))
            assertFalse(bool(receipt, "inputsStable"))
            assertEquals(0, receipt.get("stages").size())
            assertTrue(receipt.get("inputsBefore").isNull && receipt.get("inputsAfter").isNull)
            assertFalse(Files.exists(result.operatorEvidence.resolve("formal-build"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(result.operatorEvidence.resolve("inputs-before.json"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(result.operatorEvidence.resolve("inputs-after.json"), NOFOLLOW_LINKS))
            assertTrue(Files.list(result.operatorEvidence).use { files -> files.noneMatch { Files.isDirectory(it, NOFOLLOW_LINKS) } })
            return
        }
        assertEquals("formal-build", text(receipt, "failureStage"))
        assertTrue(bool(receipt, "inputsStable"))
        assertEquals(setOf("formalBuild"), receipt.get("stages").properties().map { it.key }.toSet())
        val before = readJson(reference(receipt.get("inputsBefore"), result.operatorEvidence.resolve("inputs-before.json")))
        val after = readJson(reference(receipt.get("inputsAfter"), result.operatorEvidence.resolve("inputs-after.json")))
        assertEquals(before, after)
        assertEquals(text(inputs, "toolCommit"), text(before, "toolCommit"))
        assertEquals(schemaCommit, text(inputs, "toolCommit"))
        val pinnedFiles = before.get("files").properties().map { reference(it.value) }.toSet()
        assertEquals(13, before.get("files").size())
        assertEquals(13, pinnedFiles.size)
        assertTrue(pinnedFiles.containsAll(listOf(inputsFile, expected.declaration, classpath, wrapper, python)))
        for (name in listOf("uv", "git", "java")) assertTrue(pinnedFiles.contains(pinned(inputs.get(name))))
        val declarations = readJson(expected.declaration)
        val suppliedArtifact = Path.of(text(declarations, "artifactDirectory")).resolve(text(declarations, "artifactSha256") + ".json").toRealPath()
        assertTrue(pinnedFiles.contains(suppliedArtifact))
        assertEquals(text(declarations, "artifactSha256"), sha256(Files.readAllBytes(suppliedArtifact)))
        val project = result.operatorEvidence.resolve("t").toRealPath()
        val blobs = before.get("toolBlobs")
        assertEquals(toolPaths.toSet(), blobs.properties().map { it.key }.toSet())
        for (toolPath in toolPaths) {
            val copy = project.resolve(toolPath.substringAfterLast('/'))
            assertTrue(pinnedFiles.contains(copy))
            val raw = Files.readAllBytes(copy)
            val objectId = text(blobs, toolPath)
            val hash = MessageDigest.getInstance(if (objectId.length == 40) "SHA-1" else "SHA-256")
            hash.update("blob ${raw.size}\u0000".toByteArray(Charsets.UTF_8))
            assertEquals(objectId, HexFormat.of().formatHex(hash.digest(raw)))
        }
        val stages = listOf("g0") + (1..4).flatMap { listOf("g${it}a", "g${it}b") } + "formal-build"
        val observedStageDirectories = Files.list(result.operatorEvidence).use { files ->
            files.filter { Files.isDirectory(it, NOFOLLOW_LINKS) && Files.isRegularFile(it.resolve("receipt.json"), NOFOLLOW_LINKS) }
                .map { it.fileName.toString() }.toList().toSet()
        }
        assertEquals(stages.toSet(), observedStageDirectories)
        for (stage in stages) {
            val directory = result.operatorEvidence.resolve(stage)
            val stageReceipt = readJson(directory.resolve("receipt.json"))
            assertEquals(stage, text(stageReceipt, "stage"))
            assertEquals(0L, long(stageReceipt, "exitCode"))
            assertTrue(long(stageReceipt, "pid") > 0 && long(stageReceipt, "pid") != long(transport, "pid") &&
                long(stageReceipt, "pid") != result.wrapperPid)
            for (flag in listOf("timedOut", "forcedStop", "processAlive", "cleanupFailed")) assertFalse(bool(stageReceipt, flag))
            assertEquals(0L, long(stageReceipt, "jobActiveProcesses"))
            reference(stageReceipt.get("stderr"), directory.resolve("stderr.log"))
            val output = reference(stageReceipt.get("stdout"), directory.resolve("stdout.log"))
            val executed = readJson(reference(stageReceipt.get("command"), directory.resolve("command.json")))
            val cap = if (stage == "formal-build") 30L else 10L
            assertEquals(cap, long(executed, "configuredTimeoutSeconds"))
            assertTrue(executed.get("timeoutSeconds").decimalValue().signum() > 0)
            assertTrue(executed.get("timeoutSeconds").decimalValue() <= cap.toBigDecimal())
            val began = Instant.parse(text(stageReceipt, "startedUtc"))
            val ended = Instant.parse(text(stageReceipt, "endedUtc"))
            assertFalse(ended.isBefore(began))
            assertFalse(began.isBefore(Instant.parse(text(job, "startedUtc"))))
            assertFalse(ended.isAfter(Instant.parse(text(job, "endedUtc"))))
            if (stage == "formal-build") {
                assertEquals(directory.resolve("receipt.json"), reference(receipt.get("stages").get("formalBuild")))
                val formal = json.readTree(Files.readString(output))
                val actual = expected.formalArtifact
                assertEquals(actual.sha256, text(formal, "sha256"))
                assertEquals(schemaSha256, text(formal, "schemaSha256"))
                assertEquals(actual.sourceCommit, text(formal.get("source"), "commit"))
                assertEquals(schemaCommit, text(formal.get("schema"), "commit"))
                val builtFile = Path.of(ordinary(text(formal, "artifact"))).toRealPath()
                assertEquals(Path.of(text(declarations, "artifactDirectory")).resolve("${actual.sha256}.json"), builtFile)
                assertEquals(actual.sha256, sha256(Files.readAllBytes(builtFile)))
                val expectedArgv = listOf(pinned(inputs.get("uv")).toString(), "run", "--frozen", "--offline", "--no-env-file", "--no-config",
                    "--no-python-downloads", "--no-managed-python", "--no-build", "--project", project.toString(), "--python", python.toString(),
                    "python", project.resolve("config_artifact.py").toString(), "build", "--config-repo", text(inputs, "configRepo"),
                    "--config-commit", text(declarations, "sourceCommit"), "--config-path", "config/runtime-config.json", "--schema-repo",
                    text(inputs, "schemaRepo"), "--schema-commit", schemaCommit, "--output-dir", text(declarations, "artifactDirectory"))
                assertEquals(expectedArgv.map(::ordinary), strings(executed.get("argv")))
            } else {
                val prefix = listOf(pinned(inputs.get("git")).toString(), "--no-replace-objects", "-C", text(inputs, "toolRepo"))
                val arguments = if (stage == "g0") listOf("rev-parse", "--verify", schemaCommit + "^{commit}") else {
                    val toolPath = toolPaths[stage[1].digitToInt() - 1]
                    if (stage.endsWith('a')) listOf("ls-tree", "-l", "-z", "--full-tree", schemaCommit, "--", toolPath)
                    else listOf("cat-file", "blob", text(blobs, toolPath))
                }
                assertEquals((prefix + arguments).map(::ordinary), strings(executed.get("argv")))
            }
        }
    }

    private fun saveResult(path: Path, result: RuntimeConfigFormalReleaseTestProcess.Result, declaration: Path) = saveJson(path, mapOf(
        "exitCode" to result.exit, "actualResult" to result.body, "declaration" to fileRef(declaration),
        "processEvidence" to result.artifacts.toString(), "operatorEvidence" to result.operatorEvidence.toString(),
        "stdout" to fileRef(result.artifacts.resolve("stdout.log")), "stderr" to fileRef(result.artifacts.resolve("stderr.log"))))
    private fun reference(node: JsonNode, expected: Path? = null): Path {
        assertEquals(setOf("path", "bytes", "sha256"), node.properties().map { it.key }.toSet())
        val path = Path.of(ordinary(text(node, "path"))).toRealPath()
        if (expected != null) assertEquals(expected, path)
        assertTrue(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
        assertEquals(long(node, "bytes"), Files.size(path))
        assertEquals(text(node, "sha256"), sha256(Files.readAllBytes(path)))
        return path
    }
    private fun pinned(node: JsonNode): Path {
        val path = Path.of(ordinary(text(node, "path"))).toRealPath()
        assertEquals(text(node, "sha256"), sha256(Files.readAllBytes(path)))
        return path
    }
    private fun strings(node: JsonNode): List<String> { assertTrue(node.isArray); return node.values().map { ordinary(it.stringValue()) } }
    private fun ordinary(value: String): String = when {
        value.startsWith("\\\\?\\UNC\\") -> "\\\\" + value.drop(8)
        value.startsWith("\\\\?\\") -> value.drop(4)
        else -> value
    }
    private fun text(node: JsonNode, field: String): String = node.get(field).let { assertTrue(it.isString); it.stringValue() }
    private fun long(node: JsonNode, field: String): Long = node.get(field).let { assertTrue(it.isIntegralNumber); it.decimalValue().longValueExact() }
    private fun bool(node: JsonNode, field: String): Boolean = node.get(field).let { assertTrue(it.isBoolean); it.booleanValue() }
    private fun readJson(path: Path): JsonNode = json.readTree(Files.readAllBytes(path))
    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(), "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun saveJson(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", CREATE_NEW)
    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    private fun number(value: Long): AttributeValue = AttributeValue.builder().n(value.toString()).build()
    private fun sha256(raw: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))
    private companion object {
        val json = JsonMapper.builder().build()
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val baselineId = "rejection-baseline-a-01"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
        val toolPaths = listOf("tools/config_artifact/config_artifact.py", "tools/config_artifact/schema_export.py",
            "tools/config_artifact/pyproject.toml", "tools/config_artifact/uv.lock")
    }
}
