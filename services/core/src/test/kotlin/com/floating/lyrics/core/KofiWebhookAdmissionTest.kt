package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.KofiWebhookAdmission
import com.floating.lyrics.core.supporters.KofiWebhookFailure
import com.floating.lyrics.core.supporters.KofiWebhookRejected
import com.floating.lyrics.core.supporters.SharedSupporterStore
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterEventReceipt
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.json.JsonMapper

/** Pure domain policy with an in-memory recording port; no SDK, HTTP or persistence proof. */
class KofiWebhookAdmissionTest {
    @Test
    fun `missing wrong and unequal length tokens cannot reach storage`() {
        val missing = payload().also { it.remove("verification_token") }
        for (input in listOf(missing, payload().put("verification_token", ""),
            payload().put("verification_token", "synthetic-only-kofi-337-wrong"),
            payload().put("verification_token", "short"))) {
            val store = RecordingStore()
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.UNAUTHENTICATED) { admission(store, clock).admit(form(input)) }
            untouched(store, clock)
        }
    }

    @Test
    fun `malformed transport JSON and known scalar types fail closed before storage`() {
        val valid = json.writeValueAsString(payload())
        val invalid = listOf(
            "data=%".toByteArray(UTF_8), "data=%G0".toByteArray(UTF_8), "data=%FF".toByteArray(UTF_8),
            byteArrayOf(0xff.toByte()), "other=value".toByteArray(UTF_8),
            form(valid) + "&data=second".toByteArray(UTF_8),
            form(valid.dropLast(1) + ",\"type\":\"Donation\"}"), form(valid + "{}"), form("[]"),
            form(payload().put("verification_token", 17)), form(payload().put("is_public", "true")),
            form(payload().put("is_subscription_payment", "false")), form(payload().put("from_name", 42)),
            form(valid.replace("Synthetic Contributor", "private-input-canary\\uD800")),
        )
        for ((index, input) in invalid.withIndex()) {
            val store = RecordingStore()
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.MALFORMED, "malformed case $index") { admission(store, clock).admit(input) }
            untouched(store, clock)
        }
    }

    @Test
    fun `raw form beyond the local cap is rejected without storage`() {
        val store = RecordingStore()
        val clock = RecordingClock()
        rejected(KofiWebhookFailure.TOO_LARGE) {
            admission(store, clock).admit(ByteArray(65_537) { 'x'.code.toByte() })
        }
        untouched(store, clock)
    }

    @Test
    fun `authenticated unsupported classes and consistent subscriptions are ignored`() {
        val inputs = listOf(payload().put("type", "Subscription"), payload().put("type", "Commission"),
            payload().put("type", "Shop Order"), payload().put("type", "Donation "),
            payload().put("is_subscription_payment", true).put("is_first_subscription_payment", true),
            payload().put("is_subscription_payment", true).put("is_first_subscription_payment", false))
        for (input in inputs) {
            val store = RecordingStore()
            val clock = RecordingClock()
            admission(store, clock).admit(form(input))
            untouched(store, clock)
        }
    }

    @Test
    fun `missing or contradictory subscription declarations cannot become one time recognition`() {
        val inputs = listOf(
            payload().also { it.remove("is_subscription_payment") },
            payload().also { it.remove("is_first_subscription_payment") },
            payload().put("is_first_subscription_payment", true),
            payload().put("is_first_subscription_payment", true).also { it.remove("is_subscription_payment") },
        )
        for (input in inputs) {
            val store = RecordingStore()
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.MALFORMED) { admission(store, clock).admit(form(input)) }
            untouched(store, clock)
        }
    }

    @Test
    fun `eligible donation requires nonblank transaction identity and preserves its exact spelling`() {
        for (input in listOf(payload().also { it.remove("kofi_transaction_id") },
            payload().put("kofi_transaction_id", ""), payload().put("kofi_transaction_id", " \t "))) {
            val store = RecordingStore()
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.MALFORMED) { admission(store, clock).admit(form(input)) }
            untouched(store, clock)
        }
        val exact = " transaction-e\u0301-\u00e9-\u96ea "
        val store = RecordingStore()
        admission(store).admit(form(payload().put("kofi_transaction_id", exact)))
        assertEquals(SupporterEventKey(SupporterPlatform.KOFI, exact), store.received.single().key)
        assertEquals(exact, mapping(store).get("id").stringValue())
    }

    @Test
    fun `public mapping contains only the privacy gated name exact id and supported date`() {
        val hidden = payload().put("is_public", false)
        val absent = payload().also { it.remove("is_public") }
        val blank = payload().put("from_name", " \t ")
        for ((input, expectedName) in listOf(payload() to "Synthetic Contributor", hidden to null,
            absent to null, blank to null)) {
            val store = RecordingStore()
            val raw = json.writeValueAsBytes(input)
            admission(store).admit(form(input))
            val received = store.received.single()
            assertEquals(key, received.key)
            assertEquals(0L, received.expectedRecognitionVersion)
            assertArrayEquals(raw, received.rawPayloadBytes())
            val expected = publicMapping("2026-11-20T09:41:00Z")
            if (expectedName == null) expected.putNull("displayName") else expected.put("displayName", expectedName)
            assertEquals(expected, mapping(store), "Private provider extras must never enter the public declaration.")
        }
    }

    @Test
    fun `valid offsets and microseconds normalize to UTC without sampling the clock`() {
        for ((source, expected) in listOf("2026-11-20T12:11:00+02:30" to "2026-11-20T09:41:00Z",
            "2026-11-20T10:41:00.123456+01:00" to "2026-11-20T09:41:00.123456Z")) {
            val store = RecordingStore()
            val clock = RecordingClock()
            admission(store, clock).admit(form(payload().put("timestamp", source)))
            assertEquals(expected, mapping(store).get("supportedAt").stringValue())
            clockUnused(clock)
        }
    }

    @Test
    fun `valid excess precision including beyond JVM nanos is rejected not truncated or clock mapped`() {
        for (fraction in listOf("1234567", "123456789", "1234567890", "123456000")) {
            val store = RecordingStore()
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.MALFORMED) {
                admission(store, clock).admit(form(payload().put("timestamp", "2026-11-20T09:41:00.${fraction}Z")))
            }
            assertEquals(listOf(key), store.reads, "Existing immutable receipt resolution precedes new mapping validation.")
            assertTrue(store.received.isEmpty())
            clockUnused(clock)
        }
    }

    @Test
    fun `missing or invalid timestamp samples one millisecond fallback exactly once`() {
        for (input in listOf(payload().also { it.remove("timestamp") },
            payload().put("timestamp", "not-an-ISO-timestamp"), payload().put("timestamp", "2026-02-30T09:41:00Z"))) {
            val store = RecordingStore()
            val clock = RecordingClock(Instant.parse("2026-12-04T12:34:56.987654321Z"))
            admission(store, clock).admit(form(input))
            assertEquals("2026-12-04T12:34:56.987Z", mapping(store).get("supportedAt").stringValue())
            assertEquals(1, clock.samples)
            assertEquals(1, store.received.size)
        }
    }

    @Test
    fun `matching received or applied receipt never remaps resamples or receives again`() {
        val input = payload().also { it.remove("timestamp") }
        for (state in SupporterReceiptState.entries) {
            val store = RecordingStore()
            val winner = event(input, "2024-01-02T03:04:05Z")
            store.seed(winner, state)
            val before = store.current
            val clock = RecordingClock()
            admission(store, clock).admit(form(input))
            assertEquals(listOf(key), store.reads)
            assertTrue(store.received.isEmpty())
            assertSame(winner, store.stored)
            assertSame(before, store.current)
            clockUnused(clock)
        }
    }

    @Test
    fun `foreign receipt key or different immutable raw digest is not accepted as replay`() {
        val input = payload().also { it.remove("timestamp") }
        val changed = payload().put("message", "different-private-declaration").also { it.remove("timestamp") }
        for (winner in listOf(event(changed), event(input, eventKey = SupporterEventKey(SupporterPlatform.KOFI, "other")))) {
            val store = RecordingStore()
            store.seed(winner)
            val clock = RecordingClock()
            rejected(KofiWebhookFailure.CONFLICT) { admission(store, clock).admit(form(input)) }
            assertEquals(listOf(key), store.reads)
            assertTrue(store.received.isEmpty())
            assertSame(winner, store.stored)
            clockUnused(clock)
        }
    }

    @Test
    fun `known receive failures confirm only one exact matching winner readback`() {
        val input = payload().also { it.remove("timestamp") }
        for (failure in listOf(SupporterStoreConflictException(), SupporterStoreUnconfirmedException(),
            SupportersUnavailableException())) {
            val store = RecordingStore()
            val winner = event(input, "2024-01-02T03:04:05Z")
            store.beforeReceive = { store.seed(winner) }
            store.receiveFailure = failure
            val clock = RecordingClock()
            admission(store, clock).admit(form(input))
            assertEquals(listOf(key, key), store.reads)
            assertEquals(1, store.received.size)
            assertSame(winner, store.stored)
            assertEquals(1, clock.samples)
        }
    }

    @Test
    fun `absent unreadable or mismatching receive readback cannot claim acceptance`() {
        for (mode in listOf("absent", "unreadable", "different digest")) {
            val store = RecordingStore()
            store.receiveFailure = SupporterStoreUnconfirmedException()
            if (mode == "unreadable") store.failReadAt = 2
            if (mode == "different digest") store.beforeReceive = {
                store.seed(event(payload().put("message", "changed").also { it.remove("timestamp") }))
            }
            val clock = RecordingClock()
            rejected(if (mode == "different digest") KofiWebhookFailure.CONFLICT else KofiWebhookFailure.UNAVAILABLE) {
                admission(store, clock).admit(form(payload().also { it.remove("timestamp") }))
            }
            assertEquals(listOf(key, key), store.reads)
            assertEquals(1, store.received.size)
            assertEquals(1, clock.samples)
        }
    }

    @Test
    fun `unavailable initial read and unexpected receive errors fail closed without a blind retry`() {
        val input = payload().also { it.remove("timestamp") }
        val unreadable = RecordingStore().also { it.failReadAt = 1 }
        val firstClock = RecordingClock()
        rejected(KofiWebhookFailure.UNAVAILABLE) { admission(unreadable, firstClock).admit(form(input)) }
        assertEquals(listOf(key), unreadable.reads)
        assertTrue(unreadable.received.isEmpty())
        clockUnused(firstClock)

        val unexpected = RecordingStore().also { it.receiveFailure = IllegalStateException("private-input-canary") }
        val secondClock = RecordingClock()
        rejected(KofiWebhookFailure.UNAVAILABLE) { admission(unexpected, secondClock).admit(form(input)) }
        assertEquals(listOf(key), unexpected.reads, "Unexpected errors must not be optimistically read back as accepted.")
        assertEquals(1, unexpected.received.size)
        assertEquals(1, secondClock.samples)
    }

    @Test
    fun `controlled losing date admission keeps the other admitted immutable mapping`() {
        val input = payload().also { it.remove("timestamp") }
        val store = RecordingStore()
        val loserClock = RecordingClock(Instant.parse("2026-12-04T12:00:00.111Z"))
        val winnerClock = RecordingClock(Instant.parse("2026-12-04T12:00:00.222Z"))
        // Deliberate single-threaded handoff inside the recording port. This
        // exercises admission policy, not real thread/SDK/database concurrency.
        store.beforeReceive = { admission(store, winnerClock).admit(form(input)) }
        admission(store, loserClock).admit(form(input))
        assertEquals(listOf(key, key, key), store.reads)
        assertEquals(2, store.received.size)
        assertEquals(1, store.recordedAdmissions)
        assertEquals("2026-12-04T12:00:00.111Z", json.readTree(store.received[0].recognitionJson).get("supportedAt").stringValue())
        assertEquals("2026-12-04T12:00:00.222Z", mapping(store).get("supportedAt").stringValue())
        assertSame(store.received[1], store.stored)
        assertEquals(1, loserClock.samples)
        assertEquals(1, winnerClock.samples)
    }

    private fun admission(store: RecordingStore, clock: RecordingClock = RecordingClock()): KofiWebhookAdmission =
        KofiWebhookAdmission(store, token, clock)

    private fun rejected(expected: KofiWebhookFailure, label: String = "", action: () -> Unit) {
        val failure = assertThrows(KofiWebhookRejected::class.java, { action() }, label)
        assertEquals(expected, failure.failure, label)
        assertNull(failure.cause, "Private parser/store exception must not be attached.")
        assertFalse(failure.toString().contains("private-input-canary"))
    }

    private fun untouched(store: RecordingStore, clock: RecordingClock) {
        assertTrue(store.reads.isEmpty())
        assertTrue(store.received.isEmpty())
        assertNull(store.stored)
        clockUnused(clock)
    }

    private fun clockUnused(clock: RecordingClock) {
        assertEquals(0, clock.samples)
    }

    private fun mapping(store: RecordingStore) = json.readTree(checkNotNull(store.stored).recognitionJson)

    private fun event(input: ObjectNode, date: String = "2026-11-20T09:41:00Z", eventKey: SupporterEventKey = key) =
        SyntheticMappedSupporterEvent(eventKey, json.writeValueAsBytes(input), json.writeValueAsString(publicMapping(date)), 0L)

    /** One-slot in-memory domain double. It records conditional admission, never SDK/durable state. */
    private class RecordingStore : SharedSupporterStore {
        val reads = mutableListOf<SupporterEventKey>()
        val received = mutableListOf<SyntheticMappedSupporterEvent>()
        var stored: SyntheticMappedSupporterEvent? = null
            private set
        var current: SupporterEventReceipt? = null
            private set
        var recordedAdmissions = 0
            private set
        var failReadAt: Int? = null
        var receiveFailure: RuntimeException? = null
        var beforeReceive: (() -> Unit)? = null

        fun seed(event: SyntheticMappedSupporterEvent, state: SupporterReceiptState = SupporterReceiptState.RECEIVED) {
            stored = event
            current = SupporterEventReceipt(event.key, digest(event.rawPayloadBytes()), state,
                if (state == SupporterReceiptState.APPLIED) 7L else null,
                if (state == SupporterReceiptState.APPLIED) 9L else null)
        }

        override fun receipt(key: SupporterEventKey): SupporterEventReceipt? {
            reads.add(key)
            if (reads.size == failReadAt) throw SupportersUnavailableException()
            return current
        }

        override fun receive(event: SyntheticMappedSupporterEvent): SupporterEventReceipt {
            received.add(event)
            val handoff = beforeReceive
            beforeReceive = null
            handoff?.invoke()
            receiveFailure?.let { throw it }
            if (current != null) throw SupporterStoreConflictException()
            seed(event)
            recordedAdmissions++
            return checkNotNull(current)
        }

        override fun initializeSynthetic(writerEpoch: Long): Unit = error("Unit admission must not initialize a store.")
        override fun publish(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterEventReceipt =
            error("Unit admission must not publish.")
    }

    private class RecordingClock(private val value: Instant = Instant.parse("2026-12-04T12:34:56Z")) : Clock() {
        var samples = 0
            private set
        override fun millis(): Long { samples++; return value.toEpochMilli() }
        override fun instant(): Instant { samples++; return value }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(value, zone)
    }

    companion object {
        private const val token = "synthetic-only-kofi-337-token"
        private val key = SupporterEventKey(SupporterPlatform.KOFI, "unit-kofi-transaction")
        private val json = JsonMapper.builder().build()
        private fun payload(): ObjectNode = json.readTree("""{"verification_token":"synthetic-only-kofi-337-token","type":"Donation","kofi_transaction_id":"unit-kofi-transaction","message_id":"private-unit-delivery","timestamp":"2026-11-20T09:41:00Z","is_public":true,"from_name":"  Synthetic Contributor  ","message":"private-input-canary","amount":"123.45","currency":"HKD","email":"private-unit@example.invalid","is_subscription_payment":false,"is_first_subscription_payment":false}""") as ObjectNode
        private fun publicMapping(date: String): ObjectNode = json.createObjectNode().put("platform", "kofi")
            .put("id", key.eventId).put("supportedAt", date).put("displayName", "Synthetic Contributor").putNull("avatarUrl")
        private fun form(value: ObjectNode): ByteArray = form(json.writeValueAsString(value))
        private fun form(value: String): ByteArray = ("data=" + URLEncoder.encode(value, UTF_8)).toByteArray(UTF_8)
        private fun digest(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    }
}
