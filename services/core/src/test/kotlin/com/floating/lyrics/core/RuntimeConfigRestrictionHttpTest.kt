package com.floating.lyrics.core

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class RuntimeConfigRestrictionHttpTest {
    private val mapper = JsonMapper.builder().build()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Test
    fun `an incomplete local restriction selection cannot confirm an unrestricted fixture`() {
        val cohort = freshCohort()
        val state = "--local.ai-restriction-state-directory=${cohort.state}"
        val journal = "--local.ai-restriction-journal-directory=${cohort.journal}"
        val invalid = listOf(
            listOf(state), listOf(journal),
            listOf("--local.ai-restriction-state-directory= "),
            listOf("--local.ai-restriction-journal-directory= "),
            listOf(state, "--local.ai-restriction-journal-directory= "),
            listOf("--local.ai-restriction-state-directory= ", journal),
            listOf("--local.ai-restriction-state-directory=relative-state", "--local.ai-restriction-journal-directory=relative-journal"),
            listOf(state, "--local.ai-restriction-journal-directory=relative-journal"),
            listOf("--local.ai-restriction-state-directory=relative-state", journal),
            listOf(state, journal),
        )
        for (options in invalid) {
            withServer(options) { endpoint ->
                assertUnavailable(read(endpoint, "*"))
            }
        }
    }

    @Test
    fun `independent disable intersects both AI switches without changing baseline metadata or other fields`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val initial = read(endpoint)
            assertEquals(200, initial.statusCode())
            val before = mapper.readTree(initial.body())
            assertTrue(before.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertTrue(before.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
            val originalValidator = initial.headers().firstValue("ETag").orElseThrow()

            cli(cohort, "disable-ai", "--operation-id", "synthetic-http-disable-1", "--reason", "synthetic-http-rehearsal")
            val disabled = read(endpoint, originalValidator)
            assertEquals(200, disabled.statusCode())
            val after = mapper.readTree(disabled.body())
            assertFalse(after.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertFalse(after.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
            assertEquals("synthetic-enabled-v1", after.get("revision").stringValue())
            assertEquals(before.get("featureFlag").get("aiTranslatorProviders"), after.get("featureFlag").get("aiTranslatorProviders"))
            assertEquals(before.get("forceUpdateConfig"), after.get("forceUpdateConfig"))
            assertEquals("untouched", after.get("syntheticRetained").stringValue())
            assertEquals("60", disabled.headers().firstValue("Configuration-Refresh-After").orElseThrow())
            assertFalse(after.has("pollAfterSeconds"))
            assertEquals(setOf("schemaVersion", "revision", "featureFlag", "forceUpdateConfig", "syntheticRetained"), after.properties().map { it.key }.toSet())
            assertFalse(disabled.body().contains("synthetic-http-disable-1"))
            assertFalse(disabled.body().contains("synthetic-http-rehearsal"))
            assertFalse(disabled.body().contains(cohort.state.toString()))
            assertFalse(disabled.body().contains(cohort.journal.toString()))
            val restrictedValidator = disabled.headers().firstValue("ETag").orElseThrow()
            assertNotEquals(originalValidator, restrictedValidator)
            val unchanged = read(endpoint, restrictedValidator)
            assertEquals(304, unchanged.statusCode())
            assertEquals("", unchanged.body())
            assertEquals(restrictedValidator, unchanged.headers().firstValue("ETag").orElseThrow())
        }
    }

    @Test
    fun `missing and corrupt restriction authority fail closed before cached validation then recover`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val initial = read(endpoint)
            assertEquals(200, initial.statusCode())
            val validator = initial.headers().firstValue("ETag").orElseThrow()
            // Deliberate storage faults exercise the adapter through HTTP; they
            // are not an alternate control or a supported restore procedure.
            for (file in listOf(cohort.state.resolve("restriction-state.json"), cohort.journal.resolve("journal-store.json"))) {
                val original = Files.readAllBytes(file)
                Files.writeString(file, "{}")
                assertUnavailable(read(endpoint, validator))
                assertUnavailable(read(endpoint, "*"))
                Files.write(file, original)
                assertEquals(304, read(endpoint, validator).statusCode())
                Files.delete(file)
                assertUnavailable(read(endpoint, validator))
                Files.write(file, original)
                assertEquals(304, read(endpoint, validator).statusCode())
            }
        }
    }

    @Test
    fun `normal baseline failure does not prevent independent disable and later recovery remains restricted`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val enabled = read(endpoint)
            assertEquals(200, enabled.statusCode())
            val validator = enabled.headers().firstValue("ETag").orElseThrow()
            Files.delete(cohort.configuration)
            assertUnavailable(read(endpoint, validator))
            val disabled = cli(cohort, "disable-ai", "--operation-id", "synthetic-outage-disable", "--reason", "synthetic-outage")
            assertTrue(disabled.get("restricted").booleanValue())
            assertTrue(cli(cohort, "status").get("restricted").booleanValue())
            assertUnavailable(read(endpoint, "*"))
            Files.writeString(cohort.configuration, enabledConfiguration)
            val recovered = read(endpoint, validator)
            assertEquals(200, recovered.statusCode())
            assertFalse(mapper.readTree(recovered.body()).get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertFalse(mapper.readTree(recovered.body()).get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
        }
    }

    @Test
    fun `reader restart and baseline rollback cannot clear an independent restriction`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            assertEquals(200, read(endpoint).statusCode())
            cli(cohort, "disable-ai", "--operation-id", "synthetic-restart-disable", "--reason", "synthetic-restart")
            assertFalse(mapper.readTree(read(endpoint).body()).get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
        }
        Files.writeString(cohort.configuration, enabledConfiguration.replace("synthetic-enabled-v1", "synthetic-older-v0"))
        withServer(cohort.properties()) { endpoint ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            val policy = mapper.readTree(response.body())
            assertEquals("synthetic-older-v0", policy.get("revision").stringValue())
            assertFalse(policy.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertFalse(policy.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
            assertTrue(cli(cohort, "status").get("restricted").booleanValue())
        }
    }

    @Test
    fun `a disabled baseline stays disabled and absent choreography remains absent`() {
        val cohort = freshCohort()
        Files.writeString(cohort.configuration,
            """{"schemaVersion":1,"revision":"synthetic-disabled-v1","featureFlag":{"isAiTranslatorEnabled":false,"aiTranslatorProviders":[]},"pollAfterSeconds":30}""")
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val initial = read(endpoint)
            assertEquals(200, initial.statusCode())
            val validator = initial.headers().firstValue("ETag").orElseThrow()
            cli(cohort, "disable-ai", "--operation-id", "synthetic-already-disabled", "--reason", "synthetic-no-enable")
            val restricted = read(endpoint)
            assertEquals(200, restricted.statusCode())
            assertEquals(initial.body(), restricted.body())
            assertEquals(validator, restricted.headers().firstValue("ETag").orElseThrow())
            val flags = mapper.readTree(restricted.body()).get("featureFlag")
            assertFalse(flags.get("isAiTranslatorEnabled").booleanValue())
            assertFalse(flags.has("isLyricChoreographyEnabled"))
            assertEquals("30", restricted.headers().firstValue("Configuration-Refresh-After").orElseThrow())
            assertEquals(304, read(endpoint, validator).statusCode())
        }
    }

    @Test
    fun `pinned artifact configuration is narrowed by the same independent restriction`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        val bytes = enabledConfiguration.toByteArray(Charsets.UTF_8)
        val schemaDigest = "c".repeat(64)
        // A synthetic envelope for the existing local reader, not Git/S3 proof.
        val artifact = """{"formatVersion":1,"source":{"commit":"${"a".repeat(40)}","path":"config/synthetic.json","sha256":"${sha256(bytes)}"},"schema":{"commit":"${"b".repeat(40)}","path":"dtos/runtime_config.yaml","definition":"RuntimeConfigResponseDTO","sha256":"$schemaDigest"},"configurationBase64":"${Base64.getEncoder().encodeToString(bytes)}"}"""
            .toByteArray(Charsets.UTF_8)
        val file = cohort.configuration.resolveSibling("artifact.json")
        Files.write(file, artifact)
        val options = cohort.properties().drop(1) + listOf(
            "--local.runtime-config-artifact=$file",
            "--local.runtime-config-artifact-sha256=${sha256(artifact)}",
            "--local.runtime-config-schema-sha256=$schemaDigest",
        )
        withServer(options) { endpoint ->
            val initial = read(endpoint)
            assertEquals(200, initial.statusCode())
            assertTrue(mapper.readTree(initial.body()).get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            cli(cohort, "disable-ai", "--operation-id", "synthetic-artifact-disable", "--reason", "synthetic-artifact")
            val restricted = read(endpoint, initial.headers().firstValue("ETag").orElseThrow())
            assertEquals(200, restricted.statusCode())
            val flags = mapper.readTree(restricted.body()).get("featureFlag")
            assertFalse(flags.get("isAiTranslatorEnabled").booleanValue())
            assertFalse(flags.get("isLyricChoreographyEnabled").booleanValue())
            assertEquals("60", restricted.headers().firstValue("Configuration-Refresh-After").orElseThrow())
        }
    }

    @Test
    fun `restriction properties cannot activate a fixture outside its profile and opt out stays unchanged`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        cli(cohort, "disable-ai", "--operation-id", "synthetic-profile-disable", "--reason", "synthetic-profile")
        for (profile in listOf(null, "unconfigured")) {
            withServer(cohort.properties(), profile) { endpoint -> assertUnavailable(read(endpoint, "*")) }
        }
        // No implicit local restriction discovery: this opt-out is not a
        // production composition, which remains unavailable above.
        withServer(listOf("--local.runtime-config-file=${cohort.configuration}")) { endpoint ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            assertTrue(mapper.readTree(response.body()).get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
        }
    }

    private fun withServer(properties: List<String>, profile: String? = "local-fixture", action: (URI) -> Unit) {
        val profiles = if (profile == null) emptyList() else listOf("--spring.profiles.active=$profile")
        SpringApplicationBuilder(CoreApplication::class.java).run(
            *(listOf("--server.port=0", "--server.address=127.0.0.1") + profiles + properties).toTypedArray(),
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            action(URI("http://127.0.0.1:$port/v1/config"))
        }
    }

    private fun assertUnavailable(response: HttpResponse<String>) {
        assertEquals(503, response.statusCode())
        assertTrue(response.headers().firstValue("ETag").isEmpty)
        assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty)
        val error = JsonMapper.builder().build().readTree(response.body())
        assertEquals("POLICY_UNAVAILABLE", error.get("code").stringValue())
        assertEquals("Runtime configuration is unavailable.", error.get("message").stringValue())
    }

    private fun read(endpoint: URI, condition: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10)).GET()
        if (condition != null) request.header("If-None-Match", condition)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private data class Cohort(val state: Path, val journal: Path, val configuration: Path) {
        fun properties(): List<String> = listOf(
            "--local.runtime-config-file=$configuration",
            "--local.ai-restriction-state-directory=$state",
            "--local.ai-restriction-journal-directory=$journal",
        )
    }

    private fun freshCohort(): Cohort {
        val root = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val directory = Files.createTempDirectory(root, "restriction-http-").toAbsolutePath()
        val configuration = directory.resolve("config.json")
        Files.writeString(configuration, enabledConfiguration)
        return Cohort(directory.resolve("state"), directory.resolve("journal"), configuration)
    }

    private fun cli(cohort: Cohort, command: String, vararg extra: String): JsonNode {
        val binary = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", binary)
        val process = ProcessBuilder(
            listOf(executable.toString(), "-cp", checkNotNull(System.getProperty("local.restriction.cli.classpath")),
                "com.floating.lyrics.core.restriction.LocalAiRestrictionCli", command,
                "--synthetic-local-only", "--state-directory", cohort.state.toString(),
                "--journal-directory", cohort.journal.toString()) + extra,
        ).redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "operator process exceeded local test deadline")
            val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
            assertEquals(0, process.exitValue(), output)
            return mapper.readTree(output)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private val enabledConfiguration = """{"schemaVersion":1,"revision":"synthetic-enabled-v1","featureFlag":{"isAiTranslatorEnabled":true,"isLyricChoreographyEnabled":true,"aiTranslatorProviders":[{"isEnabled":true,"displayName":"Synthetic provider","translators":[{"isEnabled":true,"displayName":"Synthetic model","id":"synthetic-model","family":"gemini","provider":"cloud_function"}]}]},"forceUpdateConfig":{"minimumVersionAndroid":"6.0.0","forceUpdate":false,"changelog":"Synthetic only."},"syntheticRetained":"untouched","pollAfterSeconds":60}"""

}
