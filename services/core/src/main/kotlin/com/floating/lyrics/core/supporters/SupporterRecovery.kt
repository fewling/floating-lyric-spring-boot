package com.floating.lyrics.core.supporters

import java.time.Clock
import java.time.Instant

internal enum class SupporterRecoveryState { RUNNING, APPLIED, UNCONFIRMED }

internal data class SupporterRecoveryResult(
    val state: SupporterRecoveryState,
    val attemptCount: Long,
    val receipt: SupporterEventReceipt,
)

/** One durable admission; no raw payload, mapped declaration or payment identity. */
internal data class SupporterRecoverySnapshot(
    val key: SupporterEventKey,
    val rawPayloadSha256: String,
    val state: SupporterRecoveryState,
    val revision: Long,
    val runId: String,
    val attemptId: String,
    val attemptCount: Long,
    val expectedWriterEpoch: Long,
    val admittedAtEpochMillis: Long,
    val recognitionVersion: Long? = null,
    val catalogVersion: Long? = null,
)

internal data class SupporterRecoveryAdmission(
    val snapshot: SupporterRecoverySnapshot,
    val owned: Boolean,
)

/** SDK-free exact-key bookkeeping, separate from the original publication request. */
internal interface SupporterRecoveryJournal {
    fun read(receipt: SupporterEventReceipt): SupporterRecoverySnapshot?

    /** Ownership is acknowledged only after exact durable admission readback. */
    fun admit(
        receipt: SupporterEventReceipt,
        expectedWriterEpoch: Long,
        now: Instant,
    ): SupporterRecoveryAdmission

    /** Promote only an exactly confirmed original APPLIED receipt. */
    fun complete(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
    ): SupporterRecoverySnapshot
}

/** First recovery seam: one durable attempt, not an expiry/backoff/replay worker. */
internal class SupporterRecoveryCoordinator(
    private val events: SharedSupporterStore,
    private val journal: SupporterRecoveryJournal,
    private val clock: Clock,
) {
    fun recover(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterRecoveryResult {
        if (expectedWriterEpoch < 1L) throw SupporterStoreConflictException()
        val received = currentReceipt(key)
        val existing = journal.read(received)
        if (received.state == SupporterReceiptState.APPLIED) return applied(received, existing)
        if (existing != null) return observed(received, existing, expectedWriterEpoch)

        val admission = journal.admit(received, expectedWriterEpoch, clock.instant())
        if (!admission.owned) return observed(received, admission.snapshot, expectedWriterEpoch)

        var publicationError: Exception? = null
        try {
            events.publish(key, expectedWriterEpoch)
        } catch (error: Exception) {
            publicationError = error
        }
        // Even a returned publication acknowledgement is reconciled through the
        // original journal. No missing/received read is called a rollback.
        val confirmed = currentReceipt(key, received.rawPayloadSha256)
        if (confirmed.state == SupporterReceiptState.APPLIED) return applied(confirmed, admission.snapshot)
        if (publicationError is SupporterStoreConflictException) throw publicationError
        return SupporterRecoveryResult(SupporterRecoveryState.UNCONFIRMED, admission.snapshot.attemptCount, confirmed)
    }

    private fun observed(
        receipt: SupporterEventReceipt,
        snapshot: SupporterRecoverySnapshot,
        expectedWriterEpoch: Long,
    ): SupporterRecoveryResult {
        // A manual/competing publication can finish after the first receipt read.
        val current = currentReceipt(receipt.key, receipt.rawPayloadSha256)
        if (current.state == SupporterReceiptState.APPLIED) return applied(current, snapshot)
        if (snapshot.state == SupporterRecoveryState.APPLIED) throw SupportersUnavailableException()
        if (snapshot.expectedWriterEpoch != expectedWriterEpoch) throw SupporterStoreConflictException()
        // This invocation does not own an existing claim. Expiry/retry policy is
        // deliberately not inferred from elapsed time in this first tracer.
        return SupporterRecoveryResult(SupporterRecoveryState.RUNNING, snapshot.attemptCount, current)
    }

    private fun applied(
        receipt: SupporterEventReceipt,
        snapshot: SupporterRecoverySnapshot?,
    ): SupporterRecoveryResult {
        // An event manually applied before recovery legitimately has no attempt.
        val count = if (snapshot == null) 0L else journal.complete(snapshot, receipt).attemptCount
        return SupporterRecoveryResult(SupporterRecoveryState.APPLIED, count, receipt)
    }

    private fun currentReceipt(key: SupporterEventKey, digest: String? = null): SupporterEventReceipt {
        val receipt = try { events.receipt(key) } catch (_: Exception) { throw SupporterStoreUnconfirmedException() }
            ?: throw SupporterStoreUnconfirmedException()
        if (receipt.key != key || (digest != null && receipt.rawPayloadSha256 != digest)) {
            throw SupporterStoreConflictException()
        }
        return receipt
    }
}
