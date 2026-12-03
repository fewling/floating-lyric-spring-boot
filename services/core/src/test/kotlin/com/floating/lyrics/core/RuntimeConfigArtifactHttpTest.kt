package com.floating.lyrics.core

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.json.JsonMapper

class RuntimeConfigArtifactHttpTest {

    @Test
    fun `a pinned local artifact serves its policy and keeps provenance out of the public response`() {
        val artifact = artifact(configuration("artifact-synthetic-v1", "60"))
        withArtifact(artifact) { endpoint, _ ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            val policy = JsonMapper.builder().build().readTree(response.body())
            assertEquals("artifact-synthetic-v1", policy.get("revision").stringValue())
            assertEquals("60", response.headers().firstValue("Configuration-Refresh-After").orElse(""))
            assertFalse(policy.has("source"))
            assertFalse(policy.has("schema"))
            assertFalse(policy.has("configurationBase64"))
            assertFalse(policy.has("pollAfterSeconds"))
            val conditional = read(endpoint, response.headers().firstValue("ETag").orElseThrow())
            assertEquals(304, conditional.statusCode())
            assertEquals("", conditional.body())
            assertEquals("60", conditional.headers().firstValue("Configuration-Refresh-After").orElse(""))
        }
    }

    @Test
    fun `a changed or missing artifact cannot confirm cached policy and repairing the pin recovers`() {
        val original = artifact(configuration())
        withArtifact(original) { endpoint, file ->
            val accepted = read(endpoint)
            val validator = accepted.headers().firstValue("ETag").orElseThrow()
            Files.write(file, artifact(configuration("different-valid-policy")))
            assertUnavailable(read(endpoint, validator))
            assertUnavailable(read(endpoint, "*"))
            Files.write(file, original)
            val recovered = read(endpoint, validator)
            assertEquals(304, recovered.statusCode())
            assertEquals("", recovered.body())
            assertEquals(validator, recovered.headers().firstValue("ETag").orElseThrow())
            Files.delete(file)
            assertUnavailable(read(endpoint, validator))
            Files.write(file, original)
            assertEquals(200, read(endpoint).statusCode())
        }
    }

    @Test
    fun `a matching outer digest cannot make incompatible provenance or a different schema supported`() {
        val valid = artifact(configuration()).toString(Charsets.UTF_8)
        val invalid = listOf(
            valid.replace("\"formatVersion\":1", "\"formatVersion\":2"),
            valid.replace("\"formatVersion\":1", "\"formatVersion\":true"),
            valid.replaceFirst("{", "{\"unknown\":1,"),
            valid.replace("\"source\":{", "\"source\":{\"unknown\":1,"),
            valid.replace("\"schema\":{", "\"schema\":{\"unknown\":1,"),
            valid.replace("a".repeat(40), "short-revision"),
            valid.replace("b".repeat(40), "B".repeat(40)),
            valid.replace("config/synthetic.json", "../synthetic.json"),
            valid.replace("config/synthetic.json", "/config/synthetic.json"),
            valid.replace("config/synthetic.json", "config//synthetic.json"),
            valid.replace("config/synthetic.json", "config/./synthetic.json"),
            valid.replace("dtos/runtime_config.yaml", "dtos/other.yaml"),
            valid.replace("RuntimeConfigResponseDTO", "OtherDTO"),
            valid.replace(schemaDigest, "d".repeat(64)),
            valid.replace(sha256(configuration()), "0".repeat(64)),
        )
        for ((index, candidate) in invalid.withIndex()) {
            withArtifact(candidate.toByteArray(Charsets.UTF_8)) { endpoint, _ ->
                assertUnavailable(read(endpoint, "*"), "candidate $index")
            }
        }
    }

    @Test
    fun `artifact and source parsing reject ambiguous JSON encodings and noncanonical base64`() {
        val configuration = configuration()
        val valid = artifact(configuration).toString(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(configuration)
        val invalid = listOf(
            valid.replace(encoded, encoded.dropLast(1)).toByteArray(Charsets.UTF_8),
            valid.toByteArray(Charsets.UTF_16),
            artifact(configuration.toString(Charsets.UTF_8).toByteArray(Charsets.UTF_16)),
            valid.replaceFirst("{", "{\"formatVersion\":2,").toByteArray(Charsets.UTF_8),
            "$valid {}".toByteArray(Charsets.UTF_8),
            artifact((configuration.toString(Charsets.UTF_8) + " {}").toByteArray(Charsets.UTF_8)),
            artifact(configuration.toString(Charsets.UTF_8).replaceFirst("{", "{\"revision\":\"duplicate\",").toByteArray(Charsets.UTF_8)),
            artifact(configuration.toString(Charsets.UTF_8).replace("\"isAiTranslatorEnabled\":false", "\"isAiTranslatorEnabled\":true,\"isAiTranslatorEnabled\":false").toByteArray(Charsets.UTF_8)),
            artifact(configuration.toString(Charsets.UTF_8).replaceFirst("{", "{\"unknown\":NaN,").toByteArray(Charsets.UTF_8)),
        )
        for ((index, candidate) in invalid.withIndex()) {
            withArtifact(candidate) { endpoint, _ -> assertUnavailable(read(endpoint, "*"), "candidate $index") }
        }
    }

    @Test
    fun `artifact byte limits are inclusive and oversized sources fail closed`() {
        val raw = configuration()
        val sourceAtLimit = raw + ByteArray(524_288 - raw.size) { 32 }
        withArtifact(artifact(sourceAtLimit)) { endpoint, _ -> assertEquals(200, read(endpoint).statusCode()) }
        withArtifact(artifact(sourceAtLimit + byteArrayOf(32))) { endpoint, _ -> assertUnavailable(read(endpoint, "*")) }
        val envelope = artifact(raw)
        val artifactAtLimit = envelope + ByteArray(1_048_576 - envelope.size) { 32 }
        withArtifact(artifactAtLimit) { endpoint, _ -> assertEquals(200, read(endpoint).statusCode()) }
        withArtifact(artifactAtLimit + byteArrayOf(32)) { endpoint, _ -> assertUnavailable(read(endpoint, "*")) }
    }

    @Test
    fun `partial whitespace or conflicting artifact options cannot fall back to a fixture`() {
        val bytes = artifact(configuration())
        val file = sourceFile(bytes)
        val options = artifactOptions(file, bytes)
        val invalid = listOf(
            listOf(options[0]), listOf(options[1]), listOf(options[2]),
            options.take(2), listOf(options[0], options[2]), options.drop(1),
            listOf("--local.runtime-config-artifact= "),
            listOf("--local.runtime-config-artifact-sha256= "),
            listOf("--local.runtime-config-schema-sha256= "),
            options + "--local.runtime-config-file=$file",
            options + "--local.runtime-config-file= ",
        )
        for ((index, candidate) in invalid.withIndex()) {
            withServer(candidate) { endpoint -> assertUnavailable(read(endpoint, "*"), "options $index") }
        }
    }

    @Test
    fun `artifact properties have no effect outside the explicit local fixture profile`() {
        val bytes = artifact(configuration())
        val options = artifactOptions(sourceFile(bytes), bytes)
        for (profile in listOf(null, "unconfigured")) {
            withServer(options, profile) { endpoint -> assertUnavailable(read(endpoint, "*")) }
        }
        withServer(emptyList()) { endpoint ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            assertEquals("local-synthetic-v1", JsonMapper.builder().build().readTree(response.body()).get("revision").stringValue())
            assertEquals("300", response.headers().firstValue("Configuration-Refresh-After").orElse(""))
        }
    }

    @Test
    fun `separately pinned artifacts and raw fixtures share policy validators despite different cadence`() {
        val raw = sourceFile(configuration(cadence = "300"))
        var baselineBody = ""
        var validator = ""
        withServer(listOf("--local.runtime-config-file=$raw")) { endpoint ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            assertEquals("300", response.headers().firstValue("Configuration-Refresh-After").orElse(""))
            baselineBody = response.body()
            validator = response.headers().firstValue("ETag").orElseThrow()
        }
        for (cadence in listOf("60", "30")) {
            withArtifact(artifact(configuration(cadence = cadence))) { endpoint, _ ->
                val response = read(endpoint)
                assertEquals(200, response.statusCode())
                assertEquals(baselineBody, response.body())
                assertEquals(validator, response.headers().firstValue("ETag").orElseThrow())
                assertEquals(cadence, response.headers().firstValue("Configuration-Refresh-After").orElse(""))
                val conditional = read(endpoint, "W/$validator")
                assertEquals(304, conditional.statusCode())
                assertEquals("", conditional.body())
                assertEquals(cadence, conditional.headers().firstValue("Configuration-Refresh-After").orElse(""))
                assertEquals("no-cache", conditional.headers().firstValue("Cache-Control").orElse(""))
            }
        }
    }

    @Test
    fun `artifact configuration numbers preserve exact integer semantics without rounding near fractions`() {
        val original = configuration().toString(Charsets.UTF_8)
        val equivalent = original.replace("\"schemaVersion\":1", "\"schemaVersion\":1e0")
            .replace("\"pollAfterSeconds\":60", "\"pollAfterSeconds\":6e1")
        withArtifact(artifact(equivalent.toByteArray(Charsets.UTF_8))) { endpoint, _ ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            assertEquals("60", response.headers().firstValue("Configuration-Refresh-After").orElse(""))
        }
        val fractions = listOf(
            original.replace("\"schemaVersion\":1", "\"schemaVersion\":1.0000000000000000000000001"),
            original.replace("\"pollAfterSeconds\":60", "\"pollAfterSeconds\":60.0000000000000000000000001"),
            original.replace("\"pollAfterSeconds\":60", "\"pollAfterSeconds\":59.9999999999999999999999999"),
        )
        for (fraction in fractions) {
            withArtifact(artifact(fraction.toByteArray(Charsets.UTF_8))) { endpoint, _ -> assertUnavailable(read(endpoint, "*")) }
        }
    }

    private fun configuration(revision: String = "artifact-synthetic-v1", cadence: String = "60"): ByteArray =
        """{"schemaVersion":1,"revision":"$revision","featureFlag":{"isAiTranslatorEnabled":false,"aiTranslatorProviders":[]},"pollAfterSeconds":$cadence}"""
            .toByteArray(Charsets.UTF_8)

    private fun artifact(configuration: ByteArray): ByteArray =
        """{"formatVersion":1,"source":{"commit":"${"a".repeat(40)}","path":"config/synthetic.json","sha256":"${sha256(configuration)}"},"schema":{"commit":"${"b".repeat(40)}","path":"dtos/runtime_config.yaml","definition":"RuntimeConfigResponseDTO","sha256":"$schemaDigest"},"configurationBase64":"${Base64.getEncoder().encodeToString(configuration)}"}"""
            .toByteArray(Charsets.UTF_8)

    private fun withArtifact(bytes: ByteArray, action: (URI, Path) -> Unit) {
        val file = sourceFile(bytes)
        withServer(artifactOptions(file, bytes)) { endpoint -> action(endpoint, file) }
    }

    private fun sourceFile(bytes: ByteArray): Path {
        val root = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val file = Files.createTempDirectory(root, "artifact-").resolve("release.json").toAbsolutePath()
        Files.write(file, bytes)
        return file
    }

    private fun artifactOptions(file: Path, bytes: ByteArray): List<String> = listOf(
        "--local.runtime-config-artifact=$file",
        "--local.runtime-config-artifact-sha256=${sha256(bytes)}",
        "--local.runtime-config-schema-sha256=$schemaDigest",
    )

    private fun withServer(properties: List<String>, profile: String? = "local-fixture", action: (URI) -> Unit) {
        val profiles = if (profile == null) emptyList() else listOf("--spring.profiles.active=$profile")
        SpringApplicationBuilder(CoreApplication::class.java).run(
            *(listOf("--server.port=0", "--server.address=127.0.0.1") + profiles + properties).toTypedArray(),
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            action(URI("http://127.0.0.1:$port/v1/config"))
        }
    }

    private fun assertUnavailable(response: HttpResponse<String>, message: String = "") {
        assertEquals(503, response.statusCode(), message)
        assertTrue(response.headers().firstValue("ETag").isEmpty)
        assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty)
        val error = JsonMapper.builder().build().readTree(response.body())
        assertEquals("POLICY_UNAVAILABLE", error.get("code").stringValue())
        assertEquals("Runtime configuration is unavailable.", error.get("message").stringValue())
    }

    private fun read(endpoint: URI, condition: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(endpoint).GET()
        if (condition != null) request.header("If-None-Match", condition)
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private val schemaDigest = "c".repeat(64)
}
