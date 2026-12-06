package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AuthenticatedSupporterHint
import com.floating.lyrics.core.supporters.AuthenticatedSupporterInbox
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterHintIdentity
import com.floating.lyrics.core.supporters.SupporterIngressRecord
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterStoreConflictException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreUnconfirmedException
import com.floating.lyrics.core.supporters.SupporterVerificationJournal
import com.floating.lyrics.core.supporters.SupporterVerificationReason
import com.floating.lyrics.core.supporters.SupporterVerificationState
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Controlled journal scheduling and real local transactions, not process-crash or cloud proof. */
@Tag("local-dynamodb")
class SupporterAfdianVerificationPolicyTest {
    @Test
    fun `only the current verification owner can hand off an expired raw hint without publishing`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "synthetic-order-338-policy-expiry-01")
        val identity = SupporterHintIdentity(key, rawDigest)
        val hint = AuthenticatedSupporterHint(key, rawCallback.toByteArray(UTF_8))
        val mapped = SyntheticMappedSupporterEvent(key, rawCallback.toByteArray(UTF_8), mapping,
            expectedRecognitionVersion = 0L)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, "synthetic-afdian-policy-338#supporters#v1")

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint) // Fixture DDL only. There is no catalog initialization or mapped-row seed.
            DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { store ->
                val inbox: AuthenticatedSupporterInbox = store
                val journal: SupporterVerificationJournal = store.verificationJournal()
                assertEquals(identity, hint.identity)
                assertRaw(inbox.receiveAuthenticated(hint), identity)
                assertNull(store.receipt(key), "A raw authenticated hint must not fabricate a mapped receipt.")
                assertNull(journal.read(identity), "Persistence alone does not fabricate a zero-attempt admission.")
                assertThrows(SupportersUnavailableException::class.java) { store.read() }

                val first = journal.admit(identity, Instant.parse("2026-12-06T00:00:00Z"))
                assertTrue(first.owned)
                assertEquals(SupporterVerificationState.RUNNING, first.snapshot.state)
                assertEquals(1L, first.snapshot.attemptCount)
                assertEquals(1L, first.snapshot.revision)
                assertEquals(1796515200000L, first.snapshot.admittedAtEpochMillis)
                assertEquals(identity.key, first.snapshot.key)
                assertEquals(rawDigest, first.snapshot.rawPayloadSha256)
                assertNull(first.snapshot.mappingDeclarationSha256)
                assertEquals(first.snapshot, journal.read(identity))

                // These are explicit scheduling inputs at the journal seam, not a product-clock override.
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.admitRetry(first.snapshot, identity, Instant.parse("2026-12-06T00:04:59.999Z"))
                }
                assertEquals(first.snapshot, journal.read(identity), "Early retry cannot consume an attempt.")
                assertRaw(inbox.ingress(key), identity)
                assertNull(store.receipt(key))

                val renewed = journal.admitRetry(first.snapshot, identity, Instant.parse("2026-12-06T00:05:00Z"))
                assertTrue(renewed.owned, "The exact 300-second reservation boundary admits a new owner.")
                assertEquals(SupporterVerificationState.RUNNING, renewed.snapshot.state)
                assertEquals(2L, renewed.snapshot.attemptCount)
                assertEquals(3L, renewed.snapshot.revision)
                assertEquals(1796515500000L, renewed.snapshot.admittedAtEpochMillis)
                assertEquals(first.snapshot.runId, renewed.snapshot.runId)
                assertEquals(first.snapshot.attemptId, renewed.snapshot.previousAttemptId)
                assertNotEquals(first.snapshot.attemptId, renewed.snapshot.attemptId)
                assertEquals(renewed.snapshot, journal.read(identity))

                assertThrows(SupporterStoreUnconfirmedException::class.java) {
                    journal.complete(first.snapshot, identity, mapped)
                }
                // A rejected/uncertain stale acknowledgement is not by itself proof of rollback.
                // Exact typed readback separately proves that no mapping was attached in this run.
                assertEquals(renewed.snapshot, journal.read(identity))
                assertRaw(inbox.ingress(key), identity)
                assertNull(store.receipt(key), "The expired owner cannot attach even an otherwise valid mapping.")

                val verified = journal.complete(renewed.snapshot, identity, mapped)
                assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                assertEquals(2L, verified.attemptCount)
                assertEquals(4L, verified.revision)
                assertEquals(renewed.snapshot.runId, verified.runId)
                assertEquals(renewed.snapshot.attemptId, verified.attemptId)
                assertEquals(key, verified.key)
                assertEquals(rawDigest, verified.rawPayloadSha256)
                assertEquals(mappingDeclarationDigest, verified.mappingDeclarationSha256)
                assertEquals(verified, journal.read(identity))

                val original = assertInstanceOf(SupporterIngressRecord.Mapped::class.java, inbox.ingress(key))
                val receipt = checkNotNull(store.receipt(key))
                assertEquals(original.receipt, receipt)
                assertEquals(mappingDeclarationDigest, original.mappingDeclarationSha256)
                assertEquals(key, receipt.key)
                assertEquals(rawDigest, receipt.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, receipt.state,
                    "VERIFIED is a mapped handoff; it is not APPLIED publication.")
                assertNull(receipt.recognitionVersion)
                assertNull(receipt.catalogVersion)
                assertThrows(SupportersUnavailableException::class.java) { store.read() }
            }
        }
    }

    @Test
    fun `verification backoff and exhaustion require an exact durable replay before a new handoff`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "synthetic-order-338-policy-replay-01")
        val raw = """{"synthetic":true,"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-policy-replay-01"}}}""".toByteArray(UTF_8)
        val identity = SupporterHintIdentity(key, "50d86eef684e57c747fb2edcd0dd5a1c430a7886ad1f1e02627d07532930f3eb")
        val mapped = SyntheticMappedSupporterEvent(key, raw, mapping, expectedRecognitionVersion = 0L)
        val requestId = "33800000-0000-4000-8000-000000000001"
        val otherRequestId = "33800000-0000-4000-8000-000000000002"
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, "synthetic-afdian-policy-replay-338#supporters#v1")

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { store ->
                val inbox: AuthenticatedSupporterInbox = store
                val journal: SupporterVerificationJournal = store.verificationJournal()
                val persisted = assertInstanceOf(SupporterIngressRecord.Unverified::class.java,
                    inbox.receiveAuthenticated(AuthenticatedSupporterHint(key, raw)))
                assertEquals(identity, persisted.hint.identity)
                assertArrayEquals(raw, persisted.hint.rawPayloadBytes())
                assertNull(store.receipt(key))
                assertThrows(SupportersUnavailableException::class.java) { store.read() }

                val first = journal.admit(identity, Instant.parse("2026-12-06T01:00:00Z"))
                assertTrue(first.owned)
                assertEquals(1L, first.snapshot.attemptCount)
                val fiveSeconds = journal.backoff(first.snapshot, identity, Instant.parse("2026-12-06T01:00:01Z"))
                assertEquals(SupporterVerificationState.BACKOFF, fiveSeconds.state)
                assertEquals(2L, fiveSeconds.revision)
                assertEquals(1796518801000L, fiveSeconds.backoffAtEpochMillis)
                assertEquals(1796518806000L, fiveSeconds.nextAttemptAtEpochMillis)
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.admitRetry(fiveSeconds, identity, Instant.parse("2026-12-06T01:00:05.999Z"))
                }
                assertEquals(fiveSeconds, journal.read(identity), "Before-due rejection must consume no attempt.")

                val second = journal.admitRetry(fiveSeconds, identity, Instant.parse("2026-12-06T01:00:06Z"))
                assertTrue(second.owned)
                assertEquals(2L, second.snapshot.attemptCount)
                assertEquals(3L, second.snapshot.revision)
                assertEquals(1796518806000L, second.snapshot.admittedAtEpochMillis)
                val thirtySeconds = journal.backoff(second.snapshot, identity, Instant.parse("2026-12-06T01:00:07Z"))
                assertEquals(SupporterVerificationState.BACKOFF, thirtySeconds.state)
                assertEquals(4L, thirtySeconds.revision)
                assertEquals(1796518807000L, thirtySeconds.backoffAtEpochMillis)
                assertEquals(1796518837000L, thirtySeconds.nextAttemptAtEpochMillis)
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.admitRetry(thirtySeconds, identity, Instant.parse("2026-12-06T01:00:36.999Z"))
                }
                assertEquals(thirtySeconds, journal.read(identity), "The second backoff cannot be shortened or reset.")

                val third = journal.admitRetry(thirtySeconds, identity, Instant.parse("2026-12-06T01:00:37Z"))
                assertTrue(third.owned)
                assertEquals(3L, third.snapshot.attemptCount)
                assertEquals(5L, third.snapshot.revision)
                assertEquals(1796518837000L, third.snapshot.admittedAtEpochMillis)
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.backoff(third.snapshot, identity, Instant.parse("2026-12-06T01:00:38Z"))
                }
                val quarantined = journal.quarantine(third.snapshot, identity, Instant.parse("2026-12-06T01:00:38Z"))
                assertEquals(SupporterVerificationState.QUARANTINED, quarantined.state)
                assertEquals(3L, quarantined.attemptCount)
                assertEquals(6L, quarantined.revision)
                assertEquals(SupporterVerificationReason.PROVIDER_UNAVAILABLE, quarantined.reasonCode)
                assertEquals(1796518838000L, quarantined.quarantinedAtEpochMillis)
                assertEquals("RETRY_EXHAUSTED_UNVERIFIED", checkNotNull(quarantined.alert).kind)
                assertEquals("LOCAL_JOURNAL_ONLY", checkNotNull(quarantined.alert).delivery,
                    "This safe persisted notice is not a claim of external alert delivery.")
                assertNull(quarantined.nextAttemptAtEpochMillis)
                assertNull(quarantined.mappingDeclarationSha256)
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.admitRetry(quarantined, identity, Instant.parse("2026-12-06T01:10:38Z"))
                }
                assertEquals(quarantined, journal.read(identity))
                val stillRaw = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, inbox.ingress(key))
                assertEquals(identity, stillRaw.hint.identity)
                assertArrayEquals(raw, stillRaw.hint.rawPayloadBytes())
                assertNull(store.receipt(key))

                assertNull(journal.readReplay(identity, 6L, requestId))
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.replay(quarantined, identity, 5L, requestId)
                }
                assertEquals(quarantined, journal.read(identity))
                val replay = journal.replay(quarantined, identity, 6L, requestId)
                assertEquals(requestId, replay.requestId)
                assertEquals(6L, replay.fromRevision)
                assertEquals(7L, replay.toRevision)
                assertNotEquals(quarantined.runId, replay.newRunId)
                val pending = checkNotNull(journal.read(identity))
                assertEquals(SupporterVerificationState.PENDING, pending.state)
                assertEquals(0L, pending.attemptCount, "Replay declares a new run without admitting any work.")
                assertEquals(7L, pending.revision)
                assertEquals(7L, pending.runBaseRevision)
                assertEquals(replay.newRunId, pending.runId)
                assertEquals(quarantined.runId, pending.previousRunId)
                assertEquals(requestId, pending.replayRequestId)
                assertNull(pending.attemptId)
                assertNull(pending.admittedAtEpochMillis)
                assertNull(pending.previousAttemptId)
                assertNull(pending.reasonCode)
                assertNull(pending.alert)
                assertNull(pending.backoffAtEpochMillis)
                assertNull(pending.nextAttemptAtEpochMillis)
                assertEquals(replay, journal.replay(quarantined, identity, 6L, requestId))
                assertEquals(pending, journal.read(identity), "Exact duplicate replay must not reset or admit work.")
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.readReplay(identity, 5L, requestId)
                }
                assertThrows(SupporterStoreConflictException::class.java) {
                    journal.replay(pending, identity, 6L, otherRequestId)
                }
                assertNull(journal.readReplay(identity, 6L, otherRequestId))
                assertEquals(pending, journal.read(identity))

                val resumed = journal.admitPending(pending, identity, Instant.parse("2026-12-06T01:00:39Z"))
                assertTrue(resumed.owned)
                assertEquals(1L, resumed.snapshot.attemptCount)
                assertEquals(8L, resumed.snapshot.revision)
                assertEquals(1796518839000L, resumed.snapshot.admittedAtEpochMillis)
                val verified = journal.complete(resumed.snapshot, identity, mapped)
                assertEquals(SupporterVerificationState.VERIFIED, verified.state)
                assertEquals(1L, verified.attemptCount)
                assertEquals(9L, verified.revision)
                assertEquals(mappingDeclarationDigest, verified.mappingDeclarationSha256)
                assertEquals(verified, journal.read(identity))
                val receipt = checkNotNull(store.receipt(key))
                assertEquals(key, receipt.key)
                assertEquals(identity.rawPayloadSha256, receipt.rawPayloadSha256)
                assertEquals(SupporterReceiptState.RECEIVED, receipt.state)
                assertNull(receipt.recognitionVersion)
                assertNull(receipt.catalogVersion)
                assertThrows(SupportersUnavailableException::class.java) { store.read() }
                assertEquals(replay, journal.readReplay(identity, 6L, requestId),
                    "The original immutable replay declaration survives a completed handoff.")
                assertEquals(replay, journal.replay(quarantined, identity, 6L, requestId))
                assertEquals(verified, journal.read(identity))
            }
        }
    }

    private fun assertRaw(record: SupporterIngressRecord?, identity: SupporterHintIdentity) {
        val original = assertInstanceOf(SupporterIngressRecord.Unverified::class.java, record)
        assertEquals(identity, original.hint.identity)
        assertArrayEquals(rawCallback.toByteArray(UTF_8), original.hint.rawPayloadBytes())
    }

    companion object {
        private const val rawCallback = """{"synthetic":true,"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-policy-expiry-01"}}}"""
        private const val rawDigest = "a7227a78d53300518eb8511690be6117cbdc277da893f78aee7e70ef42811d9f"
        private const val mapping = """{"platform":"afdian","userId":"synthetic-policy-user-01","tier":"Synthetic policy supporter","rank":30,"supporterSince":"2024-01-02T03:04:05Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":"Policy fixture","avatarUrl":null}"""
        private const val mappingDeclarationDigest = "2aff4a71e3bda4bcd842dfa3cb9f4ad21a281f53c55f462e463825f70feb0358"
    }
}
