package com.floating.lyrics.core

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertTrue
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal data class LocalOperatorResult(val exit: Int, val body: JsonNode, val raw: String)

/** Shared real-process plumbing; callers retain their own success assertions. */
internal object LocalRestrictionOperatorProcess {
    fun start(state: Path, journal: Path, command: String, vararg extra: String, synthetic: Boolean = true): Process {
        val binary = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", binary)
        return ProcessBuilder(
            listOf(executable.toString(), "-cp", checkNotNull(System.getProperty("local.restriction.cli.classpath")),
                "com.floating.lyrics.core.restriction.LocalAiRestrictionCli", command) +
                (if (synthetic) listOf("--synthetic-local-only") else emptyList()) +
                listOf("--state-directory", state.toString(), "--journal-directory", journal.toString()) + extra,
        ).redirectErrorStream(true).start()
    }

    fun await(process: Process): LocalOperatorResult {
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "operator process exceeded local test deadline")
            val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
            return LocalOperatorResult(process.exitValue(), JsonMapper.builder().build().readTree(output), output)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
}
