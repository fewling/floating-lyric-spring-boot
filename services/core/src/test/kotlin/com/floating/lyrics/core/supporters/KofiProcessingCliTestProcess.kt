package com.floating.lyrics.core.supporters

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Fixed real processing-CLI transport only, with retained exact owned process evidence. */
internal object KofiProcessingCliTestProcess {
    data class Result(val exit: Int, val body: JsonNode, val stdout: String, val stderr: String, val artifacts: Path)

    fun process(directory: Path, endpoint: URI, namespace: String,
        maxEvaluatedItems: Int = 1, cursor: String? = null): Result {
        val run = Files.createTempDirectory(directory, "processing-cli-")
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select explicit owned scratch." })
        require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
        val temporary = Files.createTempDirectory(scratch, "kofi-processing-cli-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) { "Root must wire the actual CLI classpath." }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", "process-kofi-pending",
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", SupporterStoreHttpTestSupport.inboxTable,
            "--catalog-table", SupporterStoreHttpTestSupport.catalogTable, "--namespace", namespace,
            "--writer-epoch", "1", "--max-evaluated-items", maxEvaluatedItems.toString()) +
            if (cursor == null) emptyList() else listOf("--cursor", cursor)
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
        val command = linkedMapOf<String, Any>("argv" to builder.command(), "cwd" to run.toString(),
            "argumentFile" to argumentFile.toString(), "argumentFileSha256" to HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(argumentFile))))
        Files.writeString(run.resolve("process-command.json"), json.writeValueAsString(command) + "\n", UTF_8, CREATE_NEW)
        val started = Instant.now()
        val process = builder.start()
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Exact processing child exceeded its local deadline; retained logs: $run")
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            require(output.endsWith("\n") && output.lineSequence().filter { it.isNotBlank() }.count() == 1) {
                "Actual processing stdout must contain one UTF-8 JSON object plus LF."
            }
            return Result(process.exitValue(), json.readTree(output), output, error, run)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Exact owned processing child did not terminate.")
                }
                assertFalse(process.isAlive, "Exact owned processing child remains alive.")
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true), "Owned processing PID remains alive.")
            } finally {
                val receipt = json.createObjectNode().put("pid", process.pid()).put("startedUtc", started.toString())
                    .put("endedUtc", Instant.now().toString()).put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                Files.writeString(run.resolve("process-receipt.json"), json.writeValueAsString(receipt) + "\n", UTF_8, CREATE_NEW)
            }
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
}
