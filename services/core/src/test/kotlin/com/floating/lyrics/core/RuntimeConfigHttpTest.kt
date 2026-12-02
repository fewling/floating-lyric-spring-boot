package com.floating.lyrics.core

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.json.JsonMapper

class RuntimeConfigHttpTest {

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
            val body = JsonMapper.builder().build().readTree(response.body())
            assertEquals(1, body.get("schemaVersion").intValue())
            assertEquals("local-synthetic-v1", body.get("revision").stringValue())
            assertFalse(body.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
            assertEquals(0, body.get("featureFlag").get("aiTranslatorProviders").size())
            assertFalse(body.get("forceUpdateConfig").get("forceUpdate").booleanValue())
        }
    }
}
