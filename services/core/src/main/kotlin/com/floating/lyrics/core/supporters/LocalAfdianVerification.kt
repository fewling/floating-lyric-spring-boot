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
    private val captureRecognitions: () -> List<StoredSupporterRecognition>,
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
        // Snapshot BEFORE provider work. Unknown local state leaves the owned run unfinished;
        // do not invent version0 or mislabel a failed local read as provider unavailability.
        val baseline = captureRecognitions()
        val event = try {
            val source = provider.verify(key.eventId, admittedAt)
            val mapping = LocalAfdianRecognition.map(source, admittedAt)
            val currentRecognition = SupporterCatalogFormat.project(SupporterCatalogFormat.mapper.readTree(mapping))
            val previous = baseline.find { it.platform == currentRecognition.platform && it.key == currentRecognition.key }
            if (previous != null) {
                val next = currentRecognition.publicValue
                if (Instant.parse(next.get("supporterSince").stringValue()) !=
                    Instant.parse(previous.publicValue.get("supporterSince").stringValue()) ||
                    Instant.parse(next.get("lastSupportAt").stringValue()).isBefore(
                        Instant.parse(previous.publicValue.get("lastSupportAt").stringValue()))) {
                    throw SupporterStoreConflictException()
                }
            }
            SyntheticMappedSupporterEvent(key, original.hint.rawPayloadBytes(), mapping, previous?.version ?: 0L)
        } catch (error: Exception) {
            // One admitted Clock sample plus actual monotonic work elapsed; no product clock override
            // and no second Clock read is needed on the existing replay/unpaid seams.
            val elapsed = System.nanoTime() - began
            if (elapsed < 0L) throw SupporterStoreUnconfirmedException()
            val outcomeAt = try { admittedAt.plusNanos(elapsed) }
            catch (_: Exception) { throw SupporterStoreUnconfirmedException() }
            if (error is SupporterStoreConflictException || admission.snapshot.attemptCount >= SupporterRecoveryPolicy.maxAttempts) {
                journal.quarantine(admission.snapshot, identity, outcomeAt,
                    if (error is SupporterStoreConflictException) SupporterVerificationReason.DECLARATION_CONFLICT
                    else SupporterVerificationReason.PROVIDER_UNAVAILABLE)
            } else journal.backoff(admission.snapshot, identity, outcomeAt)
            return inspect(key, identity.rawPayloadSha256)
        }
        // Completion may have committed even when its acknowledgement/readback is lost.
        // Never turn that uncertainty into a new backoff or an assertion of rollback.
        journal.complete(admission.snapshot, identity, event)
        return inspect(key, identity.rawPayloadSha256)
    }

    /** Exact durable replay declaration only; never provider work, publication or a Clock sample. */
    fun replay(key: SupporterEventKey, revision: Long, requestId: String): LocalAfdianVerificationReplayResult =
        LocalAfdianVerificationReplay.replay(inbox, journal, key, revision, requestId)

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

/** Shared declaration seam for the coordinator and provider/Clock-free operator. */
internal object LocalAfdianVerificationReplay {
    fun replay(inbox: AuthenticatedSupporterInbox, journal: SupporterVerificationJournal, key: SupporterEventKey, revision: Long, requestId: String): LocalAfdianVerificationReplayResult {
        SupporterRecoveryPolicy.validateReplayRequest(revision, requestId)
        val current = LocalAfdianVerificationInspection.inspect(inbox, journal, key)
        val identity = identity(current.ingress)
        // No declaration can originate from a verification role whose key cannot
        // exist. This is a known non-replayable legacy record, not failed storage.
        if (current.ingress is SupporterIngressRecord.Mapped &&
            SupporterVerificationKeys.headKeyIfFits(identity.key) == null) throw SupporterStoreConflictException()
        val previous = journal.readReplay(identity, revision, requestId)
        if (previous != null) return LocalAfdianVerificationReplayResult(current, previous)
        if (current.ingress !is SupporterIngressRecord.Unverified) throw SupporterStoreConflictException()
        val snapshot = current.verification ?: throw SupporterStoreConflictException()
        val acknowledgement = journal.replay(snapshot, identity, revision, requestId)
        return LocalAfdianVerificationReplayResult(LocalAfdianVerificationInspection.inspect(inbox, journal, key, identity.rawPayloadSha256), acknowledgement)
    }

    private fun identity(record: SupporterIngressRecord): SupporterHintIdentity = when (record) {
        is SupporterIngressRecord.Unverified -> record.hint.identity
        is SupporterIngressRecord.Mapped -> SupporterHintIdentity(record.receipt.key, record.receipt.rawPayloadSha256)
    }
}
