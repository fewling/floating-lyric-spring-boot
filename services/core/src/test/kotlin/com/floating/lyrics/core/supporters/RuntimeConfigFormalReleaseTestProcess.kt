package com.floating.lyrics.core.supporters

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** One pinned, separately owned formal-release wrapper; never a direct activation call. */
internal object RuntimeConfigFormalReleaseTestProcess {
    data class Result(
        val exit: Int,
        val body: JsonNode,
        val stdout: String,
        val stderr: String,
        val artifacts: Path,
        val operatorEvidence: Path,
    )

    fun release(directory: Path, declarationFile: Path): Result {
        val scratch = canonicalDirectory(inputPath(checkNotNull(System.getenv("TMPDIR")) {
            "Root must select explicit owned scratch; there is no default temporary directory."
        }))
        val parent = canonicalDirectory(directory)
        require(!samePath(parent, scratch) && within(parent, scratch)) { "Release evidence must use the explicit owned scratch." }
        val run = Files.createDirectory(parent.resolve("p")).toRealPath()
        val operatorEvidence = run.resolve("e")
        val temporary = Files.createDirectory(run.resolve("t")).toRealPath()
        val stdoutFile = Files.createFile(run.resolve("stdout.log"))
        val stderrFile = Files.createFile(run.resolve("stderr.log"))
        val commandFile = run.resolve("process-command.json")
        val receiptFile = run.resolve("process-receipt.json")
        val owned = linkedSetOf<ProcessHandle>()
        val attempted = Instant.now()
        var started: Instant? = null
        var process: Process? = null
        var timedOut = false
        var forced = false
        var setupComplete = false
        var failureType: String? = null
        var cleanupFailure: Throwable? = null
        try {
            val manifest = canonicalFile(inputPath(checkNotNull(System.getProperty("local.config.release.inputs")) {
                "Root must supply local.config.release.inputs; the formal workflow must not skip missing inputs."
            }))
            val outer = objectWith(readJson(manifest), setOf("formatVersion", "wrapper", "operatorInputs"))
            versionOne(outer, "formatVersion")
            val wrapper = pinnedFile(outer.get("wrapper"))
            val operator = objectWith(outer.get("operatorInputs"), operatorKeys)
            versionOne(operator, "formatVersion")
            executableNames.forEach { pinnedFile(operator.get(it)) }
            listOf("toolRepo", "schemaRepo", "configRepo").forEach { canonicalDirectory(inputPath(text(operator, it))) }
            require(commit.matches(text(operator, "toolCommit"))) { "An exact formal-tool Git commit is required." }
            val python = pinnedFile(operator.get("python"))
            val declaration = canonicalFile(declarationFile)
            val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
                "Root must wire the existing actual CLI classpath, not a cache or fallback."
            }
            require(classpath.isNotBlank() && classpath.none { it == '\u0000' || it == '\r' || it == '\n' })
            val classpathFile = run.resolve("c.txt")
            Files.writeString(classpathFile, classpath, UTF_8, CREATE_NEW)
            val inputsFile = run.resolve("i.json")
            val inputs = (operator as ObjectNode).deepCopy()
                .put("classpathFile", classpathFile.toString()).put("classpathSha256", sha256(classpathFile))
            writeJson(inputsFile, inputs)
            val argv = listOf(text(operator.get("python"), "path"), "-I", "-X", "utf8", text(outer.get("wrapper"), "path"), "release-synthetic",
                "--synthetic-local-only", "--inputs-file", inputsFile.toString(),
                "--declaration-file", declaration.toString(), "--evidence-directory", operatorEvidence.toString())
            val builder = ProcessBuilder(argv).directory(run.toFile())
                .redirectOutput(stdoutFile.toFile()).redirectError(stderrFile.toFile())
            val environment = builder.environment()
            val preserved = linkedMapOf<String, String>()
            for (key in listOf("SystemRoot", "WINDIR", "USERPROFILE", "LOCALAPPDATA", "APPDATA")) {
                val matches = environment.entries.filter { it.key.equals(key, ignoreCase = true) }
                require(matches.size <= 1) { "Ambiguous OS-loader or offline-cache environment aliases." }
                matches.singleOrNull()?.let { preserved[key] = it.value }
            }
            environment.clear()
            environment.putAll(preserved)
            environment["TEMP"] = temporary.toString()
            environment["TMP"] = temporary.toString()
            environment["TMPDIR"] = temporary.toString()
            writeJson(commandFile, linkedMapOf(
                "schemaVersion" to 1, "argv" to argv, "cwd" to run.toString(),
                "configuredTimeoutSeconds" to outerTimeoutSeconds,
                "environmentKeys" to environment.keys.sorted(),
                "testManifest" to fileRef(manifest), "wrapper" to fileRef(wrapper), "python" to fileRef(python),
                "inputsFile" to fileRef(inputsFile), "classpathFile" to fileRef(classpathFile),
                "declarationFile" to fileRef(declaration), "temporaryDirectory" to temporary.toString(),
                "operatorEvidence" to operatorEvidence.toString(),
            ))
            started = Instant.now()
            val child = builder.start()
            process = child
            owned.add(child.toHandle())
            setupComplete = true
            child.outputStream.close()
            val deadline = System.nanoTime() + SECONDS.toNanos(outerTimeoutSeconds)
            while (true) {
                retainDescendants(owned)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) {
                    timedOut = child.isAlive
                    break
                }
                if (child.waitFor(minOf(100L, maxOf(1L, remaining / 1_000_000L)), MILLISECONDS)) break
            }
        } catch (failure: Throwable) {
            failureType = failure.javaClass.name
            throw failure
        } finally {
            try {
                retainDescendants(owned)
                val alive = owned.filter { it.isAlive }
                if (alive.isNotEmpty()) {
                    forced = true
                    // Only retained handles descended from the process created above are eligible.
                    alive.asReversed().forEach { if (it.isAlive) it.destroyForcibly() }
                    val cleanupDeadline = System.nanoTime() + SECONDS.toNanos(5)
                    alive.forEach { handle ->
                        val remaining = cleanupDeadline - System.nanoTime()
                        if (handle.isAlive && remaining > 0) handle.onExit().get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)
                    }
                }
            } catch (failure: Throwable) {
                cleanupFailure = failure
            } finally {
                val child = process
                val receipt = linkedMapOf<String, Any?>(
                    "schemaVersion" to 1, "attemptedUtc" to attempted.toString(),
                    "startedUtc" to started?.toString(), "endedUtc" to Instant.now().toString(),
                    "deadlineUtc" to started?.plusSeconds(outerTimeoutSeconds)?.toString(),
                    "configuredTimeoutSeconds" to outerTimeoutSeconds, "setupComplete" to setupComplete,
                    "pid" to child?.pid(), "exitCode" to child?.takeUnless { it.isAlive }?.exitValue(),
                    "timedOut" to timedOut, "forcedStop" to forced, "processAlive" to (child?.isAlive ?: false),
                    "ownedProcesses" to owned.map { linkedMapOf("pid" to it.pid(), "processAlive" to it.isAlive) },
                    "stdout" to fileRef(stdoutFile), "stderr" to fileRef(stderrFile),
                    "failureType" to failureType, "cleanupFailureType" to cleanupFailure?.javaClass?.name,
                )
                if (Files.exists(commandFile, NOFOLLOW_LINKS)) receipt["command"] = fileRef(commandFile)
                writeJson(receiptFile, receipt)
            }
        }
        check(setupComplete && !timedOut && !forced && process?.isAlive == false && owned.none { it.isAlive } && cleanupFailure == null) {
            "Formal-release setup, deadline or cleanup failure is not behavioral RED; retained evidence: $run"
        }
        val output = Files.readString(stdoutFile, UTF_8)
        val error = Files.readString(stderrFile, UTF_8)
        return Result(checkNotNull(process).exitValue(), oneObjectLine(output), output, error, run, operatorEvidence)
    }

    /** Must precede the workflow's expected exit-0 assertion, including at the honest unavailable RED. */
    fun assertFormalPrerequisites(
        result: Result,
        artifactSha256: String,
        schemaSha256: String,
        sourceCommit: String,
        schemaCommit: String,
    ) {
        require(digest.matches(artifactSha256) && digest.matches(schemaSha256))
        require(commit.matches(sourceCommit) && commit.matches(schemaCommit))
        val transport = readJson(canonicalFile(result.artifacts.resolve("process-receipt.json")))
        versionOne(transport, "schemaVersion")
        require(truth(transport, "setupComplete") && !truth(transport, "timedOut") &&
            !truth(transport, "forcedStop") && !truth(transport, "processAlive")) { "Transport did not finish normally." }
        require(integer(transport, "pid") > 0 && integer(transport, "exitCode") == result.exit.toLong())
        require(Files.readString(referencedFile(transport.get("stdout"), result.artifacts.resolve("stdout.log")), UTF_8) == result.stdout &&
            Files.readString(referencedFile(transport.get("stderr"), result.artifacts.resolve("stderr.log")), UTF_8) == result.stderr &&
            oneObjectLine(result.stdout) == result.body)
        val command = readJson(referencedFile(transport.get("command"), result.artifacts.resolve("process-command.json")))
        versionOne(command, "schemaVersion")
        require(integer(command, "configuredTimeoutSeconds") == outerTimeoutSeconds && samePath(inputPath(text(command, "cwd")), result.artifacts))
        val inputsFile = referencedFile(command.get("inputsFile"))
        val inputs = objectWith(readJson(inputsFile), operatorKeys + setOf("classpathFile", "classpathSha256"))
        require(text(inputs, "toolCommit") == schemaCommit) { "The first workflow must use the same fixed formal-tool/schema commit." }
        val declarationFile = referencedFile(command.get("declarationFile"))
        val declaration = objectWith(readJson(declarationFile), declarationKeys)
        versionOne(declaration, "formatVersion")
        require(text(declaration, "artifactSha256") == artifactSha256 && text(declaration, "schemaSha256") == schemaSha256 &&
            text(declaration, "sourceCommit") == sourceCommit && text(declaration, "schemaCommit") == schemaCommit)
        referencedFile(command.get("testManifest"))
        val wrapper = referencedFile(command.get("wrapper"))
        val python = referencedFile(command.get("python"))
        require(samePath(python, pinnedFile(inputs.get("python"))))
        require(argumentsMatch(strings(command.get("argv")), listOf(python.toString(), "-I", "-X", "utf8", wrapper.toString(),
            "release-synthetic", "--synthetic-local-only", "--inputs-file", inputsFile.toString(),
            "--declaration-file", declarationFile.toString(), "--evidence-directory", result.operatorEvidence.toString()), setOf(0, 4, 8, 10, 12)))
        val classpathFile = referencedFile(command.get("classpathFile"))
        require(samePath(classpathFile, canonicalFile(inputPath(text(inputs, "classpathFile")))) && sha256(classpathFile) == text(inputs, "classpathSha256"))
        val artifact = canonicalFile(canonicalDirectory(inputPath(text(declaration, "artifactDirectory"))).resolve("$artifactSha256.json"))
        require(sha256(artifact) == artifactSha256)
        val envelope = objectWith(readJson(artifact), setOf("formatVersion", "source", "schema", "configurationBase64"))
        val source = objectWith(envelope.get("source"), setOf("commit", "path", "sha256"))
        val schema = objectWith(envelope.get("schema"), setOf("commit", "path", "definition", "sha256"))
        require(text(source, "commit") == sourceCommit && text(source, "path") == text(declaration, "sourcePath") && digest.matches(text(source, "sha256")))
        require(text(schema, "commit") == schemaCommit && text(schema, "sha256") == schemaSha256 &&
            text(schema, "path") == "dtos/runtime_config.yaml" && text(schema, "definition") == "RuntimeConfigResponseDTO")
        val evidence = canonicalDirectory(result.operatorEvidence)
        val top = readJson(canonicalFile(evidence.resolve("receipt.json")))
        val topKeys = setOf("schemaVersion", "outcome", "exitCode", "inputsStable", "formalBuildValidated", "formalVerifyValidated", "stages", "inputsBefore", "inputsAfter")
        objectWith(top, topKeys + if (top.has("failureStage")) setOf("failureStage") else emptySet())
        versionOne(top, "schemaVersion")
        require(truth(top, "inputsStable") && truth(top, "formalBuildValidated") && truth(top, "formalVerifyValidated")) {
            "Real formal build/verify and stable inputs are prerequisites, not the activation behavior under test."
        }
        require(integer(top, "exitCode") == result.exit.toLong() && text(top, "outcome") == text(result.body, "outcome"))
        val before = readJson(referencedFile(top.get("inputsBefore"), evidence.resolve("inputs-before.json")))
        val after = readJson(referencedFile(top.get("inputsAfter"), evidence.resolve("inputs-after.json")))
        require(before == after) { "Formal-release inputs changed during the real invocation." }
        objectWith(before, setOf("schemaVersion", "toolCommit", "toolBlobs", "files"))
        versionOne(before, "schemaVersion")
        require(text(before, "toolCommit") == text(inputs, "toolCommit"))
        val blobs = objectWith(before.get("toolBlobs"), toolPaths)
        blobs.properties().forEach { require(it.value.isString && commit.matches(it.value.stringValue())) }
        val snapshotFiles = checkNotNull(before.get("files"))
        require(snapshotFiles.isObject && snapshotFiles.size() == 13)
        val pinned = snapshotFiles.properties().map { referencedFile(it.value) }
        require(pinned.map(::identity).toSet().size == pinned.size)
        val known = (setOf(inputsFile, declarationFile, classpathFile, artifact, wrapper) + executableNames.map { pinnedFile(inputs.get(it)) }).map(::identity).toSet()
        require(pinned.map(::identity).containsAll(known)) { "Actual formal input snapshot is missing a selected input." }
        val copied = pinned.filter { identity(it) !in known }
        require(copied.size == 4 && copied.all { within(it, evidence) } && copied.map { it.fileName.toString() }.toSet() == toolPaths.map { Path.of(it).fileName.toString() }.toSet())
        toolPaths.forEach { path ->
            val bytes = Files.readAllBytes(copied.single { it.fileName == Path.of(path).fileName })
            val objectId = text(blobs, path)
            val hash = MessageDigest.getInstance(if (objectId.length == 40) "SHA-1" else "SHA-256")
            hash.update("blob ${bytes.size}\u0000".toByteArray(UTF_8))
            require(HexFormat.of().formatHex(hash.digest(bytes)) == objectId) { "Copied formal-tool bytes do not match the recorded Git blob." }
        }
        val script = copied.single { it.fileName.toString() == "config_artifact.py" }
        val stages = objectWith(top.get("stages"), setOf("formalBuild", "formalVerify", "activation"))
        for ((key, stage, cap) in listOf(Triple("formalBuild", "formal-build", 30), Triple("formalVerify", "formal-verify", 30), Triple("activation", "activation", 25))) {
            val stageDirectory = canonicalDirectory(evidence.resolve(stage))
            val receipt = readJson(referencedFile(stages.get(key), stageDirectory.resolve("receipt.json")))
            objectWith(receipt, stageReceiptKeys)
            versionOne(receipt, "schemaVersion")
            require(text(receipt, "stage") == stage && integer(receipt, "pid") > 0 && integer(receipt, "pid") != integer(transport, "pid"))
            require(!truth(receipt, "timedOut") && !truth(receipt, "forcedStop") && !truth(receipt, "processAlive")) { "$stage did not finish normally." }
            require(integer(receipt, "jobActiveProcesses") == 0L && !truth(receipt, "cleanupFailed"))
            val began = Instant.parse(text(receipt, "startedUtc"))
            val ended = Instant.parse(text(receipt, "endedUtc"))
            require(!ended.isBefore(began) && !began.isBefore(Instant.parse(text(transport, "startedUtc"))) && !ended.isAfter(Instant.parse(text(transport, "endedUtc"))))
            val actualCommand = readJson(referencedFile(receipt.get("command"), stageDirectory.resolve("command.json")))
            require(actualCommand.isObject && text(actualCommand, "stage") == stage && integer(actualCommand, "configuredTimeoutSeconds") == cap.toLong())
            val timeout = actualCommand.get("timeoutSeconds")
            require(timeout?.isNumber == true && timeout.decimalValue().signum() > 0 && timeout.decimalValue() <= cap.toBigDecimal())
            require(within(canonicalDirectory(inputPath(text(actualCommand, "cwd"))), evidence))
            val output = Files.readString(referencedFile(receipt.get("stdout"), stageDirectory.resolve("stdout.log")), UTF_8)
            Files.readString(referencedFile(receipt.get("stderr"), stageDirectory.resolve("stderr.log")), UTF_8)
            val body = if (stage == "activation") oneObjectLine(output) else oneFormalObjectLine(output)
            if (stage == "activation") {
                require(integer(receipt, "exitCode") == result.exit.toLong() && body == result.body) { "Outer result is not the actual completed activation result." }
                when (result.exit) {
                    4 -> require(objectWith(body, setOf("outcome")).let { text(it, "outcome") } == "ACTIVATION_UNAVAILABLE") {
                        "Only the independently validated missing-adapter outcome is behavioral RED; release/setup/validation failure is not."
                    }
                    0 -> {
                        objectWith(body, setOf("outcome", "operationId", "generation", "activeGeneration", "replayed"))
                        require(text(body, "outcome") == "CONFIRMED" && text(body, "operationId") == text(declaration, "operationId") &&
                            integer(body, "generation") == Math.addExact(integer(declaration, "expectedGeneration"), 1L) &&
                            integer(body, "activeGeneration") >= integer(body, "generation") && body.get("replayed")?.isBoolean == true)
                    }
                    else -> error("Activation did not reach a valid confirmed result or the validated missing-adapter seam.")
                }
                val argumentFile = referencedFile(actualCommand.get("argumentFile"))
                require(samePath(argumentFile.parent, stageDirectory))
                val argv = strings(actualCommand.get("argv"))
                require(argv.size == 2 && samePath(inputPath(argv[0]), pinnedFile(inputs.get("java"))) && argv[1].startsWith('@') && samePath(inputPath(argv[1].drop(1)), argumentFile))
                assertActivationArguments(argumentFile, classpathFile, declarationFile, evidence)
            } else {
                require(integer(receipt, "exitCode") == 0L) { "$stage failed; this is not the intended activation RED." }
                objectWith(body, setOf("artifact", "sha256", "schemaSha256", "source", "schema"))
                require(samePath(canonicalFile(inputPath(text(body, "artifact"))), artifact) && text(body, "sha256") == artifactSha256 && text(body, "schemaSha256") == schemaSha256 && body.get("source") == source && body.get("schema") == schema) {
                    "$stage stdout does not identify the declared immutable artifact and provenance."
                }
                assertFormalCommand(actualCommand, if (stage == "formal-build") "build" else "verify", inputs, declaration, artifact, script)
            }
        }
    }

    private fun assertFormalCommand(command: JsonNode, mode: String, inputs: JsonNode, declaration: JsonNode, artifact: Path, script: Path) {
        val argv = strings(command.get("argv"))
        val prefix = listOf(pinnedFile(inputs.get("uv")).toString(), "run", "--frozen", "--offline", "--no-env-file", "--no-config",
            "--no-python-downloads", "--no-managed-python", "--no-build", "--project", script.parent.toString(),
            "--python", pinnedFile(inputs.get("python")).toString(), "python", script.toString(), mode)
        val options = if (mode == "build") listOf("--config-repo", text(inputs, "configRepo"), "--config-commit", text(declaration, "sourceCommit"),
            "--config-path", text(declaration, "sourcePath"), "--schema-repo", text(inputs, "schemaRepo"), "--schema-commit", text(declaration, "schemaCommit"),
            "--output-dir", text(declaration, "artifactDirectory")) else listOf("--artifact", artifact.toString(), "--expected-sha256", text(declaration, "artifactSha256"),
            "--expected-schema-sha256", text(declaration, "schemaSha256"), "--config-repo", text(inputs, "configRepo"), "--schema-repo", text(inputs, "schemaRepo"))
        val optionPaths = if (mode == "build") setOf(1, 7, 11) else setOf(1, 7, 9)
        require(argumentsMatch(argv, prefix + options, setOf(0, 10, 12, 14) + optionPaths.map { prefix.size + it })) {
            "Actual $mode command does not bind the selected locked formal tool and declaration."
        }
    }

    private fun assertActivationArguments(argumentFile: Path, classpathFile: Path, declaration: Path, evidence: Path) {
        val arguments = Files.readString(argumentFile, UTF_8).let { raw ->
            require(raw.endsWith("\n") && '\r' !in raw)
            raw.dropLast(1).split('\n').map { line ->
                require(line.length >= 2 && line.first() == '"' && line.last() == '"')
                val value = StringBuilder()
                var index = 1
                while (index < line.lastIndex) {
                    val character = line[index++]
                    if (character == '\\') {
                        require(index < line.lastIndex && (line[index] == '\\' || line[index] == '"'))
                        value.append(line[index++])
                    } else {
                        require(character != '"' && character != '\u0000')
                        value.append(character)
                    }
                }
                value.toString()
            }
        }
        val suffix = listOf("-cp", Files.readString(classpathFile, UTF_8), "com.floating.lyrics.core.config.LocalRuntimeConfigCli",
            "activate", "--synthetic-local-only", "--declaration-file", declaration.toString())
        require(arguments.size == suffix.size + 1 && argumentsMatch(arguments.takeLast(suffix.size), suffix, setOf(6))) {
            "Actual Java argument file is not the fixed declaration-bound activation command."
        }
        val prefix = arguments.dropLast(suffix.size)
        require(prefix.single().startsWith("-Djava.io.tmpdir="))
        val temporary = canonicalDirectory(inputPath(prefix.single().substringAfter('=')))
        require(samePath(temporary, evidence.resolve("tmp")))
    }

    private fun retainDescendants(owned: MutableSet<ProcessHandle>) {
        owned.toList().forEach { handle ->
            if (handle.isAlive) handle.descendants().use { descendants -> descendants.forEach { owned.add(it) } }
        }
    }

    private fun argumentsMatch(actual: List<String>, expected: List<String>, pathIndices: Set<Int>): Boolean =
        actual.size == expected.size && expected.indices.all { index ->
            if (index in pathIndices) samePath(inputPath(actual[index]), inputPath(expected[index])) else actual[index] == expected[index]
        }

    private fun pinnedFile(node: JsonNode?): Path {
        val pin = objectWith(node, setOf("path", "sha256"))
        val path = canonicalFile(inputPath(text(pin, "path")))
        require(digest.matches(text(pin, "sha256")) && sha256(path) == text(pin, "sha256")) { "Selected file bytes do not match their explicit SHA-256 pin." }
        return path
    }

    private fun referencedFile(node: JsonNode?, expected: Path? = null): Path {
        val ref = objectWith(node, setOf("path", "bytes", "sha256"))
        val path = canonicalFile(inputPath(text(ref, "path")))
        require(expected == null || samePath(path, expected))
        require(integer(ref, "bytes") >= 0 && integer(ref, "bytes") == Files.size(path) && digest.matches(text(ref, "sha256")) && sha256(path) == text(ref, "sha256")) {
            "Retained evidence file does not match its actual byte count and SHA-256 receipt."
        }
        return path
    }

    private fun canonicalDirectory(path: Path): Path = canonical(path).also { require(Files.isDirectory(it, NOFOLLOW_LINKS)) }
    private fun canonicalFile(path: Path): Path = canonical(path).also { require(Files.isRegularFile(it, NOFOLLOW_LINKS)) }

    private fun canonical(path: Path): Path {
        require(path.isAbsolute && path.normalize() == path)
        var segment: Path? = path
        while (segment != null) {
            require(!Files.isSymbolicLink(segment)) { "Symbolic links are not canonical test inputs." }
            segment = segment.parent
        }
        require(samePath(path.toRealPath(), path)) { "An explicit canonical path is required." }
        return path
    }

    // Extended Windows spelling changes identity comparisons only; never rewrite input/evidence bytes.
    private fun inputPath(value: String): Path = Path.of(when {
        value.startsWith("\\\\?\\UNC\\") -> "\\\\" + value.drop(8)
        value.startsWith("\\\\?\\") -> value.drop(4)
        else -> value
    })
    private fun identity(path: Path): Path = inputPath(path.toString())
    private fun samePath(left: Path, right: Path): Boolean = identity(left) == identity(right)
    private fun within(path: Path, directory: Path): Boolean = identity(path).startsWith(identity(directory))

    private fun objectWith(node: JsonNode?, keys: Set<String>): JsonNode {
        require(node?.isObject == true && node.properties().map { it.key }.toSet() == keys) { "Unexpected evidence or input object fields." }
        return node
    }

    private fun text(node: JsonNode, key: String): String {
        val value = node.get(key)
        require(value?.isString == true)
        return value.stringValue()
    }

    private fun integer(node: JsonNode, key: String): Long {
        val value = node.get(key)
        require(value?.isIntegralNumber == true)
        return checkNotNull(value.toString().toLongOrNull()) { "Evidence integer is outside signed Long range." }
    }

    private fun truth(node: JsonNode, key: String): Boolean {
        val value = node.get(key)
        require(value?.isBoolean == true)
        return value.booleanValue()
    }

    private fun versionOne(node: JsonNode, key: String) = require(integer(node, key) == 1L)
    private fun strings(node: JsonNode?): List<String> {
        require(node?.isArray == true)
        return node.values().map { require(it.isString); it.stringValue() }
    }

    private fun oneFormalObjectLine(output: String): JsonNode =
        oneObjectLine(if (output.endsWith("\r\n")) output.dropLast(2) + "\n" else output)

    private fun oneObjectLine(output: String): JsonNode {
        require(output.endsWith("\n") && output.count { it == '\n' } == 1 && '\r' !in output) { "Actual stdout must be one UTF-8 JSON object plus LF." }
        val body = json.readTree(output)
        require(body.isObject)
        return body
    }

    private fun readJson(path: Path): JsonNode = json.readTree(Files.readString(path, UTF_8))
    private fun fileRef(path: Path): Map<String, Any> = linkedMapOf("path" to path.toString(), "bytes" to Files.size(path), "sha256" to sha256(path))
    private fun sha256(path: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
    private fun writeJson(path: Path, value: Any) { Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW) }

    private const val outerTimeoutSeconds = 240L
    private val digest = Regex("[0-9a-f]{64}")
    private val commit = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")
    private val executableNames = listOf("python", "uv", "git", "java")
    private val operatorKeys = setOf("formatVersion", "python", "uv", "git", "java", "toolRepo", "toolCommit", "schemaRepo", "configRepo")
    private val declarationKeys = setOf("formatVersion", "endpoint", "table", "namespace", "operationId", "expectedGeneration", "artifactDirectory", "artifactSha256", "schemaSha256", "sourceCommit", "sourcePath", "schemaCommit")
    private val stageReceiptKeys = setOf("schemaVersion", "stage", "pid", "startedUtc", "endedUtc", "exitCode", "timedOut", "forcedStop", "processAlive", "jobActiveProcesses", "cleanupFailed", "command", "stdout", "stderr")
    private val toolPaths = setOf("tools/config_artifact/config_artifact.py", "tools/config_artifact/schema_export.py", "tools/config_artifact/pyproject.toml", "tools/config_artifact/uv.lock")
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
}
