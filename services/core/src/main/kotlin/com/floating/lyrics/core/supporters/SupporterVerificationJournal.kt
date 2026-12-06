package com.floating.lyrics.core.supporters

import java.time.Instant

internal enum class SupporterVerificationState { PENDING, RUNNING, BACKOFF, QUARANTINED, VERIFIED }
internal enum class SupporterVerificationReason { PROVIDER_UNAVAILABLE, DECLARATION_CONFLICT }
internal data class SupporterVerificationAlert(val kind: String, val delivery: String)

/** Verified means mapped inbox handoff only, never public publication. No writer epoch or public versions. */
@ConsistentCopyVisibility
internal data class SupporterVerificationSnapshot internal constructor(internal val journal: SupporterJournalSnapshot) {
    init {
        if (journal.expectedWriterEpoch != null || journal.recognitionVersion != null || journal.catalogVersion != null) {
            throw SupportersUnavailableException()
        }
    }
    val key: SupporterEventKey get() = journal.key
    val rawPayloadSha256: String get() = journal.rawPayloadSha256
    val state: SupporterVerificationState get() = when (journal.state) {
        SupporterRecoveryState.PENDING -> SupporterVerificationState.PENDING
        SupporterRecoveryState.RUNNING -> SupporterVerificationState.RUNNING
        SupporterRecoveryState.BACKOFF -> SupporterVerificationState.BACKOFF
        SupporterRecoveryState.QUARANTINED -> SupporterVerificationState.QUARANTINED
        SupporterRecoveryState.APPLIED -> SupporterVerificationState.VERIFIED
        SupporterRecoveryState.UNCONFIRMED -> throw SupportersUnavailableException()
    }
    val revision: Long get() = journal.revision
    val runId: String get() = journal.runId
    val attemptId: String? get() = journal.attemptId
    val attemptCount: Long get() = journal.attemptCount
    val admittedAtEpochMillis: Long? get() = journal.admittedAtEpochMillis
    val previousAttemptId: String? get() = journal.previousAttemptId
    val reasonCode: SupporterVerificationReason? get() = when (journal.reasonCode) {
        null -> null
        SupporterJournalReason.UNCONFIRMED -> SupporterVerificationReason.PROVIDER_UNAVAILABLE
        SupporterJournalReason.CONFLICT -> SupporterVerificationReason.DECLARATION_CONFLICT
    }
    val backoffAtEpochMillis: Long? get() = journal.backoffAtEpochMillis
    val nextAttemptAtEpochMillis: Long? get() = journal.nextAttemptAtEpochMillis
    val alert: SupporterVerificationAlert? get() = journal.alert?.let { SupporterVerificationAlert(it.kind, it.delivery) }
    val quarantinedAtEpochMillis: Long? get() = journal.quarantinedAtEpochMillis
    val previousRunId: String? get() = journal.previousRunId
    val runBaseRevision: Long get() = journal.runBaseRevision
    val replayRequestId: String? get() = journal.replayRequestId
    val mappingDeclarationSha256: String? get() = journal.mappingDeclarationSha256
}

internal data class SupporterVerificationAdmission(val snapshot: SupporterVerificationSnapshot, val owned: Boolean)

/** Typed verification phase on the shared inbox journal. No mapped receipt is invented for a hint. */
internal interface SupporterVerificationJournal {
    fun read(identity: SupporterHintIdentity): SupporterVerificationSnapshot?
    fun admit(identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission
    fun admitPending(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission
    fun admitRetry(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission
    fun backoff(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationSnapshot
    fun quarantine(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant,
                   reason: SupporterVerificationReason = SupporterVerificationReason.PROVIDER_UNAVAILABLE): SupporterVerificationSnapshot
    fun readReplay(identity: SupporterHintIdentity, expectedRecoveryRevision: Long,
                   replayRequestId: String): SupporterRecoveryReplayAcknowledgement?
    fun replay(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity,
               expectedRecoveryRevision: Long, replayRequestId: String): SupporterRecoveryReplayAcknowledgement
    fun complete(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity,
                 event: SyntheticMappedSupporterEvent): SupporterVerificationSnapshot
}
