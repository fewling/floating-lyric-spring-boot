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
        val controllerExit: Int,
        val wrapperPid: Long,
        val jobReceipt: Path,
    )

    fun release(directory: Path, declarationFile: Path): Result {
        val admitted = Instant.now()
        val admissionNanos = System.nanoTime()
        val deadlineNanos = admissionNanos + SECONDS.toNanos(outerTimeoutSeconds)
        fun remainingNanos(): Long = deadlineNanos - System.nanoTime()
        val scratch = canonicalDirectory(inputPath(checkNotNull(System.getenv("TMPDIR")) {
            "Root must select explicit owned scratch; there is no default temporary directory."
        }))
        val parent = canonicalDirectory(directory)
        require(!samePath(parent, scratch) && within(parent, scratch)) { "Release evidence must use the explicit owned scratch." }
        val run = Files.createDirectory(parent.resolve("p")).toRealPath()
        val operatorEvidence = run.resolve("e")
        val jobEvidence = Files.createDirectory(run.resolve("j")).toRealPath()
        val temporary = Files.createDirectory(run.resolve("t")).toRealPath()
        val stdoutFile = Files.createFile(run.resolve("stdout.log"))
        val stderrFile = Files.createFile(run.resolve("stderr.log"))
        val controllerStdout = Files.createFile(run.resolve("controller.stdout.log"))
        val controllerStderr = Files.createFile(run.resolve("controller.stderr.log"))
        val commandFile = run.resolve("process-command.json")
        val wrapperCommandFile = run.resolve("wrapper-command.json")
        val receiptFile = run.resolve("process-receipt.json")
        val observed = linkedSetOf<ProcessHandle>()
        val observations = linkedMapOf<ProcessHandle, HandleObservation>()
        var started: Instant? = null
        var process: Process? = null
        var timedOut = false
        var forced = false
        var setupComplete = false
        var failureType: String? = null
        var cleanupFailure: Throwable? = null
        val rootActions = mutableListOf<Map<String, Any?>>()
        try {
            val manifest = canonicalFile(inputPath(checkNotNull(System.getProperty("local.config.release.inputs")) {
                "Root must supply local.config.release.inputs; the formal workflow must not skip missing inputs."
            }))
            val outer = objectWith(readJson(manifest), setOf("formatVersion", "wrapper", "operatorInputs"))
            versionOne(outer, "formatVersion")
            val wrapper = pinnedFile(outer.get("wrapper"))
            val controller = canonicalFile(wrapper.parent.resolve("local-runtime-config-test-transport.py"))
            require(sha256(controller) == privateControllerSha256) { "Private TEST controller bytes differ from the source pin." }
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
            val wrapperArgv = listOf(python.toString(), "-I", "-X", "utf8", wrapper.toString(), "release-synthetic",
                "--synthetic-local-only", "--inputs-file", inputsFile.toString(),
                "--declaration-file", declaration.toString(), "--evidence-directory", operatorEvidence.toString())
            val controllerArgv = listOf(python.toString(), "-I", "-X", "utf8", controller.toString(),
                "--command-file", wrapperCommandFile.toString(), "--evidence-directory", jobEvidence.toString())
            val builder = ProcessBuilder(controllerArgv).directory(run.toFile())
                .redirectOutput(controllerStdout.toFile()).redirectError(controllerStderr.toFile())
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
            val remainingAtCommand = remainingNanos()
            if (remainingAtCommand <= 0) timedOut = true
            check(!timedOut) { "The original transport admission budget expired during setup." }
            writeJson(wrapperCommandFile, linkedMapOf(
                "schemaVersion" to 1, "role" to "WRAPPER_COMMAND_FOR_PRIVATE_TEST_JOB", "argv" to wrapperArgv,
                "cwd" to run.toString(), "configuredTimeoutSeconds" to outerTimeoutSeconds,
                "admittedUtc" to admitted.toString(), "deadlineUtc" to admitted.plusSeconds(outerTimeoutSeconds).toString(),
                "remainingBudgetNanos" to remainingAtCommand, "environmentKeys" to environment.keys.sorted(),
                "wrapper" to fileRef(wrapper), "python" to fileRef(python), "controller" to fileRef(controller),
                "inputsFile" to fileRef(inputsFile), "classpathFile" to fileRef(classpathFile), "declarationFile" to fileRef(declaration),
                "temporaryDirectory" to temporary.toString(), "operatorEvidence" to operatorEvidence.toString(),
                "stdout" to stdoutFile.toString(), "stderr" to stderrFile.toString(),
            ))
            writeJson(commandFile, linkedMapOf(
                "schemaVersion" to 2, "role" to "JAVA_TO_PRIVATE_TEST_CONTROLLER", "argv" to controllerArgv,
                "cwd" to run.toString(), "configuredTimeoutSeconds" to outerTimeoutSeconds,
                "admittedUtc" to admitted.toString(), "deadlineUtc" to admitted.plusSeconds(outerTimeoutSeconds).toString(),
                "admissionMonotonicNanos" to admissionNanos, "deadlineMonotonicNanos" to deadlineNanos,
                "environmentKeys" to environment.keys.sorted(), "testManifest" to fileRef(manifest),
                "controller" to fileRef(controller), "python" to fileRef(python), "wrapperCommand" to fileRef(wrapperCommandFile),
            ))
            if (remainingNanos() <= 0) timedOut = true
            check(!timedOut) { "Original transport budget expired before controller creation." }
            started = Instant.now()
            val child = builder.start()
            process = child
            observed.add(child.toHandle())
            setupComplete = true
            child.outputStream.close()
            while (true) {
                retainDescendants(observed, observations, "CONTROLLER_RUNNING")
                val remaining = remainingNanos()
                if (remaining <= 0) { timedOut = true; break }
                if (child.waitFor(minOf(100L, maxOf(1L, remaining / 1_000_000L)), MILLISECONDS)) {
                    timedOut = remainingNanos() <= 0
                    rootActions.add(linkedMapOf("kind" to "EXACT_CONTROLLER_EXIT_OBSERVED", "pid" to child.pid(),
                        "utc" to Instant.now().toString(), "monotonicNanos" to System.nanoTime(), "exitCode" to child.exitValue()))
                    break
                }
            }
        } catch (failure: Throwable) {
            failureType = failure.javaClass.name
            throw failure
        } finally {
            try {
                val child = process
                // Never use a sampled ProcessHandle/PID as control authority. ProcessImpl retains this exact native handle.
                if (child?.isAlive == true) {
                    forced = true
                    rootActions.add(linkedMapOf("kind" to "EXACT_CONTROLLER_FORCE_ATTEMPT", "pid" to child.pid(),
                        "utc" to Instant.now().toString(), "monotonicNanos" to System.nanoTime(), "authority" to "ORIGINAL_PROCESS_OBJECT"))
                    child.destroyForcibly()
                    check(child.waitFor(5, SECONDS)) { "Exact controller Process cleanup remains unconfirmed." }
                    rootActions.add(linkedMapOf("kind" to "EXACT_CONTROLLER_EXIT_AFTER_FORCE", "pid" to child.pid(),
                        "utc" to Instant.now().toString(), "monotonicNanos" to System.nanoTime(), "exitCode" to child.exitValue()))
                }
            } catch (failure: Throwable) {
                cleanupFailure = failure
            } finally {
                try { retainDescendants(observed, observations, "CONTROLLER_FINAL_OBSERVATION") }
                catch (failure: Throwable) { if (cleanupFailure == null) cleanupFailure = failure }
                val child = process
                timedOut = timedOut || remainingNanos() <= 0
                val receipt = linkedMapOf<String, Any?>(
                    "schemaVersion" to 2, "role" to "JAVA_PRIVATE_TEST_CONTROLLER_PROCESS",
                    "attemptedUtc" to admitted.toString(), "admittedUtc" to admitted.toString(),
                    "startedUtc" to started?.toString(), "endedUtc" to Instant.now().toString(),
                    "deadlineUtc" to admitted.plusSeconds(outerTimeoutSeconds).toString(),
                    "admissionMonotonicNanos" to admissionNanos, "deadlineMonotonicNanos" to deadlineNanos,
                    "endedMonotonicNanos" to System.nanoTime(), "configuredTimeoutSeconds" to outerTimeoutSeconds,
                    "endedMonotonicNanosScope" to "CONTROLLER_CLEANUP_RECEIPT_ASSEMBLY_ONLY_NOT_RELEASE_ACCEPTANCE",
                    "setupComplete" to setupComplete, "pid" to child?.pid(),
                    "exitCode" to child?.takeUnless { it.isAlive }?.exitValue(),
                    "timedOut" to timedOut, "forcedStop" to forced, "processAlive" to (child?.isAlive ?: false),
                    "sampledProcessHandleControl" to false, "processControlAuthority" to "ORIGINAL_CONTROLLER_PROCESS_OBJECT_ONLY",
                    "observedProcesses" to observations.values.map { it.last },
                    "observationalInventory" to observations.values.map { it.evidence() }, "rootActions" to rootActions,
                    "observationalInventoryIsNotJobMembershipOrTerminationAuthority" to true,
                    "stdout" to fileRef(controllerStdout), "stderr" to fileRef(controllerStderr),
                    "wrapperStdout" to fileRef(stdoutFile), "wrapperStderr" to fileRef(stderrFile),
                    "failureType" to failureType, "cleanupFailureType" to cleanupFailure?.javaClass?.name,
                )
                if (Files.exists(commandFile, NOFOLLOW_LINKS)) receipt["command"] = fileRef(commandFile)
                if (Files.exists(jobEvidence.resolve("job-receipt.json"), NOFOLLOW_LINKS)) receipt["jobReceipt"] = fileRef(jobEvidence.resolve("job-receipt.json"))
                writeJson(receiptFile, receipt)
            }
        }
        check(setupComplete && !timedOut && !forced && process?.isAlive == false && cleanupFailure == null) {
            "Private-controller setup, deadline or cleanup failure is not behavioral RED; retained evidence: $run"
        }
        val jobReceipt = canonicalFile(jobEvidence.resolve("job-receipt.json"))
        val job = readJson(jobReceipt)
        require(text(job, "outcome") == "NORMAL" && integer(job, "wrapperExitCode") in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
        val output = Files.readString(stdoutFile, UTF_8)
        val error = Files.readString(stderrFile, UTF_8)
        val result = Result(integer(job, "wrapperExitCode").toInt(), oneObjectLine(output), output, error, run, operatorEvidence,
            checkNotNull(process).exitValue(), integer(job, "wrapperPid"), jobReceipt)
        assertNormalTransport(result)
        // Receipt hashing/writing and all Result/evidence validation consume the original admission budget too.
        // The earlier cleanup receipt deliberately does not claim to timestamp this later return boundary.
        val returnGuardNanos = System.nanoTime()
        if (deadlineNanos - returnGuardNanos <= 0) {
            writeJson(run.resolve("post-validation-expiry.json"), linkedMapOf(
                "schemaVersion" to 1, "role" to "JAVA_PRIVATE_TEST_POST_VALIDATION_EXPIRY", "outcome" to "FAILED",
                "reason" to "ORIGINAL_ADMITTED_BUDGET_EXPIRED_AFTER_FINAL_VALIDATION",
                "admittedUtc" to admitted.toString(), "deadlineUtc" to admitted.plusSeconds(outerTimeoutSeconds).toString(),
                "configuredTimeoutSeconds" to outerTimeoutSeconds, "admissionMonotonicNanos" to admissionNanos,
                "deadlineMonotonicNanos" to deadlineNanos, "observedMonotonicNanos" to returnGuardNanos,
                "observedUtc" to Instant.now().toString(), "processReceipt" to fileRef(receiptFile), "jobReceipt" to fileRef(jobReceipt),
                "validatedControllerJobCompletedNormally" to true, "earlierCleanupReceiptRewritten" to false,
                "extraExecutionAllowanceGranted" to false,
            ))
            error("Original transport budget expired after final validation; retained expiry evidence: $run")
        }
        return result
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
        val command = assertNormalTransport(result)
        val ownedJob = readJson(referencedFile(transport.get("jobReceipt"), result.jobReceipt))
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
        // The separately typed Java controller command binds the unchanged formal TEST manifest.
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
            require(text(receipt, "stage") == stage && integer(receipt, "pid") > 0 && integer(receipt, "pid") != integer(transport, "pid") && integer(receipt, "pid") != result.wrapperPid)
            require(!truth(receipt, "timedOut") && !truth(receipt, "forcedStop") && !truth(receipt, "processAlive")) { "$stage did not finish normally." }
            require(integer(receipt, "jobActiveProcesses") == 0L && !truth(receipt, "cleanupFailed"))
            val began = Instant.parse(text(receipt, "startedUtc"))
            val ended = Instant.parse(text(receipt, "endedUtc"))
            require(!ended.isBefore(began) && !began.isBefore(Instant.parse(text(ownedJob, "startedUtc"))) && !ended.isAfter(Instant.parse(text(ownedJob, "endedUtc"))))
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

    private class HandleObservation(val first: Map<String, Any?>, val capturedFromPid: Long?) {
        var last = first
        private val transitions = mutableListOf(first)
        fun update(sample: Map<String, Any?>) {
            if (listOf("phase", "processAlive", "startInstant", "failureType").any { last[it] != sample[it] }) transitions.add(sample)
            last = sample
        }
        fun evidence(): Map<String, Any?> = linkedMapOf("first" to first, "last" to last, "transitions" to transitions,
            "capturedFromPid" to capturedFromPid, "captureIsObservationalNotOwnershipAuthority" to true)
    }

    private fun observeHandle(handle: ProcessHandle, phase: String): Map<String, Any?> {
        var alive: Boolean? = null
        var start: String? = null
        var failureType: String? = null
        try {
            alive = handle.isAlive
            start = handle.info().startInstant().orElse(null)?.toString()
        } catch (failure: Throwable) { failureType = failure.javaClass.name }
        return linkedMapOf("pid" to handle.pid(), "observedUtc" to Instant.now().toString(), "monotonicNanos" to System.nanoTime(),
            "phase" to phase, "processAlive" to alive, "startInstant" to start, "failureType" to failureType,
            "observationalOnly" to true, "terminationAuthority" to "NONE",
            "identityQualification" to "JDK_OPTIONAL_SNAPSHOT_NOT_AN_OWNED_NATIVE_HANDLE")
    }

    private fun retainDescendants(observed: MutableSet<ProcessHandle>, evidence: MutableMap<ProcessHandle, HandleObservation>, phase: String) {
        fun capture(handle: ProcessHandle, parent: Long?): Map<String, Any?> {
            val sample = observeHandle(handle, phase)
            val previous = evidence[handle]
            if (previous == null) evidence[handle] = HandleObservation(sample, parent) else previous.update(sample)
            check(sample["failureType"] == null) { "Observational process query failed; it never grants termination authority." }
            return sample
        }
        observed.toList().forEach { handle ->
            val sample = capture(handle, null)
            if (sample["processAlive"] == true) handle.descendants().use { descendants ->
                descendants.forEach { child -> observed.add(child); capture(child, handle.pid()) }
            }
        }
    }

    /** Validates separately typed Java-controller and actual-wrapper evidence, including the authoritative outer Job. */
    fun assertNormalTransport(result: Result): JsonNode {
        require(!Files.exists(result.artifacts.resolve("post-validation-expiry.json"), NOFOLLOW_LINKS)) {
            "A retained post-validation expiry cannot be treated as normal release acceptance."
        }
        val transport = readJson(canonicalFile(result.artifacts.resolve("process-receipt.json")))
        require(integer(transport, "schemaVersion") == 2L && text(transport, "role") == "JAVA_PRIVATE_TEST_CONTROLLER_PROCESS")
        require(truth(transport, "setupComplete") && !truth(transport, "timedOut") && !truth(transport, "forcedStop") && !truth(transport, "processAlive"))
        require(integer(transport, "pid") > 0 && integer(transport, "exitCode") == result.controllerExit.toLong() && result.controllerExit == 0)
        require(transport.get("failureType")?.isNull == true && transport.get("cleanupFailureType")?.isNull == true)
        require(!truth(transport, "sampledProcessHandleControl") && text(transport, "processControlAuthority") == "ORIGINAL_CONTROLLER_PROCESS_OBJECT_ONLY")
        require(truth(transport, "observationalInventoryIsNotJobMembershipOrTerminationAuthority"))
        val observations = checkNotNull(transport.get("observedProcesses"))
        require(observations.isArray && observations.size() > 0)
        observations.values().forEach { require(integer(it, "pid") > 0 && truth(it, "observationalOnly") && text(it, "terminationAuthority") == "NONE") }
        val command = readJson(referencedFile(transport.get("command"), result.artifacts.resolve("process-command.json")))
        require(integer(command, "schemaVersion") == 2L && text(command, "role") == "JAVA_TO_PRIVATE_TEST_CONTROLLER")
        require(integer(command, "configuredTimeoutSeconds") == outerTimeoutSeconds && samePath(inputPath(text(command, "cwd")), result.artifacts))
        val admitted = Instant.parse(text(command, "admittedUtc"))
        val deadline = Instant.parse(text(command, "deadlineUtc"))
        require(deadline == admitted.plusSeconds(outerTimeoutSeconds) && text(transport, "admittedUtc") == text(command, "admittedUtc") &&
            text(transport, "deadlineUtc") == text(command, "deadlineUtc"))
        require(integer(command, "deadlineMonotonicNanos") - integer(command, "admissionMonotonicNanos") == SECONDS.toNanos(outerTimeoutSeconds))
        require(text(transport, "endedMonotonicNanosScope") == "CONTROLLER_CLEANUP_RECEIPT_ASSEMBLY_ONLY_NOT_RELEASE_ACCEPTANCE")
        val cleanupAssemblyElapsedNanos = integer(transport, "endedMonotonicNanos") - integer(command, "admissionMonotonicNanos")
        require(cleanupAssemblyElapsedNanos >= 0 && cleanupAssemblyElapsedNanos < SECONDS.toNanos(outerTimeoutSeconds))
        val manifest = canonicalFile(inputPath(checkNotNull(System.getProperty("local.config.release.inputs"))))
        require(samePath(referencedFile(command.get("testManifest")), manifest))
        val wrapperCommandFile = referencedFile(command.get("wrapperCommand"), result.artifacts.resolve("wrapper-command.json"))
        val wrapperCommand = readJson(wrapperCommandFile)
        require(text(wrapperCommand, "role") == "WRAPPER_COMMAND_FOR_PRIVATE_TEST_JOB" && integer(wrapperCommand, "schemaVersion") == 1L)
        require(integer(wrapperCommand, "configuredTimeoutSeconds") == outerTimeoutSeconds &&
            text(wrapperCommand, "admittedUtc") == text(command, "admittedUtc") && text(wrapperCommand, "deadlineUtc") == text(command, "deadlineUtc") &&
            strings(wrapperCommand.get("environmentKeys")) == strings(command.get("environmentKeys")))
        val controller = referencedFile(command.get("controller"))
        require(controller.fileName.toString() == "local-runtime-config-test-transport.py" && sha256(controller) == privateControllerSha256)
        require(samePath(controller, referencedFile(wrapperCommand.get("controller"))))
        val python = referencedFile(command.get("python"))
        require(samePath(python, referencedFile(wrapperCommand.get("python"))))
        val jobDirectory = canonicalDirectory(result.artifacts.resolve("j"))
        require(argumentsMatch(strings(command.get("argv")), listOf(python.toString(), "-I", "-X", "utf8", controller.toString(),
            "--command-file", wrapperCommandFile.toString(), "--evidence-directory", jobDirectory.toString()), setOf(0, 4, 6, 8)))
        val jobReceiptFile = referencedFile(transport.get("jobReceipt"), jobDirectory.resolve("job-receipt.json"))
        require(samePath(jobReceiptFile, result.jobReceipt))
        val job = readJson(jobReceiptFile)
        versionOne(job, "schemaVersion")
        require(text(job, "role") == "PRIVATE_TEST_OUTER_JOB" && text(job, "controller") == "R5_PRIVATE_CONFIG_TEST_JOB_TRANSPORT_V1" && text(job, "outcome") == "NORMAL")
        require(integer(job, "controllerPid") == integer(transport, "pid") && integer(job, "wrapperPid") == result.wrapperPid && result.wrapperPid != integer(transport, "pid"))
        require(integer(job, "wrapperExitCode") == result.exit.toLong() && integer(job, "wrapperProcessCreationFiletime100ns") > 0)
        require(truth(job, "creationTimeJobListRequested") && truth(job, "jobMembershipVerified") && truth(job, "resumeAttempted") && integer(job, "resumeApiReturn") == 1L)
        require(!truth(job, "timedOut") && !truth(job, "forcedStop") && !truth(job, "cleanupFailed") && !truth(job, "processAlive") && integer(job, "jobActiveProcesses") == 0L)
        require(truth(job, "jobHandleClosed") && truth(job, "processHandleClosed") && truth(job, "threadHandleClosed") &&
            !truth(job, "targetPidAdoptionOrSignal") && !truth(job, "sampledPidDestruction") && job.get("failureType")?.isNull == true)
        require(samePath(referencedFile(job.get("command")), wrapperCommandFile) && strings(job.get("wrapperArgv")) == strings(wrapperCommand.get("argv")))
        require(text(job, "admittedUtc") == text(command, "admittedUtc") && text(job, "deadlineUtc") == text(command, "deadlineUtc"))
        require(integer(job, "receivedRemainingBudgetNanos") == integer(wrapperCommand, "remainingBudgetNanos") &&
            integer(job, "receivedRemainingBudgetNanos") in 1L..SECONDS.toNanos(outerTimeoutSeconds))
        val began = Instant.parse(text(job, "startedUtc")); val ended = Instant.parse(text(job, "endedUtc"))
        require(!began.isBefore(Instant.parse(text(transport, "startedUtc"))) && !ended.isBefore(began) && !ended.isAfter(deadline) &&
            !ended.isAfter(Instant.parse(text(transport, "endedUtc"))))
        val nativeCommand = readJson(referencedFile(job.get("actualCreateCommand"), jobDirectory.resolve("command.json")))
        objectWith(nativeCommand, setOf("schemaVersion", "role", "sourceCommand", "argv", "cwd", "environmentKeys", "controller",
            "creationFlags", "jobAttribute", "handleAttribute", "inheritedHandles", "jobHandleInherited"))
        versionOne(nativeCommand, "schemaVersion")
        require(text(nativeCommand, "role") == "ACTUAL_CREATE_PROCESS_COMMAND" && strings(nativeCommand.get("argv")) == strings(wrapperCommand.get("argv")) &&
            samePath(referencedFile(nativeCommand.get("sourceCommand")), wrapperCommandFile) && !truth(nativeCommand, "jobHandleInherited") &&
            integer(nativeCommand, "jobAttribute") == 0x0002000DL && integer(nativeCommand, "handleAttribute") == 0x00020002L &&
            integer(nativeCommand, "creationFlags") == 0x08080404L)
        require(samePath(inputPath(text(nativeCommand, "cwd")), result.artifacts) &&
            strings(nativeCommand.get("environmentKeys")) == strings(wrapperCommand.get("environmentKeys")) &&
            samePath(referencedFile(nativeCommand.get("controller")), controller) &&
            strings(nativeCommand.get("inheritedHandles")) == listOf("NUL_STDIN", "WRAPPER_STDOUT", "WRAPPER_STDERR"))
        val eventFile = referencedFile(job.get("events"), jobDirectory.resolve("events.jsonl"))
        val eventBytes = Files.readString(eventFile, UTF_8)
        require(eventBytes.endsWith("\n") && '\r' !in eventBytes) { "Complete native event JSONL must retain exact LF framing." }
        val eventLines = eventBytes.dropLast(1).split('\n')
        require(eventLines.none { it.isBlank() }) { "Blank/partial native events cannot be discarded." }
        val events = eventLines.map { json.readTree(it) }
        val kinds = events.map { text(it, "kind") }
        val normalPayloads = linkedMapOf(
            "OUTER_JOB_CREATED" to setOf("killOnClose", "inheritable"),
            "CREATE_PROCESS_INTENT" to setOf("suspended", "jobAssignedAtCreation", "inheritedHandleCount"),
            "SUSPENDED_WRAPPER_CONTAINED" to setOf("pid", "creationFiletime100ns"),
            "WRAPPER_RESUME_COMPLETED" to setOf("pid", "previousSuspendCount"),
            "WRAPPER_EXIT_OBSERVED" to setOf("pid", "exitCode"),
            "OUTER_JOB_NORMALLY_DRAINED" to setOf("activeProcesses"),
            "HANDLES_CLOSED" to setOf("jobHandleClosed", "processHandleClosed", "threadHandleClosed", "cleanupFailed"),
        )
        require(kinds == normalPayloads.keys.toList()) { "Every typed normal native event is required exactly once, in order; extras are not normal." }
        events.zip(normalPayloads.values).forEach { (event, payload) ->
            objectWith(event, setOf("kind", "utc", "monotonicNanos") + payload)
        }
        val eventUtc = events.map { event ->
            val value = text(event, "utc")
            require(value.endsWith("Z") || value.endsWith("+00:00")) { "Native events require explicit UTC." }
            Instant.parse(value)
        }
        val eventNanos = events.map { integer(it, "monotonicNanos") }
        require(eventUtc.all { !it.isBefore(began) && !it.isAfter(ended) } &&
            eventUtc.zipWithNext().all { (before, after) -> !after.isBefore(before) })
        require(eventNanos.all { it > 0 } && eventNanos.zipWithNext().all { (before, after) -> after > before } &&
            eventNanos.last() - eventNanos.first() <= integer(job, "receivedRemainingBudgetNanos")) {
            "All controller event clocks must be present, typed, ordered and within the recorded controller budget."
        }
        val createdEvent = events[0]
        require(truth(createdEvent, "killOnClose") && !truth(createdEvent, "inheritable") &&
            truth(job, "creationTimeJobListRequested") && !truth(nativeCommand, "jobHandleInherited"))
        val intentEvent = events[1]
        require(truth(intentEvent, "suspended") && truth(intentEvent, "jobAssignedAtCreation") &&
            integer(intentEvent, "inheritedHandleCount") == strings(nativeCommand.get("inheritedHandles")).size.toLong())
        val contained = events[2]
        require(integer(contained, "pid") == result.wrapperPid && integer(contained, "creationFiletime100ns") == integer(job, "wrapperProcessCreationFiletime100ns"))
        val resumedEvent = events[3]
        require(integer(resumedEvent, "pid") == result.wrapperPid && integer(resumedEvent, "previousSuspendCount") == 1L &&
            integer(resumedEvent, "previousSuspendCount") == integer(job, "resumeApiReturn"))
        val exitEvent = events[4]
        require(integer(exitEvent, "pid") == result.wrapperPid && integer(exitEvent, "exitCode") == result.exit.toLong() &&
            integer(exitEvent, "exitCode") == integer(job, "wrapperExitCode"))
        require(integer(events[5], "activeProcesses") == 0L && integer(events[5], "activeProcesses") == integer(job, "jobActiveProcesses"))
        val closedEvent = events[6]
        for (field in listOf("jobHandleClosed", "processHandleClosed", "threadHandleClosed")) require(truth(closedEvent, field) && truth(closedEvent, field) == truth(job, field))
        require(!truth(closedEvent, "cleanupFailed") && truth(closedEvent, "cleanupFailed") == truth(job, "cleanupFailed"))
        require(Files.readString(referencedFile(job.get("stdout"), result.artifacts.resolve("stdout.log")), UTF_8) == result.stdout &&
            Files.readString(referencedFile(job.get("stderr"), result.artifacts.resolve("stderr.log")), UTF_8) == result.stderr && oneObjectLine(result.stdout) == result.body)
        require(samePath(referencedFile(transport.get("wrapperStdout")), result.artifacts.resolve("stdout.log")) &&
            samePath(referencedFile(transport.get("wrapperStderr")), result.artifacts.resolve("stderr.log")))
        val controllerOutput = oneFormalObjectLine(Files.readString(referencedFile(transport.get("stdout"), result.artifacts.resolve("controller.stdout.log")), UTF_8))
        require(text(controllerOutput, "role") == "PRIVATE_TEST_JOB_CONTROLLER_RESULT" && text(controllerOutput, "outcome") == "NORMAL" &&
            integer(controllerOutput, "wrapperExitCode") == result.exit.toLong() && samePath(referencedFile(controllerOutput.get("jobReceipt")), jobReceiptFile))
        require(Files.readString(referencedFile(transport.get("stderr"), result.artifacts.resolve("controller.stderr.log")), UTF_8).isEmpty())
        return wrapperCommand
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

    private const val privateControllerSha256 = "608bbe549ccc6520b51ac856f19345b5523f0fafc23d223a956fea05ff252046"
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
