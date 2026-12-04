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
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class RuntimeConfigModelRestrictionHttpTest {
    private val mapper = JsonMapper.builder().build()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Test
    fun `model restriction narrows every exact tuple duplicate but preserves colliding identities and global flags`() {
        val cohort = freshCohort()
        val baseline = Files.readAllBytes(cohort.configuration)
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertEquals(200, before.statusCode())
            assertEquals(publicPolicy(configuration()), mapper.readTree(before.body()))
            val baselineTag = before.headers().firstValue("ETag").orElseThrow()

            disableModel(cohort, "synthetic-model-identity-1")
            val status = cli(cohort, "status")
            assertTrue(status.get("restricted").booleanValue())
            assertFalse(status.get("globalAiRestricted").booleanValue())
            assertEquals(1, status.get("modelRestrictionCount").intValue())

            val restricted = read(endpoint, baselineTag)
            assertEquals(200, restricted.statusCode())
            val policy = mapper.readTree(restricted.body())
            assertEquals(publicPolicy(configuration(targetEnabled = false)), policy)
            assertTrue(policy.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertTrue(policy.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
            assertEquals("60", restricted.headers().firstValue("Configuration-Refresh-After").orElseThrow())
            assertEquals("no-cache", restricted.headers().firstValue("Cache-Control").orElseThrow())
            assertFalse(restricted.body().contains("synthetic-model-identity-1"))
            assertFalse(restricted.body().contains("synthetic-model-rehearsal"))
            assertFalse(restricted.body().contains(cohort.state.toString()))
            assertFalse(restricted.body().contains(cohort.journal.toString()))
            val restrictedTag = restricted.headers().firstValue("ETag").orElseThrow()
            assertNotEquals(baselineTag, restrictedTag)
            val unchanged = read(endpoint, restrictedTag)
            assertEquals(304, unchanged.statusCode())
            assertEquals("", unchanged.body())
            assertEquals(restrictedTag, unchanged.headers().firstValue("ETag").orElseThrow())
            assertEquals("60", unchanged.headers().firstValue("Configuration-Refresh-After").orElseThrow())
        }
        assertArrayEquals(baseline, Files.readAllBytes(cohort.configuration))
    }


    @Test
    fun `absent unicode target remains recorded across baseline changes rollback and restart without normalization`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        val original = configuration()
        val matching = configuration(revision = "synthetic-model-reappeared-v2", targetId = "\u00e9-model")
        var restrictedTag = ""
        withServer(cohort.properties()) { endpoint ->
            val initial = read(endpoint)
            assertEquals(200, initial.statusCode())
            val originalTag = initial.headers().firstValue("ETag").orElseThrow()
            disableModel(cohort, "synthetic-absent-unicode-1", "\u00e9-model")
            // The decomposed e + combining-accent control already exists, but
            // must not become equivalent to the absent precomposed target.
            assertEquals(304, read(endpoint, originalTag).statusCode())
            Files.writeString(cohort.configuration, matching)
            val appeared = read(endpoint, originalTag)
            assertEquals(200, appeared.statusCode())
            assertEquals(publicPolicy(configuration(revision = "synthetic-model-reappeared-v2", targetEnabled = false,
                targetId = "\u00e9-model")), mapper.readTree(appeared.body()))
            restrictedTag = appeared.headers().firstValue("ETag").orElseThrow()
            Files.writeString(cohort.configuration, original)
            val rolledBack = read(endpoint, restrictedTag)
            assertEquals(200, rolledBack.statusCode())
            assertEquals(publicPolicy(original), mapper.readTree(rolledBack.body()))
            assertEquals(originalTag, rolledBack.headers().firstValue("ETag").orElseThrow())
            assertEquals(1, cli(cohort, "status").get("modelRestrictionCount").intValue())
            Files.writeString(cohort.configuration, matching)
            assertEquals(304, read(endpoint, restrictedTag).statusCode())
        }
        withServer(cohort.properties()) { endpoint ->
            assertEquals(304, read(endpoint, restrictedTag).statusCode())
            assertFalse(cli(cohort, "status").get("globalAiRestricted").booleanValue())
        }
        assertArrayEquals(matching.toByteArray(Charsets.UTF_8), Files.readAllBytes(cohort.configuration))
    }

    @Test
    fun `model restriction cannot enable a disabled baseline or materialize absent choreography`() {
        val disabled = mapper.readTree(configuration(targetEnabled = false)) as ObjectNode
        val flags = disabled.get("featureFlag") as ObjectNode
        flags.put("isAiTranslatorEnabled", false)
        flags.without("isLyricChoreographyEnabled")
        val source = disabled.toString()
        val cohort = freshCohort(source)
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertEquals(200, before.statusCode())
            val tag = before.headers().firstValue("ETag").orElseThrow()
            disableModel(cohort, "synthetic-disabled-baseline-1")
            val after = read(endpoint)
            assertEquals(200, after.statusCode())
            assertEquals(before.body(), after.body())
            assertEquals(tag, after.headers().firstValue("ETag").orElseThrow())
            assertEquals(publicPolicy(source), mapper.readTree(after.body()))
            assertFalse(mapper.readTree(after.body()).get("featureFlag").has("isLyricChoreographyEnabled"))
            assertEquals(304, read(endpoint, tag).statusCode())
        }
        assertArrayEquals(source.toByteArray(Charsets.UTF_8), Files.readAllBytes(cohort.configuration))
    }

    @Test
    fun `distinct exact model targets coexist with a later global restriction`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            disableModel(cohort, "synthetic-coexist-model-1")
            disableModel(cohort, "synthetic-coexist-model-2", "shared-id ")
            val onlyModels = read(endpoint)
            assertEquals(200, onlyModels.statusCode())
            val expected = publicPolicy(configuration(targetEnabled = false)) as ObjectNode
            val expectedFlags = expected.get("featureFlag") as ObjectNode
            val trailingSpaceEntry = expectedFlags.get("aiTranslatorProviders").get(0).get("translators").get(4) as ObjectNode
            trailingSpaceEntry.put("isEnabled", false)
            assertEquals(expected, mapper.readTree(onlyModels.body()))
            assertEquals(2, cli(cohort, "status").get("modelRestrictionCount").intValue())
            assertFalse(cli(cohort, "status").get("globalAiRestricted").booleanValue())
            val modelTag = onlyModels.headers().firstValue("ETag").orElseThrow()
            cli(cohort, "disable-ai", "--operation-id", "synthetic-coexist-global-1", "--reason", "synthetic-model-rehearsal")
            expectedFlags.put("isAiTranslatorEnabled", false)
            expectedFlags.put("isLyricChoreographyEnabled", false)
            val global = read(endpoint, modelTag)
            assertEquals(200, global.statusCode())
            assertEquals(expected, mapper.readTree(global.body()))
            val status = cli(cohort, "status")
            assertTrue(status.get("globalAiRestricted").booleanValue())
            assertEquals(2, status.get("modelRestrictionCount").intValue())
            assertEquals(3, status.get("confirmedOperationCount").intValue())
        }
    }

    @Test
    fun `baseline outage permits independent model disable while mismatched model audit fails cached reads until repair`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        val baseline = Files.readAllBytes(cohort.configuration)
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertEquals(200, before.statusCode())
            val tag = before.headers().firstValue("ETag").orElseThrow()
            Files.delete(cohort.configuration)
            assertUnavailable(read(endpoint, tag))
            disableModel(cohort, "synthetic-model-outage-1")
            assertFalse(cli(cohort, "status").get("globalAiRestricted").booleanValue())
            assertUnavailable(read(endpoint, "*"))
            Files.write(cohort.configuration, baseline)
            val recovered = read(endpoint, tag)
            assertEquals(200, recovered.statusCode())
            assertEquals(publicPolicy(configuration(targetEnabled = false)), mapper.readTree(recovered.body()))
            val restrictedTag = recovered.headers().firstValue("ETag").orElseThrow()
            val stateFile = cohort.state.resolve("restriction-state.json")
            val saved = Files.readAllBytes(stateFile)
            val mismatched = mapper.readTree(saved)
            val target = mismatched.get("events").get(0).get("target") as ObjectNode
            target.put("family", "gpt") // valid tuple shape, but not the recorded journal identity
            Files.writeString(stateFile, mismatched.toString())
            assertUnavailable(read(endpoint, restrictedTag))
            assertUnavailable(read(endpoint, "*"))
            Files.write(stateFile, saved)
            assertEquals(304, read(endpoint, restrictedTag).statusCode())
        }
        assertArrayEquals(baseline, Files.readAllBytes(cohort.configuration))
    }

    @Test
    fun `genuine format one global journal remains immutable when model restriction narrows an artifact policy`() {
        val cohort = freshCohort()
        val legacy = Path.of(checkNotNull(javaClass.getResource("/restriction/v1/global")).toURI())
        Files.walk(legacy).use { entries ->
            entries.forEach { source ->
                val relative = legacy.relativize(source)
                val destination = cohort.configuration.parent.resolve(relative.toString())
                if (Files.isDirectory(source)) Files.createDirectories(destination) else Files.copy(source, destination)
            }
        }
        val stateFile = cohort.state.resolve("restriction-state.json")
        val originalState = Files.readAllBytes(stateFile)
        val legacyJournal = Files.list(cohort.journal).use { entries -> entries.toList().associateWith(Files::readAllBytes) }
        val bytes = Files.readAllBytes(cohort.configuration)
        val schemaDigest = "c".repeat(64)
        // Synthetic envelope exercises the existing local artifact reader only,
        // not Git provenance, activation or cloud publication.
        val envelope = """{"formatVersion":1,"source":{"commit":"${"a".repeat(40)}","path":"config/synthetic.json","sha256":"${sha256(bytes)}"},"schema":{"commit":"${"b".repeat(40)}","path":"dtos/runtime_config.yaml","definition":"RuntimeConfigResponseDTO","sha256":"$schemaDigest"},"configurationBase64":"${Base64.getEncoder().encodeToString(bytes)}"}"""
            .toByteArray(Charsets.UTF_8)
        val artifact = cohort.configuration.resolveSibling("artifact.json")
        Files.write(artifact, envelope)
        val properties = cohort.properties().drop(1) + listOf(
            "--local.runtime-config-artifact=$artifact", "--local.runtime-config-artifact-sha256=${sha256(envelope)}",
            "--local.runtime-config-schema-sha256=$schemaDigest",
        )
        withServer(properties) { endpoint ->
            val before = read(endpoint)
            assertEquals(200, before.statusCode())
            val expected = publicPolicy(configuration()) as ObjectNode
            val flags = expected.get("featureFlag") as ObjectNode
            flags.put("isAiTranslatorEnabled", false)
            flags.put("isLyricChoreographyEnabled", false)
            assertEquals(expected, mapper.readTree(before.body()))
            assertArrayEquals(originalState, Files.readAllBytes(stateFile))
            disableModel(cohort, "synthetic-legacy-artifact-model-1")
            val after = read(endpoint, before.headers().firstValue("ETag").orElseThrow())
            assertEquals(200, after.statusCode())
            val expectedAfter = publicPolicy(configuration(targetEnabled = false)) as ObjectNode
            val afterFlags = expectedAfter.get("featureFlag") as ObjectNode
            afterFlags.put("isAiTranslatorEnabled", false)
            afterFlags.put("isLyricChoreographyEnabled", false)
            assertEquals(expectedAfter, mapper.readTree(after.body()))
            assertTrue(cli(cohort, "status").get("globalAiRestricted").booleanValue())
            assertEquals(1, cli(cohort, "status").get("modelRestrictionCount").intValue())
            for ((file, original) in legacyJournal) assertArrayEquals(original, Files.readAllBytes(file))
            assertArrayEquals(envelope, Files.readAllBytes(artifact))
            assertEquals(304, read(endpoint, after.headers().firstValue("ETag").orElseThrow()).statusCode())
        }
    }

    private data class Cohort(val state: Path, val journal: Path, val configuration: Path) {
        fun properties(): List<String> = listOf(
            "--local.runtime-config-file=$configuration",
            "--local.ai-restriction-state-directory=$state",
            "--local.ai-restriction-journal-directory=$journal",
        )
    }

    private fun freshCohort(source: String = configuration()): Cohort {
        val root = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val directory = Files.createTempDirectory(root, "model-restriction-http-").toAbsolutePath()
        val configuration = directory.resolve("config.json")
        Files.writeString(configuration, source)
        return Cohort(directory.resolve("state"), directory.resolve("journal"), configuration)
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

    private fun read(endpoint: URI, condition: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10)).GET()
        if (condition != null) request.header("If-None-Match", condition)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun cli(cohort: Cohort, command: String, vararg extra: String): JsonNode {
        val result = LocalRestrictionOperatorProcess.await(
            LocalRestrictionOperatorProcess.start(cohort.state, cohort.journal, command, *extra),
        )
        assertEquals(0, result.exit, result.raw)
        return result.body
    }

    private fun disableModel(cohort: Cohort, operationId: String, id: String = "shared-id"): JsonNode =
        cli(cohort, "disable-model", "--operation-id", operationId, "--reason", "synthetic-model-rehearsal",
            "--provider", "ai_logic", "--family", "gemini", "--model-id", id)

    private fun assertUnavailable(response: HttpResponse<String>) {
        assertEquals(503, response.statusCode())
        assertTrue(response.headers().firstValue("ETag").isEmpty)
        assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty)
        assertEquals(mapper.readTree("""{"code":"POLICY_UNAVAILABLE","message":"Runtime configuration is unavailable."}"""),
            mapper.readTree(response.body()))
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun publicPolicy(source: String): JsonNode = (mapper.readTree(source) as ObjectNode).without("pollAfterSeconds")

    private fun configuration(revision: String = "synthetic-model-enabled-v1", targetEnabled: Boolean = true,
        targetId: String = "shared-id"): String =
        """{
          "schemaVersion":1,"revision":"$revision","pollAfterSeconds":60,
          "featureFlag":{
            "isAiTranslatorEnabled":true,"isLyricChoreographyEnabled":true,
            "aiTranslatorProviders":[
              {"isEnabled":true,"displayName":"Synthetic first display group","syntheticGroupNote":"retained",
               "translators":[
                 {"isEnabled":$targetEnabled,"provider":"ai_logic","family":"gemini","id":"$targetId","displayName":"Synthetic target one","description":"retained description","versionGate":{"minVersion":"1.0.0"}},
                 {"isEnabled":true,"provider":"cloud_function","family":"gemini","id":"shared-id","displayName":"Synthetic other provider"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gpt","id":"shared-id","displayName":"Synthetic other family"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"SHARED-id","displayName":"Synthetic different case"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"shared-id ","displayName":"Synthetic trailing space"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"","displayName":"Synthetic public empty ID"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"e\u0301-model","displayName":"Synthetic decomposed Unicode control"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"${"s".repeat(513)}","displayName":"Synthetic public ID beyond local operator bound"},
                 {"isEnabled":$targetEnabled,"provider":"ai_logic","family":"gemini","id":"$targetId","displayName":"Synthetic same-group duplicate"}
               ]},
              {"isEnabled":false,"displayName":"shared-id","translators":[
                 {"isEnabled":$targetEnabled,"provider":"ai_logic","family":"gemini","id":"$targetId","displayName":"Synthetic cross-group duplicate"},
                 {"isEnabled":true,"provider":"ai_logic","family":"gemini","id":"unrelated-id","displayName":"Synthetic untouched sibling"}
               ]}
            ]
          },
          "forceUpdateConfig":{"minimumVersionAndroid":"6.0.0","forceUpdate":false,"changelog":"Synthetic only."},
          "syntheticRetained":{"note":"unchanged nested public extension"}
        }"""
}
