package com.floating.lyrics.core.supporters

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

/** Narrow actual-child driver; a natural INVALID_COMMAND64 is returned for the behavioral RED. */
internal object AfdianReconciliationCliProcess {
    fun reconcile(directory: Path, label: String, endpoint: URI, provider: URI,
        originalEvent: String, originalDigest: String, expectedRecoveryRevision: Long,
        requestId: String, writerEpoch: Long = 1, configureProvider: Boolean = true): AfdianDurableHintCliProcess.Result {
        val run = Files.createDirectory(directory.resolve(label))
        val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit owned scratch." })
        require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
        val temporary = Files.createTempDirectory(scratch, "afdian-reconciliation-cli-")
        val java = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        require(java.isAbsolute && Files.isRegularFile(java))
        val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
            "Use the actual root-wired operator classpath, not a substituted command implementation."
        }
        val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
            "com.floating.lyrics.core.supporters.LocalSupporterStoreCli", "reconcile-afdian-recognition-synthetic",
            "--synthetic-local-only", "--endpoint", endpoint.toString(),
            "--inbox-table", SupporterStoreHttpTestSupport.inboxTable,
            "--catalog-table", SupporterStoreHttpTestSupport.catalogTable, "--namespace", AfdianLatestPaidOrderOracle.namespace,
            "--platform", "afdian", "--event-id-base64", Base64.getEncoder().encodeToString(originalEvent.toByteArray(UTF_8)),
            "--expected-raw-payload-sha256", originalDigest, "--expected-recovery-revision", expectedRecoveryRevision.toString(),
            "--reconciliation-request-id", requestId, "--writer-epoch", writerEpoch.toString())
        assertFalse(arguments.any { it.contains(AfdianLatestPaidOrderOracle.apiToken) })
        val argumentFile = run.resolve("java-arguments.txt")
        Files.writeString(argumentFile, arguments.joinToString("\n", postfix = "\n", transform = ::javaArgument), UTF_8, CREATE_NEW)
        val stdout = run.resolve("stdout.log")
        val stderr = run.resolve("stderr.log")
        val builder = ProcessBuilder(java.toString(), "@$argumentFile").directory(run.toFile())
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) { environment["SystemRoot"] = systemRoot; environment["WINDIR"] = systemRoot }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        if (configureProvider) {
            environment["LOCAL_AFDIAN_PROVIDER_ENDPOINT"] = provider.toString()
            environment["LOCAL_AFDIAN_CREATOR_USER_ID"] = AfdianLatestPaidOrderOracle.creator
            environment["LOCAL_AFDIAN_API_TOKEN"] = AfdianLatestPaidOrderOracle.apiToken
        }
        AfdianLatestPaidOrderHttpSupport.write(run.resolve("process-command.json"), mapOf("argv" to builder.command(),
            "cwd" to run.toString(), "argumentFile" to argumentFile.toString(),
            "argumentFileSha256" to AfdianLatestPaidOrderHttpSupport.sha256(Files.readAllBytes(argumentFile))))
        AfdianLatestPaidOrderHttpSupport.write(run.resolve("environment-keys.json"), mapOf("keysOnly" to environment.keys.sorted(),
            "valuesRecorded" to false, "qualification" to "EXPLICIT_SYNTHETIC_ONLY_PROVIDER_KEYS_NO_AMBIENT_FALLBACK"))
        val started = Instant.now()
        val process = builder.start() // This original handle is the only termination authority.
        var forced = false
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(25, SECONDS), "Owned reconciliation CLI exceeded its unchanged25s limit; evidence=$run")
            require(Files.size(stdout) <= 65_536 && Files.size(stderr) <= 65_536)
            val output = Files.readString(stdout, UTF_8)
            val error = Files.readString(stderr, UTF_8)
            require(output.endsWith("\n") && output.lineSequence().count { it.isNotBlank() } == 1) {
                "Actual CLI stdout must contain exactly one UTF-8 JSON object plus LF."
            }
            for (text in listOf(output, error)) {
                for (private in listOf(AfdianLatestPaidOrderOracle.apiToken, AfdianLatestPaidOrderOracle.verificationToken,
                    "PRIVATE_", "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN")) {
                    assertFalse(text.contains(private), "Actual CLI output disclosed raw credentials/callback fields.")
                }
            }
            return AfdianDurableHintCliProcess.Result(process.exitValue(), AfdianLatestPaidOrderHttpSupport.json.readTree(output), output, error, run)
        } finally {
            try {
                if (process.isAlive) {
                    forced = true
                    process.destroyForcibly()
                    assertTrue(process.waitFor(5, SECONDS), "Original reconciliation child did not terminate within cleanup limit.")
                }
                assertFalse(process.isAlive)
                assertTrue(ProcessHandle.of(process.pid()).map { !it.isAlive }.orElse(true))
            } finally {
                val receipt = AfdianLatestPaidOrderHttpSupport.json.createObjectNode().put("pid", process.pid())
                    .put("startedUtc", started.toString()).put("endedUtc", Instant.now().toString())
                    .put("forcedStop", forced).put("processAlive", process.isAlive)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                AfdianLatestPaidOrderHttpSupport.write(run.resolve("process-receipt.json"), receipt)
            }
        }
    }

    private fun javaArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
