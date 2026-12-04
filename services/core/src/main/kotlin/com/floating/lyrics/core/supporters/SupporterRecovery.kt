package com.floating.lyrics.core.supporters

import java.time.Clock
import java.time.Instant

internal enum class SupporterRecoveryState { PENDING, RUNNING, BACKOFF, QUARANTINED, APPLIED, UNCONFIRMED }

internal enum class SupporterRecoveryReason { PUBLICATION_UNCONFIRMED, PUBLICATION_CONFLICT }

/** A stored local-journal notice, never evidence of external alert delivery. */
internal data class SupporterRecoveryAlert(val kind: String, val delivery: String) {
    init {
        if ((kind != retryExhaustedUnconfirmed && kind != publicationConflict) || delivery != localJournalOnly) {
            throw SupportersUnavailableException()
        }
    }

    companion object {
        const val retryExhaustedUnconfirmed = "RETRY_EXHAUSTED_UNCONFIRMED"
        const val publicationConflict = "PUBLICATION_CONFLICT"
        const val localJournalOnly = "LOCAL_JOURNAL_ONLY"
    }
}

/** Reversible synthetic scheduling policy, not a production/provider SLO. */
internal object SupporterRecoveryPolicy {
    const val maxAttempts = 3L

    fun delayMillis(attemptCount: Long): Long = when (attemptCount) {
        1L -> 5_000L
        2L -> 30_000L
        else -> throw SupportersUnavailableException()
    }

    fun epochMillis(now: Instant): Long {
        val value = try { now.toEpochMilli() } catch (_: ArithmeticException) { throw SupportersUnavailableException() }
        if (value < 0L) throw SupportersUnavailableException()
        return value
    }

    /** Scheduling reservation only, never cancellation or proof of rollback. */
    fun reservationDeadline(admittedAtEpochMillis: Long): Long {
        if (admittedAtEpochMillis < 0L) throw SupportersUnavailableException()
        return try { Math.addExact(admittedAtEpochMillis, 300_000L) }
        catch (_: ArithmeticException) { throw SupportersUnavailableException() }
    }

    fun validateReplayRequest(revision: Long, requestId: String) {
        if (revision < 1L || !requestId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            throw SupporterStoreConflictException()
        }
    }
}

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
    val attemptId: String?,
    val attemptCount: Long,
    val expectedWriterEpoch: Long,
    val admittedAtEpochMillis: Long?,
    val recognitionVersion: Long? = null,
    val catalogVersion: Long? = null,
    val previousAttemptId: String? = null,
    val reasonCode: SupporterRecoveryReason? = null,
    val backoffAtEpochMillis: Long? = null,
    val nextAttemptAtEpochMillis: Long? = null,
    val alert: SupporterRecoveryAlert? = null,
    val quarantinedAtEpochMillis: Long? = null,
    val previousRunId: String? = null,
    val runBaseRevision: Long = 0L,
    val replayRequestId: String? = null,
)

internal data class SupporterRecoveryReplayAcknowledgement(
    val requestId: String,
    val fromRevision: Long,
    val toRevision: Long,
    val newRunId: String,
)

internal data class SupporterRecoveryReplayResult(
    val receipt: SupporterEventReceipt,
    val acknowledgement: SupporterRecoveryReplayAcknowledgement,
)

internal data class SupporterRecoveryInspection(
    val receipt: SupporterEventReceipt,
    val snapshot: SupporterRecoverySnapshot?,
)

internal data class SupporterRecoveryAdmission(
    val snapshot: SupporterRecoverySnapshot,
    val owned: Boolean,
)

/** SDK-free exact-key bookkeeping, separate from the original publication request. */
internal interface SupporterRecoveryJournal {
    fun read(receipt: SupporterEventReceipt): SupporterRecoverySnapshot?

    /** Immutable exact declaration lookup; independent of the current head. */
    fun readReplay(
        receipt: SupporterEventReceipt,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayAcknowledgement?

    /** Atomically link a new pending run without admitting or publishing work. */
    fun replay(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayAcknowledgement

    /** Ownership is acknowledged only after exact durable admission readback. */
    fun admit(
        receipt: SupporterEventReceipt,
        expectedWriterEpoch: Long,
        now: Instant,
    ): SupporterRecoveryAdmission

    /** The first real attempt of an already acknowledged pending replay run. */
    fun admitPending(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        now: Instant,
    ): SupporterRecoveryAdmission

    /** Admit one due backoff/expired-running retry, retaining the preceding attempt. */
    fun admitRetry(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        now: Instant,
    ): SupporterRecoveryAdmission

    /** Record scheduling backoff, not proof that an uncertain effect rolled back. */
    fun backoff(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        now: Instant,
    ): SupporterRecoverySnapshot

    /** Persist a local exhausted/conflict notice; no delivery or rollback claim. */
    fun quarantine(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        now: Instant,
        reason: SupporterRecoveryReason = SupporterRecoveryReason.PUBLICATION_UNCONFIRMED,
    ): SupporterRecoverySnapshot

    /** Promote only an exactly confirmed original APPLIED receipt. */
    fun complete(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
    ): SupporterRecoverySnapshot
}

/** Keyed bounded recovery bookkeeping; no discovery or background worker. */
internal class SupporterRecoveryCoordinator(
    private val events: SharedSupporterStore,
    private val journal: SupporterRecoveryJournal,
    private val clock: Clock,
) {
    /** No admission, promotion, clock sampling or metadata write occurs here. */
    fun inspect(key: SupporterEventKey): SupporterRecoveryInspection {
        val receipt = currentReceipt(key)
        return SupporterRecoveryInspection(receipt, journal.read(receipt))
    }

    /** Replay acknowledges bookkeeping only; it never samples the scheduling clock. */
    fun replay(
        key: SupporterEventKey,
        expectedRecoveryRevision: Long,
        replayRequestId: String,
    ): SupporterRecoveryReplayResult {
        SupporterRecoveryPolicy.validateReplayRequest(expectedRecoveryRevision, replayRequestId)
        val receipt = currentReceipt(key)
        val existing = journal.readReplay(receipt, expectedRecoveryRevision, replayRequestId)
        if (existing != null) return SupporterRecoveryReplayResult(currentReceipt(key, receipt.rawPayloadSha256), existing)
        if (receipt.state != SupporterReceiptState.RECEIVED) throw SupporterStoreConflictException()
        val snapshot = journal.read(receipt) ?: throw SupporterStoreConflictException()
        if (snapshot.state != SupporterRecoveryState.QUARANTINED || snapshot.revision != expectedRecoveryRevision) {
            // An identical replay may have atomically advanced the head after
            // our first acknowledgement lookup. Never reset that accepted run.
            val raced = journal.readReplay(receipt, expectedRecoveryRevision, replayRequestId)
                ?: throw SupporterStoreConflictException()
            return SupporterRecoveryReplayResult(currentReceipt(key, receipt.rawPayloadSha256), raced)
        }
        val acknowledgement = journal.replay(snapshot, receipt, expectedRecoveryRevision, replayRequestId)
        return SupporterRecoveryReplayResult(currentReceipt(key, receipt.rawPayloadSha256), acknowledgement)
    }

    fun recover(
        key: SupporterEventKey,
        expectedWriterEpoch: Long,
        expectedRawPayloadSha256: String? = null,
    ): SupporterRecoveryResult {
        if (expectedWriterEpoch < 1L ||
            expectedRawPayloadSha256?.matches(Regex("[0-9a-f]{64}")) == false) throw SupporterStoreConflictException()
        // Discovery callers carry their validated original digest across this
        // first read too; never silently baseline another receipt before admission.
        val received = currentReceipt(key, expectedRawPayloadSha256)
        val existing = journal.read(received)
        if (received.state == SupporterReceiptState.APPLIED) return applied(received, existing)
        if (existing != null) {
            val observation = observed(received, existing, expectedWriterEpoch)
            if (observation.state == SupporterRecoveryState.PENDING) {
                val admission = journal.admitPending(existing, observation.receipt, clock.instant())
                if (!admission.owned) return observed(observation.receipt, admission.snapshot, expectedWriterEpoch)
                return publish(admission.snapshot, observation.receipt, expectedWriterEpoch)
            }
            if (observation.state != SupporterRecoveryState.BACKOFF && observation.state != SupporterRecoveryState.RUNNING) return observation
            val now = clock.instant()
            val at = SupporterRecoveryPolicy.epochMillis(now)
            if (observation.state == SupporterRecoveryState.RUNNING) {
                if (at < SupporterRecoveryPolicy.reservationDeadline(checkNotNull(existing.admittedAtEpochMillis))) return observation
                if (existing.attemptCount >= SupporterRecoveryPolicy.maxAttempts) {
                    return recordSchedulingOutcome(existing, observation.receipt, now)
                }
            } else if (at < checkNotNull(existing.nextAttemptAtEpochMillis)) return observation
            val retry = journal.admitRetry(existing, observation.receipt, now)
            if (!retry.owned) return observed(observation.receipt, retry.snapshot, expectedWriterEpoch)
            return publish(retry.snapshot, observation.receipt, expectedWriterEpoch)
        }

        val admission = journal.admit(received, expectedWriterEpoch, clock.instant())
        if (!admission.owned) return observed(received, admission.snapshot, expectedWriterEpoch)
        return publish(admission.snapshot, received, expectedWriterEpoch)
    }

    private fun publish(
        snapshot: SupporterRecoverySnapshot,
        received: SupporterEventReceipt,
        expectedWriterEpoch: Long,
    ): SupporterRecoveryResult {
        var publicationError: Exception? = null
        try {
            events.publish(received.key, expectedWriterEpoch)
        } catch (error: Exception) {
            publicationError = error
        }
        // Even a returned publication acknowledgement is reconciled through the
        // original journal. No missing/received read is called a rollback.
        val confirmed = currentReceipt(received.key, received.rawPayloadSha256)
        if (confirmed.state == SupporterReceiptState.APPLIED) return applied(confirmed, snapshot)
        val reason = if (publicationError is SupporterStoreConflictException) SupporterRecoveryReason.PUBLICATION_CONFLICT
            else SupporterRecoveryReason.PUBLICATION_UNCONFIRMED
        return recordSchedulingOutcome(snapshot, confirmed, clock.instant(), reason)
    }

    private fun recordSchedulingOutcome(
        snapshot: SupporterRecoverySnapshot,
        confirmed: SupporterEventReceipt,
        now: Instant,
        reason: SupporterRecoveryReason = SupporterRecoveryReason.PUBLICATION_UNCONFIRMED,
    ): SupporterRecoveryResult {
        val scheduled = try {
            if (reason == SupporterRecoveryReason.PUBLICATION_CONFLICT || snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) {
                journal.quarantine(snapshot, confirmed, now, reason)
            } else journal.backoff(snapshot, confirmed, now)
        } catch (error: SupporterStoreUnconfirmedException) {
            val current = currentReceipt(confirmed.key, confirmed.rawPayloadSha256)
            if (current.state != SupporterReceiptState.APPLIED) throw error
            val latest = journal.read(current) ?: throw SupporterStoreUnconfirmedException()
            return applied(current, latest)
        }
        return SupporterRecoveryResult(scheduled.state, scheduled.attemptCount, confirmed)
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
        // A non-owner never publishes or recursively admits another attempt.
        if (snapshot.state != SupporterRecoveryState.PENDING && snapshot.state != SupporterRecoveryState.RUNNING &&
            snapshot.state != SupporterRecoveryState.BACKOFF &&
            snapshot.state != SupporterRecoveryState.QUARANTINED) {
            throw SupportersUnavailableException()
        }
        return SupporterRecoveryResult(snapshot.state, snapshot.attemptCount, current)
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
