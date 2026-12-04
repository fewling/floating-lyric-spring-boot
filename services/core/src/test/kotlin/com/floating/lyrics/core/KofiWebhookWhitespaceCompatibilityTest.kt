package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.KofiWebhookAdmission
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Pure legacy name compatibility through actual admission; no SDK/HTTP/persistence evidence. */
class KofiWebhookWhitespaceCompatibilityTest {
    @Test
    fun `public name containing only FEFF remains legacy anonymous`() {
        assertTrue(admittedName("synthetic-whitespace-feff-only", "\uFEFF").isNull)
    }

    @Test
    fun `FEFF around a public name is removed as in legacy JavaScript`() {
        assertEquals("Synthetic Contributor",
            admittedName("synthetic-whitespace-feff-wrapped", "\uFEFFSynthetic Contributor\uFEFF").stringValue())
    }

    @Test
    fun `C0 separators are retained rather than treated as ECMAScript trim whitespace`() {
        for (codePoint in 0x001c..0x001f) {
            val submitted = "${codePoint.toChar()}Synthetic Contributor${codePoint.toChar()}"
            val actual = admittedName("synthetic-whitespace-c0-$codePoint", submitted).stringValue()
            // Numeric diagnostics keep illegal XML1.0 C0 characters out of a
            // failing assertion's JUnit message, while comparing exact content.
            assertEquals(submitted.map { it.code }, actual.map { it.code },
                "Legacy String.trim retains C0 separator U+${codePoint.toString(16)}.")
        }
    }

    @Test
    fun `ordinary Unicode spaces and line terminators still trim from a public name`() {
        assertEquals("Synthetic Contributor", admittedName("synthetic-whitespace-unicode",
            "\u00a0\u2003\u2028Synthetic Contributor\u2029\u3000").stringValue())
    }

    private fun admittedName(transactionId: String, submitted: String): JsonNode {
        val store = CaptureStore()
        val payload = json.createObjectNode().put("verification_token", token).put("type", "Donation")
            .put("kofi_transaction_id", transactionId).put("message_id", "synthetic-delivery-$transactionId")
            .put("timestamp", "2026-11-20T09:41:00Z").put("is_public", true).put("from_name", submitted)
            .put("is_subscription_payment", false).put("is_first_subscription_payment", false)
        val form = ("data=" + URLEncoder.encode(json.writeValueAsString(payload), UTF_8)).toByteArray(UTF_8)
        KofiWebhookAdmission(store, token, Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneOffset.UTC)).admit(form)
        val captured = checkNotNull(store.captured)
        assertEquals(SupporterEventKey(SupporterPlatform.KOFI, transactionId), captured.key)
        assertEquals(0L, captured.expectedRecognitionVersion)
        val mapping = json.readTree(captured.recognitionJson)
        assertTrue(mapping.has("displayName"))
        return mapping.get("displayName")
    }

    /** Capture-only in-memory domain port, not a simulated SDK or durable database. */
    private class CaptureStore : SharedSupporterStore {
        var captured: SyntheticMappedSupporterEvent? = null
            private set

        override fun receipt(key: SupporterEventKey): SupporterEventReceipt? = null

        override fun receive(event: SyntheticMappedSupporterEvent): SupporterEventReceipt {
            assertNull(captured, "Each name fixture admits one new synthetic event.")
            captured = event
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(event.rawPayloadBytes()))
            return SupporterEventReceipt(event.key, digest, SupporterReceiptState.RECEIVED)
        }

        override fun initializeSynthetic(writerEpoch: Long): Unit = error("Name admission must not initialize storage.")
        override fun publish(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterEventReceipt =
            error("Name admission must not publish.")
    }

    companion object {
        private const val token = "synthetic-only-kofi-337-token"
        private val json = JsonMapper.builder().build()
    }
}
