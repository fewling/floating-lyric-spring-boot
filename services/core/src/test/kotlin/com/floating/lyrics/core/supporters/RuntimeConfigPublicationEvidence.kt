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

/** Additional real publication proof; the original confirmed-release checker remains unchanged. */
internal object RuntimeConfigPublicationEvidence {
    fun assertPublished(result: RuntimeConfigFormalReleaseTestProcess.Result, artifactSha256: String,
                        schemaSha256: String, sourceCommit: String, schemaCommit: String) {
        val wrapperCommand = RuntimeConfigFormalReleaseTestProcess.assertNormalTransport(result)
        RuntimeConfigFormalReleaseTestProcess.assertFormalPrerequisites(
            result, artifactSha256, schemaSha256, sourceCommit, schemaCommit)
        require(result.exit == 0 && string(result.body, "outcome") == "CONFIRMED")
        val evidence = canonical(result.operatorEvidence, directory = true)
        val normal = read(evidence.resolve("receipt.json"))
        val snapshot = read(reference(normal.get("inputsBefore"), evidence.resolve("inputs-before.json")))
        val normalFiles = snapshot.get("files").properties().associate { it.key to it.value }
        require(normalFiles.size == 13 && "artifact" in normalFiles)
        val target = reference(normalFiles.getValue("artifact"))
        val inputs = read(reference(normalFiles.getValue("inputs")))
        val declaration = read(reference(normalFiles.getValue("declaration")))
        val envelope = read(target)
        val tool = reference(normalFiles.getValue("tools/config_artifact/config_artifact.py"))
        val selectedUv = reference(normalFiles.getValue("uv"))
        val selectedPython = reference(normalFiles.getValue("python"))
        val controllerTransport = read(result.artifacts.resolve("process-receipt.json"))
        val ownedJob = read(reference(controllerTransport.get("jobReceipt"), result.jobReceipt))
        require(long(ownedJob, "wrapperPid") == result.wrapperPid && long(ownedJob, "wrapperExitCode") == result.exit.toLong() &&
            read(reference(ownedJob.get("command"), result.artifacts.resolve("wrapper-command.json"))) == wrapperCommand)
        val publication = obj(read(evidence.resolve("publication-receipt.json")), publicationFields)
        require(long(publication, "schemaVersion") == 1L && string(publication, "outcome") == "PUBLISHED" &&
            string(publication, "qualification") == "IMMUTABLE_LOCAL_FILE_PUBLICATION_NOT_AN_ACTIVATION_ACKNOWLEDGEMENT")
        for (flag in listOf("publicationMayHaveOccurred", "missingAtAdmission", "buildValidated", "verifyValidated", "inputsStable")) {
            require(bool(publication, flag)) { "Publication did not complete its actual $flag boundary." }
        }
        require(string(publication, "linkResult") == "HARD_LINK_CREATED") {
            "The empty-directory workflow must create its own hard link, not adopt a collision target."
        }
        val before = read(reference(publication.get("inputsBefore"), evidence.resolve("publication-inputs-before.json")))
        val after = read(reference(publication.get("inputsAfter"), evidence.resolve("publication-inputs-after.json")))
        require(before == after)
        obj(before, setOf("schemaVersion", "toolCommit", "toolBlobs", "files"))
        require(long(before, "schemaVersion") == 1L && before.get("toolCommit") == snapshot.get("toolCommit") &&
            before.get("toolBlobs") == snapshot.get("toolBlobs"))
        val publicationFiles = before.get("files").let { require(it.isObject); it.properties().associate { entry -> entry.key to entry.value } }
        require(publicationFiles.size == 12 && publicationFiles == normalFiles.filterKeys { it != "artifact" }) {
            "Both publication snapshots must match all twelve normal nonartifact file references, including Git and classpath."
        }
        val candidate = reference(publication.get("candidate"))
        require(reference(publication.get("target"), target) == target && candidate != target &&
            candidate.parent.parent == target.parent && candidate.parent.fileName.toString().startsWith(".p-") &&
            candidate.fileName == target.fileName)
        canonical(candidate.parent, directory = true)
        require(Files.size(candidate) in 1L..maxArtifactBytes.toLong() && Files.isSameFile(candidate, target) &&
            bytes(candidate, maxArtifactBytes).contentEquals(bytes(target, maxArtifactBytes)) &&
            string(publication.get("candidate"), "sha256") == artifactSha256 &&
            string(publication.get("target"), "sha256") == artifactSha256) {
            "Publication must retain complete pinned candidate/target bytes and the same actual file identity."
        }
        val stages = obj(publication.get("stages"), setOf("build", "verify"))
        val common = listOf(selectedUv.toString(), "run", "--frozen", "--offline", "--no-env-file", "--no-config",
            "--no-python-downloads", "--no-managed-python", "--no-build", "--project", tool.parent.toString(),
            "--python", selectedPython.toString(), "python", tool.toString())
        val build = stage(stages.get("build"), "publication-build", evidence, result.wrapperPid, long(controllerTransport, "pid"), candidate,
            artifactSha256, schemaSha256, envelope, common + listOf("build", "--config-repo", string(inputs, "configRepo"),
                "--config-commit", sourceCommit, "--config-path", string(declaration, "sourcePath"),
                "--schema-repo", string(inputs, "schemaRepo"), "--schema-commit", schemaCommit,
                "--output-dir", candidate.parent.toString()))
        val verify = stage(stages.get("verify"), "publication-verify", evidence, result.wrapperPid, long(controllerTransport, "pid"), candidate,
            artifactSha256, schemaSha256, envelope, common + listOf("verify", "--artifact", candidate.toString(),
                "--expected-sha256", artifactSha256, "--expected-schema-sha256", schemaSha256,
                "--config-repo", string(inputs, "configRepo"), "--schema-repo", string(inputs, "schemaRepo")))
        val normalBuild = read(reference(normal.get("stages").get("formalBuild"), evidence.resolve("formal-build/receipt.json")))
        val order = listOf(instant(ownedJob, "startedUtc"), instant(publication, "startedUtc"), build.started,
            build.ended, verify.started, verify.ended, instant(publication, "candidateFsyncedUtc"),
            instant(publication, "publicationLinkCompletedUtc"), instant(publication, "endedUtc"),
            instant(normalBuild, "startedUtc"), instant(normalBuild, "endedUtc"), instant(ownedJob, "endedUtc"))
        require(order.zipWithNext().all { (earlier, later) -> !later.isBefore(earlier) }) {
            "Actual publication build/verify, fsync, hard link and completion must precede the normal formal build."
        }
    }

    private data class Stage(val started: Instant, val ended: Instant)

    private fun stage(ref: JsonNode, name: String, evidence: Path, wrapperPid: Long, controllerPid: Long, candidate: Path,
                      artifactSha256: String, schemaSha256: String, envelope: JsonNode, argv: List<String>): Stage {
        val directory = canonical(evidence.resolve(name), directory = true)
        val receipt = obj(read(reference(ref, directory.resolve("receipt.json"))), stageFields)
        require(long(receipt, "schemaVersion") == 1L && string(receipt, "stage") == name &&
            long(receipt, "pid") > 0 && long(receipt, "pid") != wrapperPid && long(receipt, "pid") != controllerPid &&
            long(receipt, "exitCode") == 0L &&
            long(receipt, "jobActiveProcesses") == 0L)
        for (flag in listOf("timedOut", "forcedStop", "processAlive", "cleanupFailed")) require(!bool(receipt, flag)) {
            "Actual $name did not finish normally: $flag."
        }
        val command = obj(read(reference(receipt.get("command"), directory.resolve("command.json"))),
            setOf("schemaVersion", "stage", "argv", "cwd", "configuredTimeoutSeconds", "timeoutSeconds"))
        require(long(command, "schemaVersion") == 1L && string(command, "stage") == name &&
            canonical(Path.of(ordinary(string(command, "cwd"))), directory = true) == evidence &&
            long(command, "configuredTimeoutSeconds") == 30L && arguments(command.get("argv")) == argv.map(::ordinary))
        val timeout = command.get("timeoutSeconds")
        require(timeout.isNumber && timeout.decimalValue().signum() > 0 && timeout.decimalValue() <= 30.toBigDecimal())
        val stdout = text(reference(receipt.get("stdout"), directory.resolve("stdout.log")))
        reference(receipt.get("stderr"), directory.resolve("stderr.log"))
        val normalized = if (stdout.endsWith("\r\n")) stdout.dropLast(2) + "\n" else stdout
        require(normalized.endsWith('\n') && normalized.count { it == '\n' } == 1 && '\r' !in normalized)
        val output = obj(json.readTree(normalized), setOf("artifact", "sha256", "schemaSha256", "source", "schema"))
        require(canonical(Path.of(ordinary(string(output, "artifact")))) == candidate &&
            string(output, "sha256") == artifactSha256 && string(output, "schemaSha256") == schemaSha256 &&
            output.get("source") == envelope.get("source") && output.get("schema") == envelope.get("schema")) {
            "Actual $name output does not bind the private candidate and declared provenance."
        }
        return Stage(instant(receipt, "startedUtc"), instant(receipt, "endedUtc"))
    }

    private fun reference(node: JsonNode, expected: Path? = null): Path {
        obj(node, setOf("path", "bytes", "sha256"))
        val file = canonical(Path.of(ordinary(string(node, "path"))))
        require((expected == null || file == expected) && long(node, "bytes") == Files.size(file) &&
            digest.matches(string(node, "sha256")) && sha(file) == string(node, "sha256")) {
            "Publication evidence must match the actual retained path, byte count and SHA-256."
        }
        return file
    }

    private fun canonical(path: Path, directory: Boolean = false): Path {
        require(path.isAbsolute && path.normalize() == path)
        var part: Path? = path
        while (part != null) { require(!Files.isSymbolicLink(part)); part = part.parent }
        require((if (directory) Files.isDirectory(path, NOFOLLOW_LINKS) else Files.isRegularFile(path, NOFOLLOW_LINKS)) && path.toRealPath() == path)
        return path
    }

    private fun ordinary(value: String): String = when {
        value.startsWith("\\\\?\\UNC\\") -> "\\\\" + value.drop(8)
        value.startsWith("\\\\?\\") -> value.drop(4)
        else -> value
    }
    private fun obj(node: JsonNode, fields: Set<String>): JsonNode {
        require(node.isObject && node.properties().map { it.key }.toSet() == fields); return node
    }
    private fun arguments(node: JsonNode): List<String> {
        require(node.isArray); return node.values().map { require(it.isString); ordinary(it.stringValue()) }
    }
    private fun string(node: JsonNode, key: String): String = node.get(key).let { require(it.isString); it.stringValue() }
    private fun long(node: JsonNode, key: String): Long = node.get(key).let { require(it.isIntegralNumber); it.decimalValue().longValueExact() }
    private fun bool(node: JsonNode, key: String): Boolean = node.get(key).let { require(it.isBoolean); it.booleanValue() }
    private fun instant(node: JsonNode, key: String): Instant = Instant.parse(string(node, key))
    private fun bytes(file: Path, limit: Int): ByteArray = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        .also { require(it.size <= limit) }
    private fun text(file: Path): String = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes(file, maxArtifactBytes))).toString()
    private fun read(file: Path): JsonNode = json.readTree(text(canonical(file)))
    private fun sha(file: Path): String = Files.newInputStream(file, NOFOLLOW_LINKS).use { stream ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) { val count = stream.read(buffer); if (count < 0) break; hash.update(buffer, 0, count) }
        HexFormat.of().formatHex(hash.digest())
    }
    private const val maxArtifactBytes = 1_048_576
    private val digest = Regex("[0-9a-f]{64}")
    private val publicationFields = setOf("schemaVersion", "outcome", "publicationMayHaveOccurred", "startedUtc", "endedUtc",
        "missingAtAdmission", "candidate", "target", "candidateFsyncedUtc", "publicationLinkCompletedUtc", "linkResult",
        "buildValidated", "verifyValidated", "inputsStable", "stages", "inputsBefore", "inputsAfter", "qualification")
    private val stageFields = setOf("schemaVersion", "stage", "pid", "startedUtc", "endedUtc", "exitCode", "timedOut",
        "forcedStop", "processAlive", "jobActiveProcesses", "cleanupFailed", "command", "stdout", "stderr")
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
}
