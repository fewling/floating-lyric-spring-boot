package com.floating.lyrics.core

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.restriction.LocalBaselineIdentity
import com.floating.lyrics.core.restriction.LocalBaselineClearChange
import com.floating.lyrics.core.restriction.LocalJournalWriter
import java.io.IOException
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

class RuntimeConfigBaselineClearHttpTest {
    private val mapper = JsonMapper.builder().build()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Test
    fun `confirmed clear relaxes only its exact artifact while cached reads reflect each policy transition`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        val baselineBytes = Files.readAllBytes(cohort.artifact)
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertPolicy(before, configuration())
            val baselineTag = tag(before)
            disableModel(cohort, "synthetic-clear-model-1")
            val restricted = read(endpoint, baselineTag)
            assertPolicy(restricted, configuration(targetEnabled = false))
            val restrictedTag = tag(restricted)
            assertNotEquals(baselineTag, restrictedTag)

            val reconciliation = reconcile(cohort)
            clear(cohort, "synthetic-clear-1", "synthetic-clear-model-1", reconciliation)
            val cleared = read(endpoint, restrictedTag)
            assertPolicy(cleared, configuration())
            assertEquals(baselineTag, tag(cleared))
            assertNotModified(read(endpoint, baselineTag), baselineTag)
            assertPolicy(read(endpoint), configuration())
            assertFalse(cleared.body().contains("synthetic-clear-1"))
            assertFalse(cleared.body().contains(cohort.state.toString()))
            assertFalse(cleared.body().contains("artifactSha256"))
        }
        withServer(cohort.properties()) { endpoint -> assertPolicy(read(endpoint), configuration()) }
        assertArrayEquals(baselineBytes, Files.readAllBytes(cohort.artifact))
    }

    @Test
    fun `pending clear leaves cached policy restrictive until the same real operator retry is journal confirmed`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        disableModel(cohort, "synthetic-pending-clear-model")
        val reconciliation = reconcile(cohort)
        withServer(cohort.properties()) { endpoint ->
            val restricted = read(endpoint)
            assertPolicy(restricted, configuration(targetEnabled = false))
            val restrictedTag = tag(restricted)
            val failureStore = LocalAiRestrictionStore(cohort.state, cohort.journal,
                LocalJournalWriter { _, _ -> throw IOException("synthetic journal write failure") })
            val prepared = failureStore.clearForBaseline("synthetic-pending-clear", "synthetic-clear-rehearsal",
                LocalBaselineClearChange(
                    disableOperationId = "synthetic-pending-clear-model",
                    expectedStateSha256 = reconciliation.get("stateSha256").stringValue(),
                    baseline = LocalBaselineIdentity(cohort.artifactSha256, cohort.schemaSha256, cohort.sourceCommit),
                    proofCode = "synthetic-reviewed-baseline"))
            assertFalse(prepared.confirmed)
            assertEquals(null, prepared.receiptSha256)
            assertNotModified(read(endpoint, restrictedTag), restrictedTag)
            assertPolicy(read(endpoint), configuration(targetEnabled = false))

            val retry = clear(cohort, "synthetic-pending-clear", "synthetic-pending-clear-model", reconciliation)
            assertEquals(prepared.recordedAt, retry.get("recordedAt").stringValue())
            assertTrue(retry.has("journalReceipt"))
            assertFalse(retry.has("restricted"))
            val recovered = read(endpoint, restrictedTag)
            assertPolicy(recovered, configuration())
            assertNotModified(read(endpoint, tag(recovered)), tag(recovered))
            assertPolicy(read(endpoint), configuration())
            assertEquals(retry, clear(cohort, "synthetic-pending-clear", "synthetic-pending-clear-model", reconciliation))
        }
    }

    @Test
    fun `same policy in another artifact or raw fixture stays restricted and unreadable artifacts fail closed`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        disableModel(cohort, "synthetic-context-model")
        clear(cohort, "synthetic-context-clear", "synthetic-context-model", reconcile(cohort))
        // The policy bytes are identical; only the artifact's source identity differs.
        val other = artifactCohort(cohort.state, cohort.journal, cohort.configuration,
            cohort.artifact.resolveSibling("other-artifact.json"), configuration(), "d".repeat(40))
        withServer(other.properties()) { endpoint ->
            assertPolicy(read(endpoint), configuration(targetEnabled = false))
        }
        val rawProperties = listOf("--local.runtime-config-file=${cohort.configuration}",
            "--local.ai-restriction-state-directory=${cohort.state}",
            "--local.ai-restriction-journal-directory=${cohort.journal}")
        withServer(rawProperties) { endpoint ->
            assertPolicy(read(endpoint), configuration(targetEnabled = false))
        }
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertPolicy(before, configuration())
            val baselineTag = tag(before)
            val artifact = Files.readAllBytes(cohort.artifact)
            val review = reconcile(cohort)
            Files.delete(cohort.artifact)
            assertUnavailable(read(endpoint, baselineTag))
            assertUnavailable(read(endpoint, "*"))
            val attempt = LocalRestrictionOperatorProcess.await(
                LocalRestrictionOperatorProcess.start(cohort.state, cohort.journal, "clear-for-baseline",
                    *cohort.baselineOptions(), "--operation-id", "synthetic-unreadable-clear",
                    "--reason", "synthetic-clear-rehearsal", "--proof", "synthetic-reviewed-baseline",
                    "--disable-operation-id", "synthetic-context-model", "--expected-state-sha256",
                    review.get("stateSha256").stringValue()),
            )
            assertEquals(4, attempt.exit, attempt.raw)
            assertEquals("RESTRICTION_UNAVAILABLE", attempt.body.get("outcome").stringValue())
            Files.write(cohort.artifact, artifact)
            assertNotModified(read(endpoint, baselineTag), baselineTag)
            assertPolicy(read(endpoint), configuration())
            assertEquals(review, reconcile(cohort))
        }
    }

    @Test
    fun `confirmed clears cannot enable a baseline disabled model or global switch or add absent choreography`() {
        val baseline = mapper.readTree(configuration(targetEnabled = false, globalEnabled = false)) as ObjectNode
        (baseline.get("featureFlag") as ObjectNode).without("isLyricChoreographyEnabled")
        val source = baseline.toString()
        val cohort = freshCohort(source)
        cli(cohort, "initialize-synthetic")
        withServer(cohort.properties()) { endpoint ->
            val before = read(endpoint)
            assertPolicy(before, source)
            val baselineTag = tag(before)
            cli(cohort, "disable-ai", "--operation-id", "synthetic-disabled-global",
                "--reason", "synthetic-clear-rehearsal")
            clear(cohort, "synthetic-disabled-global-clear", "synthetic-disabled-global", reconcile(cohort))
            disableModel(cohort, "synthetic-disabled-model")
            clear(cohort, "synthetic-disabled-model-clear", "synthetic-disabled-model", reconcile(cohort))
            assertNotModified(read(endpoint, baselineTag), baselineTag)
            val after = read(endpoint)
            assertPolicy(after, source)
            assertEquals(before.body(), after.body())
            assertFalse(mapper.readTree(after.body()).get("featureFlag").has("isLyricChoreographyEnabled"))
            assertFalse(reconcile(cohort).get("restricted").booleanValue())
        }
    }

    @Test
    fun `clearing one disable retains independent same model and later global restrictions`() {
        val cohort = freshCohort()
        cli(cohort, "initialize-synthetic")
        disableModel(cohort, "synthetic-compose-model-1")
        disableModel(cohort, "synthetic-compose-model-2")
        withServer(cohort.properties()) { endpoint ->
            val restricted = read(endpoint)
            assertPolicy(restricted, configuration(targetEnabled = false))
            val restrictedTag = tag(restricted)
            clear(cohort, "synthetic-compose-clear-1", "synthetic-compose-model-1", reconcile(cohort))
            assertNotModified(read(endpoint, restrictedTag), restrictedTag)
            assertPolicy(read(endpoint), configuration(targetEnabled = false))
            val secondReview = reconcile(cohort)
            val secondClear = clear(cohort, "synthetic-compose-clear-2", "synthetic-compose-model-2", secondReview)
            assertPolicy(read(endpoint, restrictedTag), configuration())
            cli(cohort, "disable-ai", "--operation-id", "synthetic-compose-global",
                "--reason", "synthetic-clear-rehearsal")
            val global = read(endpoint)
            assertPolicy(global, configuration(globalEnabled = false, choreography = false))
            assertEquals(secondClear, clear(cohort, "synthetic-compose-clear-2", "synthetic-compose-model-2", secondReview))
            assertNotModified(read(endpoint, tag(global)), tag(global))
            assertPolicy(read(endpoint), configuration(globalEnabled = false, choreography = false))
            disableModel(cohort, "synthetic-compose-model-3")
            assertPolicy(read(endpoint), configuration(targetEnabled = false, globalEnabled = false, choreography = false))
            clear(cohort, "synthetic-compose-clear-global", "synthetic-compose-global", reconcile(cohort))
            val remainingModel = read(endpoint)
            assertPolicy(remainingModel, configuration(targetEnabled = false))
            assertNotModified(read(endpoint, tag(remainingModel)), tag(remainingModel))
            assertPolicy(read(endpoint), configuration(targetEnabled = false))
        }
    }

    @Test
    fun `genuine format one and later model receipts remain unchanged when a clear selects format three`() {
        val cohort = freshCohort()
        val legacy = Path.of(checkNotNull(javaClass.getResource("/restriction/v1/global")).toURI())
        Files.walk(legacy).use { entries ->
            entries.forEach { source ->
                val relative = legacy.relativize(source)
                val destination = cohort.configuration.parent.resolve(relative.toString())
                if (Files.isDirectory(source)) Files.createDirectories(destination) else Files.copy(source, destination)
            }
        }
        val oldJournals = Files.list(cohort.journal).use { entries -> entries.toList().associateWith(Files::readAllBytes) }
        val artifact = Files.readAllBytes(cohort.artifact)
        disableModel(cohort, "synthetic-legacy-clear-model")
        val modelJournals = Files.list(cohort.journal).use { entries -> entries.toList().associateWith(Files::readAllBytes) }
        withServer(cohort.properties()) { endpoint ->
            assertPolicy(read(endpoint), configuration(targetEnabled = false, globalEnabled = false, choreography = false))
            clear(cohort, "synthetic-legacy-clear-global", "synthetic-legacy-global-001", reconcile(cohort))
            val clearedGlobal = read(endpoint)
            assertPolicy(clearedGlobal, configuration(targetEnabled = false))
            assertNotModified(read(endpoint, tag(clearedGlobal)), tag(clearedGlobal))
            clear(cohort, "synthetic-legacy-clear-model-op", "synthetic-legacy-clear-model", reconcile(cohort))
            assertPolicy(read(endpoint), configuration())
            val replay = cli(cohort, "disable-ai", "--operation-id", "synthetic-legacy-global-001",
                "--reason", "synthetic-upgrade-fixture")
            assertEquals("CONFIRMED_LOCAL", replay.get("outcome").stringValue())
            assertPolicy(read(endpoint), configuration())
        }
        for ((file, bytes) in oldJournals) assertArrayEquals(bytes, Files.readAllBytes(file))
        for ((file, bytes) in modelJournals) assertArrayEquals(bytes, Files.readAllBytes(file))
        assertArrayEquals(artifact, Files.readAllBytes(cohort.artifact))
    }

    private data class Cohort(
        val state: Path,
        val journal: Path,
        val configuration: Path,
        val artifact: Path,
        val artifactSha256: String,
        val schemaSha256: String,
        val sourceCommit: String,
    ) {
        fun properties(): List<String> = listOf(
            "--local.runtime-config-artifact=$artifact",
            "--local.runtime-config-artifact-sha256=$artifactSha256",
            "--local.runtime-config-schema-sha256=$schemaSha256",
            "--local.ai-restriction-state-directory=$state",
            "--local.ai-restriction-journal-directory=$journal",
        )

        fun baselineOptions(): Array<String> = arrayOf(
            "--baseline-artifact", artifact.toString(),
            "--baseline-artifact-sha256", artifactSha256,
            "--baseline-schema-sha256", schemaSha256,
            "--baseline-source-commit", sourceCommit,
        )
    }

    private fun freshCohort(source: String = configuration()): Cohort {
        val root = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val directory = Files.createTempDirectory(root, "baseline-clear-http-").toAbsolutePath()
        val configuration = directory.resolve("config.json")
        Files.writeString(configuration, source)
        return artifactCohort(directory.resolve("state"), directory.resolve("journal"), configuration,
            directory.resolve("artifact.json"), source)
    }

    private fun artifactCohort(state: Path, journal: Path, configuration: Path, artifact: Path,
        source: String, sourceCommit: String = "a".repeat(40)): Cohort {
        val bytes = source.toByteArray(Charsets.UTF_8)
        val schemaDigest = "c".repeat(64)
        // Synthetic commits exercise local identity/pin handling, not Git provenance.
        val envelope = """{"formatVersion":1,"source":{"commit":"$sourceCommit","path":"config/synthetic.json","sha256":"${sha256(bytes)}"},"schema":{"commit":"${"b".repeat(40)}","path":"dtos/runtime_config.yaml","definition":"RuntimeConfigResponseDTO","sha256":"$schemaDigest"},"configurationBase64":"${Base64.getEncoder().encodeToString(bytes)}"}"""
            .toByteArray(Charsets.UTF_8)
        Files.write(artifact, envelope)
        return Cohort(state, journal, configuration, artifact, sha256(envelope), schemaDigest, sourceCommit)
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

    private fun disableModel(cohort: Cohort, operationId: String): JsonNode =
        cli(cohort, "disable-model", "--operation-id", operationId, "--reason", "synthetic-clear-rehearsal",
            "--provider", "ai_logic", "--family", "gemini", "--model-id", "synthetic-model")

    private fun reconcile(cohort: Cohort): JsonNode = cli(cohort, "reconcile", *cohort.baselineOptions())

    private fun clear(cohort: Cohort, operationId: String, disableOperationId: String, reconciliation: JsonNode): JsonNode =
        cli(cohort, "clear-for-baseline", *cohort.baselineOptions(), "--operation-id", operationId,
            "--reason", "synthetic-clear-rehearsal", "--proof", "synthetic-reviewed-baseline",
            "--disable-operation-id", disableOperationId,
            "--expected-state-sha256", reconciliation.get("stateSha256").stringValue())

    private fun assertPolicy(response: HttpResponse<String>, source: String) {
        assertEquals(200, response.statusCode())
        assertEquals(publicPolicy(source), mapper.readTree(response.body()))
        assertEquals("60", response.headers().firstValue("Configuration-Refresh-After").orElseThrow())
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
    }

    private fun tag(response: HttpResponse<String>): String = response.headers().firstValue("ETag").orElseThrow()

    private fun assertNotModified(response: HttpResponse<String>, expectedTag: String) {
        assertEquals(304, response.statusCode())
        assertEquals("", response.body())
        assertEquals(expectedTag, tag(response))
        assertEquals("60", response.headers().firstValue("Configuration-Refresh-After").orElseThrow())
    }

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

    private fun configuration(targetEnabled: Boolean = true, globalEnabled: Boolean = true,
        choreography: Boolean = true, revision: String = "synthetic-clear-v1"): String =
        """{
          "schemaVersion":1,"revision":"$revision","pollAfterSeconds":60,
          "featureFlag":{
            "isAiTranslatorEnabled":$globalEnabled,"isLyricChoreographyEnabled":$choreography,
            "aiTranslatorProviders":[{"isEnabled":true,"displayName":"Synthetic group","translators":[
              {"isEnabled":$targetEnabled,"provider":"ai_logic","family":"gemini","id":"synthetic-model","displayName":"Synthetic target"},
              {"isEnabled":true,"provider":"cloud_function","family":"gemini","id":"synthetic-model","displayName":"Synthetic other provider"},
              {"isEnabled":true,"provider":"ai_logic","family":"gpt","id":"synthetic-model","displayName":"Synthetic other family"}
            ]}]
          },
          "forceUpdateConfig":{"minimumVersionAndroid":"6.0.0","forceUpdate":false,"changelog":"Synthetic only."},
          "syntheticRetained":{"note":"unchanged public extension"}
        }"""
}
