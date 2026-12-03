package com.floating.lyrics.core

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.json.JsonMapper

class RuntimeConfigHttpTest {

    @Test
    fun `polling metadata accepts exact bounded integers and rejects invalid authority before conditional reads`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "polling-validation-").resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val endpoint = URI("http://127.0.0.1:$port/v1/config")
            val client = HttpClient.newHttpClient()
            fun read(validator: String? = null): HttpResponse<String> {
                val request = HttpRequest.newBuilder(endpoint).GET()
                if (validator != null) request.header("If-None-Match", validator)
                return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
            val initial = read()
            val validator = initial.headers().firstValue("ETag").orElseThrow()
            for ((number, header) in mapOf("30" to "30", "300" to "300", "60.0" to "60", "6e1" to "60")) {
                Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":$number,"))
                val accepted = read(validator)
                assertEquals(304, accepted.statusCode(), number)
                assertEquals("", accepted.body(), number)
                assertEquals(header, accepted.headers().firstValue("Configuration-Refresh-After").orElse(""), number)
                assertEquals(validator, accepted.headers().firstValue("ETag").orElseThrow(), number)
            }
            for (value in listOf(
                "29", "301", "-1", "0", "9223372036854775808", "1e100",
                "null", "true", "false", "\"60\"", "60.5", "60.0000000000000000000000001",
                "59.9999999999999999999999999", "[]", "{}",
            )) {
                Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":$value,"))
                for (condition in listOf(validator, "*")) {
                    val rejected = read(condition)
                    assertEquals(503, rejected.statusCode(), "$value / $condition")
                    assertTrue(rejected.headers().firstValue("ETag").isEmpty, value)
                    assertTrue(rejected.headers().firstValue("Configuration-Refresh-After").isEmpty, value)
                    val error = JsonMapper.builder().build().readTree(rejected.body())
                    assertEquals("POLICY_UNAVAILABLE", error.get("code").stringValue(), value)
                    assertEquals("Runtime configuration is unavailable.", error.get("message").stringValue(), value)
                    assertFalse(rejected.body().contains(fixture.toString()), value)
                }
            }
            Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":60,"))
            val recovered = read(validator)
            assertEquals(304, recovered.statusCode())
            assertEquals("60", recovered.headers().firstValue("Configuration-Refresh-After").orElse(""))
            assertEquals(validator, recovered.headers().firstValue("ETag").orElseThrow())
        }
    }

    @Test
    fun `cadence-only source changes preserve policy bytes and conditional validators`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "polling-").resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val endpoint = URI("http://127.0.0.1:$port/v1/config")
            val client = HttpClient.newHttpClient()
            fun read(validator: String? = null): HttpResponse<String> {
                val request = HttpRequest.newBuilder(endpoint).GET()
                if (validator != null) request.header("If-None-Match", validator)
                return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
            val initial = read()
            assertEquals(200, initial.statusCode())
            assertEquals("300", initial.headers().firstValue("Configuration-Refresh-After").orElse(""))
            val validator = initial.headers().firstValue("ETag").orElseThrow()

            Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":60,"))
            val faster = read()
            assertEquals(200, faster.statusCode())
            assertEquals("60", faster.headers().firstValue("Configuration-Refresh-After").orElse(""))
            assertEquals(initial.body(), faster.body())
            assertEquals(validator, faster.headers().firstValue("ETag").orElseThrow())
            assertFalse(JsonMapper.builder().build().readTree(faster.body()).has("pollAfterSeconds"))
            for (condition in listOf(validator, "W/$validator", "\"different\", W/$validator", "*")) {
                val unchanged = read(condition)
                assertEquals(304, unchanged.statusCode(), condition)
                assertEquals("", unchanged.body(), condition)
                assertEquals(validator, unchanged.headers().firstValue("ETag").orElseThrow(), condition)
                assertEquals("no-cache", unchanged.headers().firstValue("Cache-Control").orElse(""), condition)
                assertEquals("60", unchanged.headers().firstValue("Configuration-Refresh-After").orElse(""), condition)
            }

            Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":30,"))
            val changedCadence = read(validator)
            assertEquals(304, changedCadence.statusCode())
            assertEquals("30", changedCadence.headers().firstValue("Configuration-Refresh-After").orElse(""))
            Files.writeString(fixture, original)
            val defaultRestored = read(validator)
            assertEquals(304, defaultRestored.statusCode())
            assertEquals("300", defaultRestored.headers().firstValue("Configuration-Refresh-After").orElse(""))
        }
    }

    @Test
    fun `schema version one accepts equivalent JSON number forms without rounding fractions`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "numeric-schema-").resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/config"))
                .header("If-None-Match", "*").GET().build()
            val client = HttpClient.newHttpClient()
            for (version in listOf("1.0", "1e0")) {
                Files.writeString(fixture, original.replace("\"schemaVersion\": 1", "\"schemaVersion\": $version"))
                assertEquals(304, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), version)
            }
            for (version in listOf("1.0000000000000000000000001", "0.9999999999999999999999999", "1.5", "2", "true", "\"1\"")) {
                Files.writeString(fixture, original.replace("\"schemaVersion\": 1", "\"schemaVersion\": $version"))
                assertEquals(503, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), version)
            }
        }
    }

    @Test
    fun `conditional reads track the entire selected representation and support GET validators`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "representation-").resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val endpoint = URI("http://127.0.0.1:$port/v1/config")
            val client = HttpClient.newHttpClient()
            fun read(validator: String? = null): HttpResponse<String> {
                val request = HttpRequest.newBuilder(endpoint).GET()
                if (validator != null) request.header("If-None-Match", validator)
                return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
            val initial = read()
            assertEquals(200, initial.statusCode())
            val validator = initial.headers().firstValue("ETag").orElseThrow()
            for (condition in listOf(validator, "W/$validator", "\"different\", W/$validator", "*")) {
                val unchanged = read(condition)
                assertEquals(304, unchanged.statusCode(), condition)
                assertEquals("", unchanged.body(), condition)
                assertEquals(validator, unchanged.headers().firstValue("ETag").orElseThrow(), condition)
                assertEquals("no-cache", unchanged.headers().firstValue("Cache-Control").orElseThrow(), condition)
            }
            val unrelated = read("\"different\"")
            assertEquals(200, unrelated.statusCode())
            assertEquals(initial.body(), unrelated.body())

            // An operator revision alone is not a validator: effective flags
            // can differ while the revision remains unchanged.
            Files.writeString(fixture, original.replace("\"isAiTranslatorEnabled\": false", "\"isAiTranslatorEnabled\": true"))
            val changed = read(validator)
            assertEquals(200, changed.statusCode())
            val changedValidator = changed.headers().firstValue("ETag").orElseThrow()
            assertNotEquals(validator, changedValidator)
            val changedBody = JsonMapper.builder().build().readTree(changed.body())
            assertEquals("local-synthetic-v1", changedBody.get("revision").stringValue())
            assertTrue(changedBody.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertEquals(304, read(changedValidator).statusCode())

            Files.delete(fixture)
            for (condition in listOf(validator, changedValidator, "*")) {
                val unavailable = read(condition)
                assertEquals(503, unavailable.statusCode(), condition)
                assertTrue(unavailable.headers().firstValue("ETag").isEmpty, condition)
                assertFalse(unavailable.body().contains(fixture.toString()))
            }
            Files.writeString(fixture, original)
            val rollback = read(changedValidator)
            assertEquals(200, rollback.statusCode())
            assertEquals(initial.body(), rollback.body())
            assertEquals(validator, rollback.headers().firstValue("ETag").orElseThrow())
            assertEquals(304, read(validator).statusCode())
        }
    }

    @Test
    fun `incompatible source values cannot produce a successful conditional response`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "schema-").resolve("config.json").toAbsolutePath()
        val valid = """
            {"pollAfterSeconds":60,"schemaVersion":1,"revision":"schema-fixture-v1","featureFlag":{
                "isAiTranslatorEnabled":false,"isLyricChoreographyEnabled":false,
                "aiTranslatorProviders":[{"isEnabled":false,"displayName":"Fixture","translators":[{
                    "isEnabled":false,"provider":"ai_logic","family":"gemini","id":"local-only",
                    "displayName":"Synthetic","description":"not a provider call"}],
                    "versionGate":{"minVersion":"6.0.0","excludedVersions":[]}}]},
                "forceUpdateConfig":{"minimumVersionAndroid":"6.0.0","forceUpdate":false,"changelog":"Fixture"}}
        """.trimIndent()
        Files.writeString(fixture, valid)
        val invalid = linkedMapOf(
            "overflowed schema version" to valid.replace("\"schemaVersion\":1", "\"schemaVersion\":4294967297"),
            "unsupported schema" to valid.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            "non-integer schema" to valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1.5"),
            "string schema" to valid.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            "empty revision" to valid.replace("schema-fixture-v1", ""),
            "invalid revision characters" to valid.replace("schema-fixture-v1", "invalid/revision"),
            "overlong revision" to valid.replace("schema-fixture-v1", "a".repeat(129)),
            "missing feature flag" to """{"schemaVersion":1,"revision":"valid-v1"}""",
            "null enabled flag" to valid.replace("\"isAiTranslatorEnabled\":false", "\"isAiTranslatorEnabled\":null"),
            "null optional flag" to valid.replace("\"isLyricChoreographyEnabled\":false", "\"isLyricChoreographyEnabled\":null"),
            "invalid provider flag" to valid.replace("\"isEnabled\":false", "\"isEnabled\":\"false\""),
            "unknown provider" to valid.replace("\"ai_logic\"", "\"unknown_provider\""),
            "unknown family" to valid.replace("\"gemini\"", "\"unknown_family\""),
            "null optional description" to valid.replace("\"description\":\"not a provider call\"", "\"description\":null"),
            "non-string excluded version" to valid.replace("\"excludedVersions\":[]", "\"excludedVersions\":[42]"),
            "null minimum app version" to valid.replace("\"minimumVersionAndroid\":\"6.0.0\"", "\"minimumVersionAndroid\":null"),
            "invalid force update flag" to valid.replace("\"forceUpdate\":false", "\"forceUpdate\":\"false\""),
            "non-object source" to "[]",
            "malformed source" to "{",
            "empty source" to "",
        )
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/config"))
                .header("If-None-Match", "*").GET().build()
            val client = HttpClient.newHttpClient()
            assertEquals(304, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), "Valid nested source")
            for ((reason, payload) in invalid) {
                Files.writeString(fixture, payload)
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(503, response.statusCode(), reason)
                assertEquals("POLICY_UNAVAILABLE", JsonMapper.builder().build().readTree(response.body()).get("code").stringValue(), reason)
                assertTrue(response.headers().firstValue("ETag").isEmpty, reason)
                assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty, reason)
            }
            Files.writeString(fixture, valid)
            assertEquals(304, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), "Valid recovery")
        }
    }

    @Test
    fun `a conditional read validates current policy before confirming an old snapshot`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "conditional-recovery-")
            .resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val endpoint = URI("http://127.0.0.1:$port/v1/config")
            val client = HttpClient.newHttpClient()
            val initial = client.send(HttpRequest.newBuilder(endpoint).GET().build(), HttpResponse.BodyHandlers.ofString())
            val validator = initial.headers().firstValue("ETag").orElseThrow()

            // A wildcard must not turn a parseable but schema-invalid source
            // into confirmation that a client may keep using an old policy.
            Files.writeString(fixture, original.replace("\"isAiTranslatorEnabled\": false", "\"isAiTranslatorEnabled\": null"))
            val unavailable = client.send(
                HttpRequest.newBuilder(endpoint).header("If-None-Match", "*").GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(503, unavailable.statusCode())
            assertEquals("POLICY_UNAVAILABLE", JsonMapper.builder().build().readTree(unavailable.body()).get("code").stringValue())
            assertTrue(unavailable.headers().firstValue("ETag").isEmpty)
            assertTrue(unavailable.headers().firstValue("Configuration-Refresh-After").isEmpty)

            Files.writeString(fixture, original)
            val recovered = client.send(
                HttpRequest.newBuilder(endpoint).header("If-None-Match", validator).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(304, recovered.statusCode())
            assertEquals("", recovered.body())
            assertEquals(validator, recovered.headers().firstValue("ETag").orElseThrow())
        }
    }

    @Test
    fun `matching configuration validator returns no representation body`() {
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--spring.profiles.active=local-fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val endpoint = URI("http://127.0.0.1:$port/v1/config")
            val client = HttpClient.newHttpClient()
            val initial = client.send(
                HttpRequest.newBuilder(endpoint).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, initial.statusCode())
            val validator = initial.headers().firstValue("ETag").orElse("")
            assertTrue(Regex("\"[0-9a-f]{64}\"").matches(validator), "Expected one strong SHA-256 validator")
            assertEquals("no-cache", initial.headers().firstValue("Cache-Control").orElse(""))

            val unchanged = client.send(
                HttpRequest.newBuilder(endpoint).header("If-None-Match", validator).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(304, unchanged.statusCode())
            assertEquals("", unchanged.body())
            assertEquals(validator, unchanged.headers().firstValue("ETag").orElse(""))
            assertEquals("no-cache", unchanged.headers().firstValue("Cache-Control").orElse(""))
        }
    }

    @Test
    fun `missing local file fails safely and a later repair is read without restarting`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "recovery-").resolve("config.json").toAbsolutePath()
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--spring.profiles.active=local-fixture",
            "--local.runtime-config-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/config")).GET().build()
            val client = HttpClient.newHttpClient()
            val unavailable = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(503, unavailable.statusCode())
            val mapper = JsonMapper.builder().build()
            assertEquals("POLICY_UNAVAILABLE", mapper.readTree(unavailable.body()).get("code").stringValue())
            assertFalse(unavailable.body().contains(fixture.toString()))

            val restored = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
                .use { it.readAllBytes().toString(Charsets.UTF_8) }
                .replace("local-synthetic-v1", "local-synthetic-recovered-v2")
            Files.writeString(fixture, restored)
            val recovered = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, recovered.statusCode())
            assertEquals("local-synthetic-recovered-v2", mapper.readTree(recovered.body()).get("revision").stringValue())
        }
    }

    @Test
    fun `unconfigured storage returns a safe unavailable response rather than a fixture`() {
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--spring.profiles.active=unconfigured",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            assertEquals(503, response.statusCode())
            assertTrue(response.headers().firstValue("ETag").isEmpty)
            assertTrue(response.headers().firstValue("Configuration-Refresh-After").isEmpty)
            val body = JsonMapper.builder().build().readTree(response.body())
            assertEquals("POLICY_UNAVAILABLE", body.get("code").stringValue())
            assertEquals("Runtime configuration is unavailable.", body.get("message").stringValue())
            assertFalse(response.body().contains("local-synthetic-v1"))
        }
    }

    @Test
    fun `local fixture is read through the public configuration endpoint`() {
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--spring.profiles.active=local-fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            val response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            assertEquals(200, response.statusCode())
            assertEquals("300", response.headers().firstValue("Configuration-Refresh-After").orElse(""))
            val body = JsonMapper.builder().build().readTree(response.body())
            assertEquals(1, body.get("schemaVersion").intValue())
            assertEquals("local-synthetic-v1", body.get("revision").stringValue())
            assertFalse(body.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertEquals(0, body.get("featureFlag").get("aiTranslatorProviders").size())
            assertFalse(body.get("forceUpdateConfig").get("forceUpdate").booleanValue())
        }
    }
}
