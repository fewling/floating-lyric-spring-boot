package com.floating.lyrics.core.supporters

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Actual child CLI only. Credentials cross the selected environment, never argv or evidence values. */
internal object AfdianDurableHintCliProcess {
    data class Credentials(val endpoint: URI, val creator: String, val token: String)
    data class Result(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String, val artifacts: Path)

    fun recover(directory: Path, label: String, endpoint: URI, namespace: String, eventId: String): Result =
        invoke(directory, label, endpoint, namespace, "recover-synthetic", listOf(
            "--platform", "afdian", "--event-id-base64", encoded(eventId), "--writer-epoch", "1"))

    fun discover(directory: Path, label: String, endpoint: URI, namespace: String, cursor: String?): Result =
        invoke(directory, label, endpoint, namespace, "discover-pending", listOf(
            "--platform", "afdian", "--max-evaluated-items", "1") + cursorArguments(cursor))

    fun inspect(directory: Path, label: String, endpoint: URI, namespace: String, eventId: String): Result =
        invoke(directory, label, endpoint, namespace, "inspect-afdian-verification", listOf(
            "--platform", "afdian", "--event-id-base64", encoded(eventId)))

    fun replay(directory: Path, label: String, endpoint: URI, namespace: String, eventId: String,
        expectedVerificationRevision: Long, requestId: String): Result =
        invoke(directory, label, endpoint, namespace, "replay-afdian-verification-synthetic", listOf(
            "--platform", "afdian", "--event-id-base64", encoded(eventId),
            "--expected-verification-revision", expectedVerificationRevision.toString(), "--replay-request-id", requestId))

    fun process(directory: Path, label: String, endpoint: URI, namespace: String, cursor: String?, credentials: Credentials?): Result =
        invoke(directory, label, endpoint, namespace, "process-afdian-pending-synthetic", listOf(
            "--writer-epoch", "1", "--max-evaluated-items", "1") + cursorArguments(cursor), credentials)

    private fun invoke(directory: Path, label: String, endpoint: URI, namespace: String, operation: String,
        extra: List<String>, credentials: Credentials? = null): Result {
        val run = Files.createDirectory(directory.resolve(label))
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit owned scratch." })
        require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
        val temporary = Files.createTempDirectory(scratch, "afdian-hint-cli-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Use the actual root-wired operator classpath, not a substituted CLI."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", operation,
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", SupporterStoreHttpTestSupport.inboxTable,
            "--catalog-table", SupporterStoreHttpTestSupport.catalogTable, "--namespace", namespace) + extra
        val argumentFile = run.resolve("java-arguments.txt")
        Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n", transform = ::javaArgument), UTF_8, CREATE_NEW)
        val stdout = run.resolve("stdout.log")
        val stderr = run.resolve("stderr.log")
        val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) {
            environment["SystemRoot"] = systemRoot
            environment["WINDIR"] = systemRoot
        }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        credentials?.let {
            environment["LOCAL_AFDIAN_PROVIDER_ENDPOINT"] = it.endpoint.toString()
            environment["LOCAL_AFDIAN_CREATOR_USER_ID"] = it.creator
            environment["LOCAL_AFDIAN_API_TOKEN"] = it.token
            assertFalse(arguments.any { value -> value.contains(it.token) }, "API token must never enter actual argv or argfile.")
        }
        val command = linkedMapOf<String, Any>("argv" to builder.command(), "cwd" to run.toString(),
            "argumentFile" to argumentFile.toString(), "argumentFileSha256" to sha256(Files.readAllBytes(argumentFile)))
        write(run.resolve("process-command.json"), command)
        write(run.resolve("environment-keys.json"), mapOf("keysOnly" to environment.keys.sorted(),
            "valuesRecorded" to false, "qualification" to "EXPLICIT_SYNTHETIC_ONLY_PROVIDER_KEYS_NO_AMBIENT_FALLBACK"))
        val started = Instant.now()
        val process = builder.start() // This original handle is the only termination authority.
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Owned Afdian CLI exceeded its unchanged25s limit; evidence=$run")
            require(Files.size(stdout) <= 65_536 && Files.size(stderr) <= 65_536) { "Actual child logs exceeded the declared bound." }
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            require(output.endsWith("\n") && output.lineSequence().count { it.isNotBlank() } == 1) {
                "Actual CLI stdout must contain exactly one UTF-8 JSON object plus LF."
            }
            for (text in listOf(output, error)) {
                for (private in listOfNotNull(credentials?.token, AfdianDurableHintOracle.verificationToken,
                    "PRIVATE_", "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN")) {
                    assertFalse(text.contains(private), "Actual CLI output disclosed private input instead of a safe result.")
                }
            }
            return Result(process.exitValue(), json.readTree(output), output, error, run)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Original Afdian child did not terminate within cleanup limit.")
                }
                assertFalse(process.isAlive)
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true), "Owned child PID remains alive.")
            } finally {
                val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                    .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                write(run.resolve("process-receipt.json"), receipt)
            }
        }
    }

    private fun cursorArguments(cursor: String?): List<String> = if (cursor == null) emptyList() else listOf("--cursor", cursor)
    private fun encoded(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(UTF_8))
    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun sha256(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun write(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
}
