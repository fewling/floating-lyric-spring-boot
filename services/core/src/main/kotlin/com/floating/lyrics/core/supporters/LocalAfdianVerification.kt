package com.floating.lyrics.core.supporters

import java.time.Clock
import java.time.Instant

internal data class LocalAfdianVerificationResult(
    val ingress: SupporterIngressRecord,
    val verification: SupporterVerificationSnapshot?,
)

internal data class LocalAfdianVerificationReplayResult(
    val inspection: LocalAfdianVerificationResult,
    val acknowledgement: SupporterRecoveryReplayAcknowledgement,
)

/** One original hint/claim per call. Verification never writes the public catalog. */
internal class LocalAfdianVerificationCoordinator(
    private val inbox: AuthenticatedSupporterInbox,
    private val journal: SupporterVerificationJournal,
    private val provider: LocalAfdianProvider,
    private val clock: Clock,
) {
    fun inspect(key: SupporterEventKey, expectedDigest: String? = null): LocalAfdianVerificationResult =
        LocalAfdianVerificationInspection.inspect(inbox, journal, key, expectedDigest)

    /** HTTP may admit a never-started hint, but cannot consume a retry/backoff reservation. */
    fun verify(key: SupporterEventKey, expectedDigest: String? = null, initialOnly: Boolean = false): LocalAfdianVerificationResult {
        val current = inspect(key, expectedDigest)
        val original = current.ingress
        if (original is SupporterIngressRecord.Mapped) return current
        original as SupporterIngressRecord.Unverified
        val identity = original.hint.identity
        val snapshot = current.verification
        if (snapshot?.state == SupporterVerificationState.QUARANTINED || (initialOnly && snapshot != null)) return current
        val admittedAt = clock.instant()
        val began = System.nanoTime()
        val admission = when {
            snapshot == null -> journal.admit(identity, admittedAt)
            snapshot.state == SupporterVerificationState.PENDING -> journal.admitPending(snapshot, identity, admittedAt)
            snapshot.state == SupporterVerificationState.RUNNING -> {
                val due = SupporterRecoveryPolicy.reservationDeadline(checkNotNull(snapshot.admittedAtEpochMillis))
                if (SupporterRecoveryPolicy.epochMillis(admittedAt) < due) return current
                if (snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) {
                    journal.quarantine(snapshot, identity, admittedAt)
                    return inspect(key, identity.rawPayloadSha256)
                }
                journal.admitRetry(snapshot, identity, admittedAt)
            }
            snapshot.state == SupporterVerificationState.BACKOFF -> {
                if (SupporterRecoveryPolicy.epochMillis(admittedAt) < checkNotNull(snapshot.nextAttemptAtEpochMillis)) return current
                journal.admitRetry(snapshot, identity, admittedAt)
            }
            else -> throw SupporterStoreUnconfirmedException()
        }
        if (!admission.owned) return inspect(key, identity.rawPayloadSha256)
        val event = try {
            val source = provider.verify(key.eventId, admittedAt)
            val mapping = LocalAfdianRecognition.map(source, admittedAt)
            // This current private first-recognition cohort does not invent provider chronology.
            SyntheticMappedSupporterEvent(key, original.hint.rawPayloadBytes(), mapping, 0L)
        } catch (_: Exception) {
            // One admitted Clock sample plus actual monotonic work elapsed; no product clock override
            // and no second Clock read is needed on the existing replay/unpaid seams.
            val elapsed = System.nanoTime() - began
            if (elapsed < 0L) throw SupporterStoreUnconfirmedException()
            val outcomeAt = try { admittedAt.plusNanos(elapsed) }
            catch (_: Exception) { throw SupporterStoreUnconfirmedException() }
            if (admission.snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) {
                journal.quarantine(admission.snapshot, identity, outcomeAt)
            } else journal.backoff(admission.snapshot, identity, outcomeAt)
            return inspect(key, identity.rawPayloadSha256)
        }
        // Completion may have committed even when its acknowledgement/readback is lost.
        // Never turn that uncertainty into a new backoff or an assertion of rollback.
        journal.complete(admission.snapshot, identity, event)
        return inspect(key, identity.rawPayloadSha256)
    }

    /** Exact durable replay declaration only; never provider work, publication or a Clock sample. */
    fun replay(key: SupporterEventKey, revision: Long, requestId: String): LocalAfdianVerificationReplayResult {
        SupporterRecoveryPolicy.validateReplayRequest(revision, requestId)
        val current = inspect(key)
        val identity = identity(current.ingress)
        val previous = journal.readReplay(identity, revision, requestId)
        if (previous != null) return LocalAfdianVerificationReplayResult(current, previous)
        if (current.ingress !is SupporterIngressRecord.Unverified) throw SupporterStoreConflictException()
        val snapshot = current.verification ?: throw SupporterStoreConflictException()
        val acknowledgement = journal.replay(snapshot, identity, revision, requestId)
        return LocalAfdianVerificationReplayResult(inspect(key, identity.rawPayloadSha256), acknowledgement)
    }


    private fun identity(record: SupporterIngressRecord): SupporterHintIdentity = when (record) {
        is SupporterIngressRecord.Unverified -> record.hint.identity
        is SupporterIngressRecord.Mapped -> SupporterHintIdentity(record.receipt.key, record.receipt.rawPayloadSha256)
    }
}

/** Read-only reconciliation, shared by operator inspection and verification ownership decisions. */
internal object LocalAfdianVerificationInspection {
    fun inspect(inbox: AuthenticatedSupporterInbox, journal: SupporterVerificationJournal, key: SupporterEventKey, expectedDigest: String? = null): LocalAfdianVerificationResult {
        var original = original(inbox, key, expectedDigest)
        val identity = identity(original)
        // The original mapped record/digest has already been fully validated. An
        // oversized verification key cannot exist, unlike a missing/failed read.
        // Raw hints still require the strict representable key before persistence.
        val snapshot = if (original is SupporterIngressRecord.Mapped &&
            SupporterVerificationKeys.headKeyIfFits(identity.key) == null) null else journal.read(identity)
        if (original is SupporterIngressRecord.Unverified && snapshot?.state == SupporterVerificationState.VERIFIED) {
            // The event read can precede an atomic handoff which the journal read observes.
            original = original(inbox, key, identity.rawPayloadSha256)
            if (original !is SupporterIngressRecord.Mapped) throw SupporterStoreUnconfirmedException()
        }
        if (original is SupporterIngressRecord.Mapped && snapshot != null &&
            (snapshot.state != SupporterVerificationState.VERIFIED ||
                snapshot.mappingDeclarationSha256 != original.mappingDeclarationSha256)) {
            throw SupporterStoreUnconfirmedException()
        }
        return LocalAfdianVerificationResult(original, snapshot)
    }

    private fun original(inbox: AuthenticatedSupporterInbox, key: SupporterEventKey, expectedDigest: String?): SupporterIngressRecord {
        val record = inbox.ingress(key) ?: throw SupporterStoreUnconfirmedException()
        val identity = identity(record)
        if (identity.key != key || (expectedDigest != null && identity.rawPayloadSha256 != expectedDigest)) {
            throw SupporterStoreConflictException()
        }
        return record
    }

    private fun identity(record: SupporterIngressRecord): SupporterHintIdentity = when (record) {
        is SupporterIngressRecord.Unverified -> record.hint.identity
        is SupporterIngressRecord.Mapped -> SupporterHintIdentity(record.receipt.key, record.receipt.rawPayloadSha256)
    }
}
