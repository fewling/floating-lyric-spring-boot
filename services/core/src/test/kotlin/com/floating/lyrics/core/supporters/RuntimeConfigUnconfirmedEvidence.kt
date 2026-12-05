package com.floating.lyrics.core.supporters

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Qualifies an actual ordinary JVM2, without copying or falsifying a Result for the first-tracer checker. */
internal object RuntimeConfigUnconfirmedEvidence {
    fun assertActual(
        result: RuntimeConfigFormalReleaseTestProcess.Result,
        declarationFile: Path,
        artifactFile: Path,
        artifactSha256: String,
        schemaSha256: String,
        sourceCommit: String,
        schemaCommit: String,
    ) {
        require(result.exit == 2 && result.stdout == "{\"outcome\":\"UNCONFIRMED\"}\n")
        require(result.body == oneObject(result.stdout))
        val command = RuntimeConfigFormalReleaseTestProcess.assertNormalTransport(result)
        val transport = obj(read(result.artifacts.resolve("process-receipt.json")))
        require(long(transport, "schemaVersion") == 2L && string(transport, "role") == "JAVA_PRIVATE_TEST_CONTROLLER_PROCESS" &&
            bool(transport, "setupComplete") && long(transport, "pid") > 0 && result.controllerExit == 0 &&
            long(transport, "exitCode") == result.controllerExit.toLong() && !bool(transport, "timedOut") && !bool(transport, "forcedStop") &&
            !bool(transport, "processAlive") && transport.get("cleanupFailureType").isNull)
        val ownedJob = obj(read(ref(transport.get("jobReceipt"), result.jobReceipt)))
        require(long(ownedJob, "schemaVersion") == 1L && string(ownedJob, "role") == "PRIVATE_TEST_OUTER_JOB" &&
            string(ownedJob, "outcome") == "NORMAL" && long(ownedJob, "controllerPid") == long(transport, "pid") &&
            long(ownedJob, "wrapperPid") == result.wrapperPid && result.wrapperPid > 0 &&
            result.wrapperPid != long(transport, "pid") && long(ownedJob, "wrapperExitCode") == 2L)
        require(text(ref(transport.get("wrapperStdout"), result.artifacts.resolve("stdout.log"))) == result.stdout)
        require(text(ref(transport.get("wrapperStderr"), result.artifacts.resolve("stderr.log"))) == result.stderr)
        val controllerCommand = read(ref(transport.get("command"), result.artifacts.resolve("process-command.json")))
        require(long(controllerCommand, "schemaVersion") == 2L && string(controllerCommand, "role") == "JAVA_TO_PRIVATE_TEST_CONTROLLER")
        require(long(command, "schemaVersion") == 1L && string(command, "role") == "WRAPPER_COMMAND_FOR_PRIVATE_TEST_JOB" &&
            long(command, "configuredTimeoutSeconds") == 240L &&
            path(string(command, "cwd"), directory = true) == result.artifacts)
        val manifestFile = path(checkNotNull(System.getProperty("local.config.release.inputs")))
        require(ref(controllerCommand.get("testManifest")) == manifestFile)
        val manifest = obj(read(manifestFile), setOf("formatVersion", "wrapper", "operatorInputs"))
        require(long(manifest, "formatVersion") == 1L)
        val inputsFile = ref(command.get("inputsFile"))
        val inputs = obj(read(inputsFile), inputFields)
        require(long(inputs, "formatVersion") == 1L)
        val operator = obj(manifest.get("operatorInputs"), inputFields - setOf("classpathFile", "classpathSha256"))
        for (name in inputFields - setOf("classpathFile", "classpathSha256")) require(inputs.get(name) == operator.get(name))
        val wrapper = pin(manifest.get("wrapper"))
        require(ref(command.get("wrapper")) == wrapper)
        val selected = listOf("python", "uv", "git", "java").associateWith { pin(inputs.get(it)) }
        require(ref(command.get("python")) == selected.getValue("python"))
        require(ref(command.get("declarationFile")) == declarationFile)
        val declaration = obj(read(declarationFile), declarationFields)
        require(long(declaration, "formatVersion") == 1L && long(declaration, "expectedGeneration") == 0L &&
            string(declaration, "artifactSha256") == artifactSha256 && string(declaration, "schemaSha256") == schemaSha256 &&
            string(declaration, "sourceCommit") == sourceCommit && string(declaration, "schemaCommit") == schemaCommit &&
            string(declaration, "sourcePath") == "config/runtime-config.json")
        val classpath = ref(command.get("classpathFile"))
        require(path(string(inputs, "classpathFile")) == classpath && sha(Files.readAllBytes(classpath)) == string(inputs, "classpathSha256"))
        val actualClasspath = checkNotNull(System.getProperty("local.supporter.cli.classpath"))
        require(text(classpath) == actualClasspath)
        require(artifactFile == path(string(declaration, "artifactDirectory"), directory = true).resolve("$artifactSha256.json") &&
            sha(Files.readAllBytes(artifactFile)) == artifactSha256)
        val envelope = read(artifactFile)
        val expectedSource = envelope.get("source")
        val expectedSchema = envelope.get("schema")
        require(string(expectedSource, "commit") == sourceCommit && string(expectedSource, "path") == string(declaration, "sourcePath") &&
            string(expectedSchema, "commit") == schemaCommit && string(expectedSchema, "sha256") == schemaSha256)
        val argv = listOf(selected.getValue("python").toString(), "-I", "-X", "utf8", wrapper.toString(), "release-synthetic",
            "--synthetic-local-only", "--inputs-file", inputsFile.toString(), "--declaration-file", declarationFile.toString(),
            "--evidence-directory", result.operatorEvidence.toString())
        require(arguments(command.get("argv")) == argv.map(::ordinary))
        val top = obj(read(result.operatorEvidence.resolve("receipt.json")), setOf("schemaVersion", "outcome", "exitCode",
            "inputsStable", "formalBuildValidated", "formalVerifyValidated", "stages", "inputsBefore", "inputsAfter"))
        require(long(top, "schemaVersion") == 1L && string(top, "outcome") == "UNCONFIRMED" && long(top, "exitCode") == 2L &&
            bool(top, "inputsStable") && bool(top, "formalBuildValidated") && bool(top, "formalVerifyValidated"))
        val before = obj(read(ref(top.get("inputsBefore"), result.operatorEvidence.resolve("inputs-before.json"))),
            setOf("schemaVersion", "toolCommit", "toolBlobs", "files"))
        val after = read(ref(top.get("inputsAfter"), result.operatorEvidence.resolve("inputs-after.json")))
        require(before == after && long(before, "schemaVersion") == 1L && string(before, "toolCommit") == schemaCommit &&
            string(inputs, "toolCommit") == schemaCommit)
        val files = obj(before.get("files"))
        require(files.size() == 13)
        val pinned = files.properties().map { ref(it.value) }.toSet()
        require(pinned.size == 13 && pinned.containsAll(setOf(inputsFile, declarationFile, classpath, artifactFile, wrapper) + selected.values))
        val tool = path(result.operatorEvidence.resolve("t").toString(), directory = true)
        val copies = toolFiles.associateWith { name -> tool.resolve(name.substringAfterLast('/')) }
        require(pinned == setOf(inputsFile, declarationFile, classpath, artifactFile, wrapper) + selected.values + copies.values)
        val blobs = obj(before.get("toolBlobs"), toolFiles)
        for ((name, file) in copies) {
            val id = string(blobs, name)
            require(Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})").matches(id))
            val raw = Files.readAllBytes(file)
            val digest = MessageDigest.getInstance(if (id.length == 40) "SHA-1" else "SHA-256")
            digest.update("blob ${raw.size}\u0000".toByteArray(UTF_8))
            require(HexFormat.of().formatHex(digest.digest(raw)) == id)
        }
        val stages = obj(top.get("stages"), setOf("formalBuild", "formalVerify", "activation"))
        var previousEnd = Instant.parse(string(ownedJob, "startedUtc"))
        for ((key, stage, cap) in listOf(Triple("formalBuild", "formal-build", 30), Triple("formalVerify", "formal-verify", 30),
            Triple("activation", "activation", 25))) {
            val directory = result.operatorEvidence.resolve(stage)
            val receipt = obj(read(ref(stages.get(key), directory.resolve("receipt.json"))), stageFields)
            require(long(receipt, "schemaVersion") == 1L && string(receipt, "stage") == stage && long(receipt, "pid") > 0 &&
                long(receipt, "pid") != result.wrapperPid && long(receipt, "pid") != long(transport, "pid") &&
                !bool(receipt, "timedOut") && !bool(receipt, "forcedStop") &&
                !bool(receipt, "processAlive") && long(receipt, "jobActiveProcesses") == 0L && !bool(receipt, "cleanupFailed"))
            val began = Instant.parse(string(receipt, "startedUtc"))
            val ended = Instant.parse(string(receipt, "endedUtc"))
            require(!began.isBefore(previousEnd) && !ended.isBefore(began) && !ended.isAfter(Instant.parse(string(ownedJob, "endedUtc"))))
            previousEnd = ended
            val executed = obj(read(ref(receipt.get("command"), directory.resolve("command.json"))),
                setOf("schemaVersion", "stage", "argv", "cwd", "configuredTimeoutSeconds", "timeoutSeconds") +
                    if (stage == "activation") setOf("argumentFile") else emptySet())
            require(long(executed, "schemaVersion") == 1L && string(executed, "stage") == stage &&
                path(string(executed, "cwd"), directory = true) == result.operatorEvidence && long(executed, "configuredTimeoutSeconds") == cap.toLong())
            val timeout = executed.get("timeoutSeconds")
            require(timeout.isNumber && timeout.decimalValue().signum() > 0 && timeout.decimalValue() <= cap.toBigDecimal())
            val stdout = text(ref(receipt.get("stdout"), directory.resolve("stdout.log")))
            ref(receipt.get("stderr"), directory.resolve("stderr.log"))
            if (stage == "activation") {
                require(long(receipt, "exitCode") == 2L && stdout == result.stdout && oneObject(stdout) == result.body)
                val argfile = ref(executed.get("argumentFile"), directory.resolve("a.txt"))
                require(arguments(executed.get("argv")) == listOf(selected.getValue("java").toString(), "@$argfile"))
                require(argumentFile(argfile) == listOf("-Djava.io.tmpdir=${result.operatorEvidence.resolve("tmp")}", "-cp", actualClasspath,
                    "com.floating.lyrics.core.config.LocalRuntimeConfigCli", "activate", "--synthetic-local-only", "--declaration-file", declarationFile.toString()))
            } else {
                require(long(receipt, "exitCode") == 0L)
                val formal = obj(oneObject(if (stdout.endsWith("\r\n")) stdout.dropLast(2) + "\n" else stdout),
                    setOf("artifact", "sha256", "schemaSha256", "source", "schema"))
                require(path(string(formal, "artifact")) == artifactFile && string(formal, "sha256") == artifactSha256 &&
                    string(formal, "schemaSha256") == schemaSha256 && formal.get("source") == expectedSource && formal.get("schema") == expectedSchema)
                val common = listOf(selected.getValue("uv").toString(), "run", "--frozen", "--offline", "--no-env-file", "--no-config",
                    "--no-python-downloads", "--no-managed-python", "--no-build", "--project", tool.toString(), "--python",
                    selected.getValue("python").toString(), "python", tool.resolve("config_artifact.py").toString())
                val options = if (stage == "formal-build") listOf("build", "--config-repo", string(inputs, "configRepo"), "--config-commit", sourceCommit,
                    "--config-path", string(declaration, "sourcePath"), "--schema-repo", string(inputs, "schemaRepo"), "--schema-commit", schemaCommit,
                    "--output-dir", string(declaration, "artifactDirectory")) else listOf("verify", "--artifact", artifactFile.toString(),
                    "--expected-sha256", artifactSha256, "--expected-schema-sha256", schemaSha256,
                    "--config-repo", string(inputs, "configRepo"), "--schema-repo", string(inputs, "schemaRepo"))
                require(arguments(executed.get("argv")) == (common + options).map(::ordinary))
            }
        }
    }

    private fun argumentFile(file: Path): List<String> {
        val raw = text(file); require(raw.endsWith('\n') && '\r' !in raw)
        return raw.dropLast(1).split('\n').map { line ->
            require(line.length >= 2 && line.first() == '"' && line.last() == '"')
            buildString {
                var index = 1
                while (index < line.lastIndex) {
                    val next = line[index++]
                    if (next == '\\') { require(index < line.lastIndex && line[index] in setOf('\\', '"')); append(line[index++]) }
                    else { require(next != '"' && next != '\u0000'); append(next) }
                }
            }
        }
    }
    private fun arguments(node: JsonNode): List<String> {
        require(node.isArray)
        return node.values().map { require(it.isString); ordinary(it.stringValue()) }
    }
    private fun pin(node: JsonNode): Path {
        obj(node, setOf("path", "sha256")); val file = path(string(node, "path"))
        require(Regex("[0-9a-f]{64}").matches(string(node, "sha256")) && sha(Files.readAllBytes(file)) == string(node, "sha256")); return file
    }
    private fun ref(node: JsonNode, expected: Path? = null): Path {
        obj(node, setOf("path", "bytes", "sha256")); val file = path(string(node, "path"))
        require((expected == null || file == expected) && long(node, "bytes") == Files.size(file) &&
            Regex("[0-9a-f]{64}").matches(string(node, "sha256")) && sha(Files.readAllBytes(file)) == string(node, "sha256")); return file
    }
    private fun path(value: String, directory: Boolean = false): Path {
        val result = Path.of(ordinary(value)); require(result.isAbsolute && result.normalize() == result)
        var part: Path? = result
        while (part != null) { require(!Files.isSymbolicLink(part)); part = part.parent }
        require((if (directory) Files.isDirectory(result, NOFOLLOW_LINKS) else Files.isRegularFile(result, NOFOLLOW_LINKS)) && result.toRealPath() == result)
        return result
    }
    private fun ordinary(value: String): String = when {
        value.startsWith("@\\\\?\\") -> "@" + ordinary(value.drop(1))
        value.startsWith("\\\\?\\UNC\\") -> "\\\\" + value.drop(8)
        value.startsWith("\\\\?\\") -> value.drop(4)
        else -> value
    }
    private fun obj(node: JsonNode, fields: Set<String>? = null): JsonNode {
        require(node.isObject && (fields == null || node.properties().map { it.key }.toSet() == fields)); return node
    }
    private fun string(node: JsonNode, key: String): String = node.get(key).let { require(it.isString); it.stringValue() }
    private fun long(node: JsonNode, key: String): Long = node.get(key).let { require(it.isIntegralNumber); checkNotNull(it.toString().toLongOrNull()) }
    private fun bool(node: JsonNode, key: String): Boolean = node.get(key).let { require(it.isBoolean); it.booleanValue() }
    private fun oneObject(raw: String): JsonNode {
        require(raw.endsWith('\n') && raw.count { it == '\n' } == 1 && '\r' !in raw)
        return obj(json.readTree(raw))
    }
    private fun text(file: Path): String = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString()
    private fun read(file: Path): JsonNode = json.readTree(text(path(file.toString())))
    private fun sha(raw: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))
    private val inputFields = setOf("formatVersion", "python", "uv", "git", "java", "toolRepo", "toolCommit", "schemaRepo", "configRepo", "classpathFile", "classpathSha256")
    private val declarationFields = setOf("formatVersion", "endpoint", "table", "namespace", "operationId", "expectedGeneration", "artifactDirectory", "artifactSha256", "schemaSha256", "sourceCommit", "sourcePath", "schemaCommit")
    private val stageFields = setOf("schemaVersion", "stage", "pid", "startedUtc", "endedUtc", "exitCode", "timedOut", "forcedStop", "processAlive", "jobActiveProcesses", "cleanupFailed", "command", "stdout", "stderr")
    private val toolFiles = setOf("tools/config_artifact/config_artifact.py", "tools/config_artifact/schema_export.py", "tools/config_artifact/pyproject.toml", "tools/config_artifact/uv.lock")
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
}
