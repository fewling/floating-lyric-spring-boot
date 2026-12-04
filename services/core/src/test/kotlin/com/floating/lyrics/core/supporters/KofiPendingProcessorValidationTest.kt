package com.floating.lyrics.core.supporters

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** SDK-free receipt fault boundaries; no DynamoDB/provider authenticity or network timing claim. */
class KofiPendingProcessorValidationTest {
    @Test
    fun `a projected candidate with no original receipt remains unconfirmed without journal or effect`() {
        val store = ReceiptBoundary(listOf(null))
        val journal = UntouchedJournal()
        val result = process(store, journal)
        assertEquals(KofiPendingOutcome.UNCONFIRMED, result.outcome)
        assertFalse(result.originalReceiptValidated)
        assertNull(result.recovery, "Missing original evidence cannot become invented zero-attempt metadata.")
        assertEquals(listOf<SupporterEventReceipt?>(null), store.observedReceipts)
        assertUntouched(store, journal)
    }

    @Test
    fun `a different original key cannot authorize recovery for the projected candidate`() {
        val other = original.copy(key = SupporterEventKey(SupporterPlatform.KOFI, "different-original"))
        val store = ReceiptBoundary(listOf(other))
        val journal = UntouchedJournal()
        val result = process(store, journal)
        assertEquals(KofiPendingOutcome.CONFLICT, result.outcome)
        assertFalse(result.originalReceiptValidated)
        assertNull(result.recovery)
        assertEquals(listOf(other), store.observedReceipts)
        assertUntouched(store, journal)
    }

    @Test
    fun `a different original digest cannot authorize recovery despite a matching projected key`() {
        val other = original.copy(rawPayloadSha256 = digestB)
        val store = ReceiptBoundary(listOf(other))
        val journal = UntouchedJournal()
        val result = process(store, journal)
        assertEquals(KofiPendingOutcome.CONFLICT, result.outcome)
        assertFalse(result.originalReceiptValidated)
        assertNull(result.recovery)
        assertEquals(listOf(other), store.observedReceipts)
        assertUntouched(store, journal)
    }

    @Test
    fun `digest change after consumer validation is rejected at the first R1 read before admission`() {
        assertDigestHandoff(SupporterReceiptState.RECEIVED)
    }

    @Test
    fun `digest change to an applied receipt cannot bypass the first R1 digest guard`() {
        assertDigestHandoff(SupporterReceiptState.APPLIED)
    }

    private fun assertDigestHandoff(state: SupporterReceiptState) {
        val changed = original.copy(rawPayloadSha256 = digestB, state = state,
            recognitionVersion = if (state == SupporterReceiptState.APPLIED) 1L else null,
            catalogVersion = if (state == SupporterReceiptState.APPLIED) 1L else null)
        // First read is consumer validation(A); the next observed original is B
        // at R1's first read. This fault is not a supported mutable inbox model.
        val store = ReceiptBoundary(listOf(original, changed))
        val journal = UntouchedJournal()
        val result = process(store, journal)
        assertEquals(KofiPendingOutcome.CONFLICT, result.outcome)
        assertTrue(result.originalReceiptValidated, "The consumer must first have validated A, not skipped the handoff window.")
        assertNull(result.recovery)
        assertEquals(listOf(original, changed), store.observedReceipts,
            "The changed receipt must actually reach the coordinator's first read.")
        assertUntouched(store, journal)
    }

    private fun process(store: ReceiptBoundary, journal: UntouchedJournal): KofiPendingCandidateResult {
        val candidate = SupporterPendingCandidate(key, digestA)
        val discovery = object : SupporterPendingDiscovery {
            override fun discover(request: SupporterPendingRequest, budget: SupporterPendingDiscoveryBudget): SupporterPendingPage =
                SupporterPendingPage(SupporterPlatform.KOFI, listOf(candidate), evaluatedCount = 1, continuation = null)
        }
        val coordinator = SupporterRecoveryCoordinator(store, journal,
            Clock.fixed(Instant.parse("2026-12-04T15:00:00Z"), ZoneOffset.UTC))
        val page = KofiPendingProcessor(discovery, store, coordinator)
            .process(SupporterPendingRequest(SupporterPlatform.KOFI, 1), expectedWriterEpoch = 1)
        assertEquals(candidate, page.results.single().candidate)
        return page.results.single()
    }

    private fun assertUntouched(store: ReceiptBoundary, journal: UntouchedJournal) {
        assertTrue(journal.operations.isEmpty(), "No journal read, admission, scheduling change, completion or replay is authorized.")
        assertTrue(store.publicationRequests.isEmpty(), "No publication may be attempted for missing/mismatched original evidence.")
    }

    private class ReceiptBoundary(private val readings: List<SupporterEventReceipt?>) : SharedSupporterStore {
        val observedReceipts = mutableListOf<SupporterEventReceipt?>()
        val publicationRequests = mutableListOf<SupporterEventKey>()

        override fun receipt(key: SupporterEventKey): SupporterEventReceipt? {
            check(observedReceipts.size < readings.size) { "Unexpected extra receipt read in the fault fixture." }
            return readings[observedReceipts.size].also { observedReceipts.add(it) }
        }

        override fun initializeSynthetic(writerEpoch: Long): Unit = error("No initialization belongs to this validation fixture.")
        override fun receive(event: SyntheticMappedSupporterEvent): SupporterEventReceipt = error("No admission belongs to this validation fixture.")
        override fun publish(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterEventReceipt {
            publicationRequests.add(key)
            error("A publication effect reached an unauthorized original receipt.")
        }
    }

    private class UntouchedJournal : SupporterRecoveryJournal {
        val operations = mutableListOf<String>()
        private fun unexpected(operation: String): Nothing {
            operations.add(operation)
            error("Recovery journal must remain untouched for an invalid original receipt.")
        }

        override fun read(receipt: SupporterEventReceipt): SupporterRecoverySnapshot? = unexpected("read")
        override fun readReplay(receipt: SupporterEventReceipt, expectedRecoveryRevision: Long,
            replayRequestId: String): SupporterRecoveryReplayAcknowledgement? = unexpected("readReplay")
        override fun replay(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt,
            expectedRecoveryRevision: Long, replayRequestId: String): SupporterRecoveryReplayAcknowledgement = unexpected("replay")
        override fun admit(receipt: SupporterEventReceipt, expectedWriterEpoch: Long, now: Instant): SupporterRecoveryAdmission = unexpected("admit")
        override fun admitPending(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt,
            now: Instant): SupporterRecoveryAdmission = unexpected("admitPending")
        override fun admitRetry(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt,
            now: Instant): SupporterRecoveryAdmission = unexpected("admitRetry")
        override fun backoff(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt,
            now: Instant): SupporterRecoverySnapshot = unexpected("backoff")
        override fun quarantine(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt,
            now: Instant, reason: SupporterRecoveryReason): SupporterRecoverySnapshot = unexpected("quarantine")
        override fun complete(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt): SupporterRecoverySnapshot = unexpected("complete")
    }

    companion object {
        private val key = SupporterEventKey(SupporterPlatform.KOFI, "validation-projected-original")
        private val digestA = "a".repeat(64)
        private val digestB = "b".repeat(64)
        private val original = SupporterEventReceipt(key, digestA, SupporterReceiptState.RECEIVED)
    }
}
