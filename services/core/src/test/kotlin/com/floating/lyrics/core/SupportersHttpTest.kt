package com.floating.lyrics.core

import java.net.URI
import java.net.URLEncoder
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

/** Real public HTTP; no controller, persistence or servlet collaborators are mocked. */
class SupportersHttpTest {

    @Test
    fun `conditional pages validate current source before weak list and wildcard matching and accept cadence changes`() {
        val original = representative()
        withCatalog(original) { fixture, endpoint ->
            val first = read(endpoint)
            assertEquals(200, first.statusCode())
            val tag = first.headers().firstValue("ETag").orElseThrow()
            for (condition in listOf(tag, "W/$tag", "\"different\", W/$tag", "*")) {
                val notModified = read(endpoint, validator = condition)
                assertEquals(304, notModified.statusCode(), condition)
                assertEquals("", notModified.body())
                assertEquals(tag, notModified.headers().firstValue("ETag").orElseThrow())
                assertEquals("300", notModified.headers().firstValue("Supporters-Refresh-After").orElseThrow())
            }
            Files.writeString(fixture, original.replace("\"pollAfterSeconds\": 300", "\"pollAfterSeconds\": 60"))
            val changedCadence = read(endpoint, validator = tag)
            assertEquals(304, changedCadence.statusCode())
            assertEquals(tag, changedCadence.headers().firstValue("ETag").orElseThrow())
            assertEquals("60", changedCadence.headers().firstValue("Supporters-Refresh-After").orElseThrow())
            Files.writeString(fixture, "{\"schemaVersion\":1,\"items\":[{\"platform\":\"afdian\"}]}")
            assertError(read(endpoint, validator = tag), 503, "SUPPORTERS_UNAVAILABLE")
            assertError(read(endpoint, validator = "*"), 503, "SUPPORTERS_UNAVAILABLE")
            Files.delete(fixture)
            assertError(read(endpoint, validator = tag), 503, "SUPPORTERS_UNAVAILABLE")
            Files.writeString(fixture, original)
            assertEquals(first.body(), read(endpoint).body())
        }
    }

    @Test
    fun `public page envelope and expanded catalog each respect receiver byte bounds before conditional success`() {
        val maxBytes = 1_048_576
        // The source fits exactly, but even one public page needs its revision/cursor envelope.
        val one = """{"schemaVersion":1,"items":[{"platform":"kofi","id":"bounded","supportedAt":"2026-01-01T00:00:00Z","displayName":"PADDING"}]}"""
        val oneFull = one.replace("PADDING", "x".repeat(maxBytes - one.toByteArray().size + "PADDING".length))
        assertEquals(maxBytes, oneFull.toByteArray().size)
        withCatalog(oneFull) { fixture, endpoint ->
            assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
            assertError(read(endpoint, validator = "*"), 503, "SUPPORTERS_UNAVAILABLE")
            Files.writeString(fixture, "{\"schemaVersion\":1,\"items\":[]}")
            assertEquals(200, read(endpoint).statusCode())
        }
        // Two compact exact integer exponents expand enough to exceed the complete catalog bound.
        // limit=1 must not hide the oversized complete projection behind a small first page.
        val record = """{"platform":"afdian","userId":"KEY","tier":"tier","rank":1e18,"supporterSince":"2026-01-01T00:00:00Z","lastSupportAt":"2026-01-01T00:00:00Z","active":true,"displayName":"PADDING"}"""
        val two = """{"schemaVersion":1,"items":[${record.replace("KEY", "a")},${record.replace("KEY", "b").replace("PADDING", "")}]}"""
        val twoFull = two.replace("PADDING", "x".repeat(maxBytes - two.toByteArray().size + "PADDING".length))
        assertEquals(maxBytes, twoFull.toByteArray().size)
        withCatalog(twoFull) { _, endpoint ->
            assertError(read(endpoint, "limit=1"), 503, "SUPPORTERS_UNAVAILABLE")
            assertError(read(endpoint, "limit=1", "*"), 503, "SUPPORTERS_UNAVAILABLE")
        }
    }

    @Test
    fun `malformed known records and unsupported persisted sources fail closed without losing legitimate recovery`() {
        val original = representative()
        val invalidSources = listOf(
            "{\"schemaVersion\":1,\"items\":[]}{\"items\":[]}",
            "{\"schemaVersion\":1,\"schemaVersion\":1,\"items\":[]}",
            original.replace("\"rank\": 24", "\"rank\": 24.000000000000000001"),
            original.replace("\"rank\": 24", "\"rank\": 9223372036854775808"),
            original.replace("\"rank\": 24", "\"rank\": true"),
            original.replace("\"active\": false", "\"active\": \"false\""),
            original.replace("2026-03-04T05:06:07Z", "2026-02-30T05:06:07Z"),
            original.replace("2026-03-04T05:06:07Z", "2026-03-04T05:06:07.1234567Z"),
            original.replace("2026-03-04T05:06:07Z", "2026-03-04T05:06:07+08:00"),
            original.replace("\"platform\": \"kofi\"", "\"platform\": \"unknown\""),
            "{\"schemaVersion\":1,\"items\":[],\"pollAfterSeconds\":29}",
            "{\"schemaVersion\":1,\"items\":[],\"pollAfterSeconds\":300.000000000000000001}",
        )
        withCatalog(original) { fixture, endpoint ->
            val expected = read(endpoint).body()
            for (source in invalidSources) {
                assertNotEquals(original, source, "The test must actually corrupt a public field")
                Files.writeString(fixture, source)
                assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
            }
            Files.write(fixture, byteArrayOf(0xc3.toByte(), 0x28))
            assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
            Files.writeString(fixture, original)
            assertEquals(expected, read(endpoint).body())
            Files.writeString(fixture, "{\"schemaVersion\":1e0,\"items\":[],\"pollAfterSeconds\":6e1}")
            val empty = read(endpoint)
            assertEquals(200, empty.statusCode())
            assertEquals(0, mapper.readTree(empty.body()).get("items").size())
            assertEquals("60", empty.headers().firstValue("Supporters-Refresh-After").orElseThrow())
        }
        withCatalog(original, "non-local") { _, endpoint ->
            assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
        }
    }

    @Test
    fun `invalid page selection rejects opaque cursor corruption and repeated parameters without successful partial output`() {
        withCatalog(representative()) { _, endpoint ->
            for (query in listOf("limit=0", "limit=101", "limit=1.0", "limit=-1", "limit=1&limit=1",
                "cursor=", "cursor=not-a-supported-cursor", "cursor=a&cursor=b", "cursor=${"x".repeat(4097)}")) {
                assertError(read(endpoint, query, "*"), 400, "INVALID_SUPPORTERS_REQUEST")
            }
        }
    }

    @Test
    fun `public ordering preserves historical recurring recognition anonymous names and exact key tie breaks`() {
        val source = checkNotNull(javaClass.getResourceAsStream("/supporters/ordering.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        withCatalog(source) { fixture, endpoint ->
            val response = read(endpoint)
            assertEquals(200, response.statusCode())
            val items = mapper.readTree(response.body()).get("items").toList()
            assertEquals(listOf("synthetic-afdian-current", "synthetic-afdian-history", "synthetic-tie-a",
                "synthetic-tie-b", "synthetic-kofi-new", "synthetic-kofi-old"), items.map {
                if (it.get("platform").stringValue() == "afdian") it.get("userId").stringValue() else it.get("id").stringValue()
            })
            assertFalse(items[1].get("active").booleanValue())
            assertTrue(items[1].get("displayName").isNull)
            assertEquals("", items[4].get("displayName").stringValue())
            assertFalse(response.body().contains("synthetic-private-amount"))
            assertFalse(response.body().contains("synthetic-not-an-account-link"))
            // Same exact provider key is a duplicate, never a silently dropped row.
            Files.writeString(fixture, source.replace("synthetic-tie-b", "synthetic-tie-a"))
            assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
            Files.writeString(fixture, " ".repeat(1_048_577))
            assertError(read(endpoint), 503, "SUPPORTERS_UNAVAILABLE")
            Files.writeString(fixture, source)
            assertEquals(response.body(), read(endpoint).body())
        }
    }

    @Test
    fun `public pages bind cursor to complete recognition revision and selected limit without mixing snapshots`() {
        val original = representative()
        withCatalog(original) { fixture, endpoint ->
            val first = read(endpoint, "limit=1")
            assertEquals(200, first.statusCode())
            val firstBody = mapper.readTree(first.body())
            assertEquals(1, firstBody.get("items").size())
            assertEquals("synthetic-afdian-lapsed", firstBody.get("items").get(0).get("userId").stringValue())
            val revision = firstBody.get("revision").stringValue()
            val cursor = firstBody.get("nextCursor").stringValue()
            assertTrue(cursor.isNotEmpty() && cursor.length <= 4096)
            val nextQuery = "limit=1&cursor=${URLEncoder.encode(cursor, Charsets.UTF_8)}"
            val second = read(endpoint, nextQuery)
            assertEquals(200, second.statusCode())
            val secondBody = mapper.readTree(second.body())
            assertEquals(revision, secondBody.get("revision").stringValue())
            assertEquals(1, secondBody.get("items").size())
            assertEquals("synthetic-kofi-anonymous", secondBody.get("items").get(0).get("id").stringValue())
            assertTrue(secondBody.get("nextCursor").isNull)
            assertNotEquals(first.headers().firstValue("ETag"), second.headers().firstValue("ETag"))
            assertEquals(200, read(endpoint, nextQuery, first.headers().firstValue("ETag").orElseThrow()).statusCode())

            val complete = read(endpoint)
            val sameTerminal = read(endpoint, "limit=100")
            assertEquals(2, mapper.readTree(complete.body()).get("items").size())
            assertEquals(revision, mapper.readTree(complete.body()).get("revision").stringValue())
            assertEquals(complete.body(), sameTerminal.body())
            assertEquals(complete.headers().firstValue("ETag"), sameTerminal.headers().firstValue("ETag"))
            assertError(read(endpoint, "limit=2&cursor=${URLEncoder.encode(cursor, Charsets.UTF_8)}"), 400,
                "INVALID_SUPPORTERS_REQUEST")

            Files.writeString(fixture, original.replace("private-synthetic-marker", "different-private-marker"))
            assertEquals(second.body(), read(endpoint, nextQuery).body(), "Private-only changes cannot alter the public snapshot")
            Files.writeString(fixture, original.replace("\"displayName\": null", "\"displayName\": \"Synthetic renamed supporter\""))
            assertError(read(endpoint, nextQuery, first.headers().firstValue("ETag").orElseThrow()), 400,
                "INVALID_SUPPORTERS_REQUEST")
            val replacement = read(endpoint, "limit=1")
            assertNotEquals(revision, mapper.readTree(replacement.body()).get("revision").stringValue())
            Files.writeString(fixture, original)
            assertEquals(second.body(), read(endpoint, nextQuery).body(), "A later legitimate retry recovers the exact snapshot")
        }
    }

    @Test
    fun `signed out caller reads persisted synthetic recognition through the public supporter endpoint`() {
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-supporters-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "public-read-").resolve("supporters.json").toAbsolutePath()
        val source = checkNotNull(javaClass.getResourceAsStream("/supporters/representative.json"))
            .use { it.readAllBytes() }
        Files.write(fixture, source)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-fixture",
            "--local.supporters-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            // No bearer token, login cookie, app UUID or application API key.
            val response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/supporters")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            assertEquals(200, response.statusCode())
            val body = JsonMapper.builder().build().readTree(response.body())
            assertEquals(1, body.get("schemaVersion").intValue())
            assertTrue(Regex("[0-9a-f]{64}").matches(body.get("revision").stringValue()))
            assertTrue(body.get("nextCursor").isNull)
            assertEquals(2, body.get("items").size())
            val afdian = body.get("items").get(0)
            assertEquals("afdian", afdian.get("platform").stringValue())
            assertEquals("synthetic-afdian-lapsed", afdian.get("userId").stringValue())
            assertEquals("Synthetic recurring supporter", afdian.get("tier").stringValue())
            assertEquals(24, afdian.get("rank").intValue())
            assertFalse(afdian.get("active").booleanValue())
            assertEquals("", afdian.get("displayName").stringValue())
            assertEquals("2026-01-02T03:04:05.123456Z", afdian.get("supporterSince").stringValue())
            assertEquals("2026-02-03T04:05:06Z", afdian.get("lastSupportAt").stringValue())
            val kofi = body.get("items").get(1)
            assertEquals("kofi", kofi.get("platform").stringValue())
            assertEquals("synthetic-kofi-anonymous", kofi.get("id").stringValue())
            assertTrue(kofi.get("displayName").isNull)
            assertEquals("2026-03-04T05:06:07Z", kofi.get("supportedAt").stringValue())
            assertEquals("300", response.headers().firstValue("Supporters-Refresh-After").orElse(""))
            assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElse(""))
            assertTrue(Regex("\"[0-9a-f]{64}\"").matches(response.headers().firstValue("ETag").orElse("")))
            assertFalse(response.body().contains("private-synthetic-marker"))
            assertFalse(response.body().contains("amount"))
            assertFalse(response.body().contains("currency"))
            assertFalse(response.body().contains("pollAfterSeconds"))
        }
    }

    private fun representative(): String = checkNotNull(javaClass.getResourceAsStream("/supporters/representative.json"))
        .use { it.readAllBytes().toString(Charsets.UTF_8) }

    private fun withCatalog(source: String?, profile: String = "local-fixture", check: (Path, URI) -> Unit) {
        val root = Files.createDirectories(Path.of("build", "local-supporters-tests"))
        val fixture = Files.createTempDirectory(root, "public-boundary-").resolve("supporters.json").toAbsolutePath()
        if (source != null) Files.writeString(fixture, source)
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=$profile",
            "--local.supporters-file=$fixture",
        ).use { context ->
            val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
            check(fixture, URI("http://127.0.0.1:$port/v1/supporters"))
        }
    }

    private fun read(endpoint: URI, query: String = "", validator: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(if (query.isEmpty()) endpoint else URI("$endpoint?$query"))
        if (validator != null) request.header("If-None-Match", validator)
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertError(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals(status, response.statusCode())
        assertEquals(code, mapper.readTree(response.body()).get("code").stringValue())
        assertTrue(response.headers().firstValue("ETag").isEmpty)
        assertTrue(response.headers().firstValue("Supporters-Refresh-After").isEmpty)
        assertFalse(response.body().contains("private-synthetic-marker"))
        assertFalse(response.body().contains("supporters.json"))
    }

    companion object {
        private val client = HttpClient.newHttpClient()
        private val mapper = JsonMapper.builder().build()
    }
}
