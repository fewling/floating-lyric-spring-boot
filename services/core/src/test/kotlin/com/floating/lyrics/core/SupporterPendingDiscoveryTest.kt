package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPendingCursor
import com.floating.lyrics.core.supporters.SupporterPendingCursorCodec
import com.floating.lyrics.core.supporters.SupporterPendingDiscoveryBudget
import com.floating.lyrics.core.supporters.SupporterPendingKeys
import com.floating.lyrics.core.supporters.SupporterPendingRequest
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Pure pre-client cursor/admission contracts; not SDK, clock-timing or IAM evidence. */
class SupporterPendingDiscoveryTest {
    @Test
    fun `cursor preserves exact event identity and binds the declared query scope`() {
        val identity = "pending-e\u0301-\u00e9-\u96ea"
        val normalizedSpelling = "pending-\u00e9-\u00e9-\u96ea"
        assertEquals(sortKey, SupporterPendingKeys.sortKey(SupporterEventKey(SupporterPlatform.AFDIAN, identity)))
        assertEquals(SupporterEventKey(SupporterPlatform.AFDIAN, identity),
            SupporterPendingKeys.decode(SupporterPlatform.AFDIAN, sortKey))
        assertEquals("event#afdian#cGVuZGluZy3DqS3DqS3pm6o",
            SupporterPendingKeys.sortKey(SupporterEventKey(SupporterPlatform.AFDIAN, normalizedSpelling)))
        assertNotEquals(identity, normalizedSpelling)
        val cursor = SupporterPendingCursor(table, namespace, SupporterPlatform.AFDIAN, namespace, sortKey)
        val token = SupporterPendingCursorCodec.encode(cursor)
        assertEquals(canonicalJson, Base64.getUrlDecoder().decode(token).toString(UTF_8))
        assertEquals(cursor, decode(token))
        assertNull(decode(null))
        assertThrows(IllegalArgumentException::class.java) {
            SupporterPendingCursorCodec.decode(token, "synthetic-other-inbox", namespace, SupporterPlatform.AFDIAN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SupporterPendingCursorCodec.decode(token, table, "synthetic-other#supporters#v1", SupporterPlatform.AFDIAN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SupporterPendingCursorCodec.decode(token, table, namespace, SupporterPlatform.KOFI)
        }
    }

    @Test
    fun `noncanonical foreign or ambiguous cursor declarations are rejected before any adapter`() {
        val invalidJson = listOf(
            canonicalJson.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            canonicalJson.replace("\"schemaVersion\":1", "\"schemaVersion\":1.0"),
            canonicalJson.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            canonicalJson.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
            canonicalJson.dropLast(1) + ",\"extra\":true}",
            canonicalJson + "{}",
            " " + canonicalJson,
            canonicalJson.replace("\"ASC\"", "\"DESC\""),
            canonicalJson.replace("\"platform\":\"afdian\"", "\"platform\":\"kofi\""),
            canonicalJson.replace("\"pk\":\"$namespace\"", "\"pk\":\"synthetic-other#supporters#v1\""),
            canonicalJson.replace("\"pk\":\"$namespace\"", "\"pk\":1"),
            canonicalJson.replace("\"pk\":\"$namespace\"", "\"pk\":\"$namespace\",\"extra\":\"x\""),
            canonicalJson.replace(sortKey, "event#afdian#"),
            canonicalJson.replace(sortKey, sortKey + "="),
            canonicalJson.replace(sortKey, "event#kofi#cGVuZGluZy1lzIEtw6kt6Zuq"),
            canonicalJson.replace(sortKey, "event#afdian#7aCA"), // UTF-8 encoded surrogate, never an exact ID.
            canonicalJson.replace(sortKey, "event#afdian#" + "eA".repeat(600)),
        )
        for (raw in invalidJson) {
            assertThrows(IllegalArgumentException::class.java, { decode(token(raw.toByteArray(UTF_8))) }, raw)
        }
        val valid = token(canonicalJson.toByteArray(UTF_8))
        for (value in listOf("", valid + "=", " " + valid, "A".repeat(8_193), token(byteArrayOf(0xc3.toByte(), 0x28)))) {
            assertThrows(IllegalArgumentException::class.java) { decode(value) }
        }
    }

    @Test
    fun `both provider key limits and evaluated admission bounds preserve exact adjacent rejection`() {
        for ((platform, maximum, encodedBytes) in listOf(
            Triple(SupporterPlatform.AFDIAN, 758, 1_024),
            Triple(SupporterPlatform.KOFI, 759, 1_023),
        )) {
            val key = SupporterEventKey(platform, "x".repeat(maximum))
            val encoded = SupporterPendingKeys.sortKey(key)
            assertEquals(encodedBytes, encoded.toByteArray(UTF_8).size)
            assertEquals(key, SupporterPendingKeys.decode(platform, encoded))
            assertThrows(IllegalArgumentException::class.java) {
                SupporterPendingKeys.sortKey(SupporterEventKey(platform, "x".repeat(maximum + 1)))
            }
            assertThrows(IllegalArgumentException::class.java) { SupporterPendingKeys.sortKey(SupporterEventKey(platform, "")) }
            assertThrows(Exception::class.java) { SupporterPendingKeys.sortKey(SupporterEventKey(platform, "\ud800")) }
            assertEquals(1, SupporterPendingRequest(platform, 1).maxEvaluatedItems)
            assertEquals(10, SupporterPendingRequest(platform, 10).maxEvaluatedItems)
            for (limit in listOf(-1, 0, 11, Int.MAX_VALUE)) {
                assertThrows(IllegalArgumentException::class.java) { SupporterPendingRequest(platform, limit) }
            }
        }
    }

    @Test
    fun `elapsed and encoded-page admission cannot reset or accept a late success`() {
        var now = -100L
        val budget = SupporterPendingDiscoveryBudget { now }
        assertEquals(10_000_000_000L, budget.remainingNanos())
        budget.acceptEncodedPage(262_144)
        assertThrows(SupportersUnavailableException::class.java) { budget.acceptEncodedPage(262_145) }
        assertThrows(SupportersUnavailableException::class.java) { budget.acceptEncodedPage(0) }
        now += 9_999_999_999L
        assertEquals(1L, budget.remainingNanos())
        budget.acceptEncodedPage(1)
        now += 1L
        assertThrows(SupportersUnavailableException::class.java) { budget.remainingNanos() }
        assertThrows(SupportersUnavailableException::class.java) { budget.acceptEncodedPage(1) }

        var backwards = 100L
        val invalidClock = SupporterPendingDiscoveryBudget { backwards }
        backwards = 99L
        assertThrows(SupportersUnavailableException::class.java) { invalidClock.remainingNanos() }
        var wrapping = Long.MAX_VALUE - 5L
        val signedOrigin = SupporterPendingDiscoveryBudget { wrapping }
        wrapping += 10L
        assertEquals(9_999_999_990L, signedOrigin.remainingNanos())
    }

    private fun decode(value: String?): SupporterPendingCursor? =
        SupporterPendingCursorCodec.decode(value, table, namespace, SupporterPlatform.AFDIAN)

    private fun token(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        private const val table = "synthetic-supporters-inbox"
        private const val namespace = "synthetic#supporters#v1"
        private const val sortKey = "event#afdian#cGVuZGluZy1lzIEtw6kt6Zuq"
        private const val canonicalJson = """{"schemaVersion":1,"inboxTable":"synthetic-supporters-inbox","namespace":"synthetic#supporters#v1","platform":"afdian","direction":"ASC","lastEvaluatedKey":{"pk":"synthetic#supporters#v1","sk":"event#afdian#cGVuZGluZy1lzIEtw6kt6Zuq"}}"""
    }
}
