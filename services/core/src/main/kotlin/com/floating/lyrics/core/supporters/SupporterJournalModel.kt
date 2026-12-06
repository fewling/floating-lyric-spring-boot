package com.floating.lyrics.core.supporters

import software.amazon.awssdk.services.dynamodb.model.AttributeValue

/** Internal work binding, never a fabricated provider/mapped receipt. */
internal enum class SupporterJournalReceiptState { PENDING, COMPLETE }
internal enum class SupporterJournalReason { UNCONFIRMED, CONFLICT }
internal data class SupporterJournalAlert(val kind: String, val delivery: String)

internal data class SupporterJournalReceipt(
    val key: SupporterEventKey,
    val rawPayloadSha256: String,
    val state: SupporterJournalReceiptState,
    val recognitionVersion: Long? = null,
    val catalogVersion: Long? = null,
    val mappingDeclarationSha256: String? = null,
    val completionItem: Map<String, AttributeValue>? = null,
)

/** Phase-neutral bookkeeping. APPLIED is internal completion, serialized by the phase codec. */
internal data class SupporterJournalSnapshot(
    val key: SupporterEventKey,
    val rawPayloadSha256: String,
    val state: SupporterRecoveryState,
    val revision: Long,
    val runId: String,
    val attemptId: String?,
    val attemptCount: Long,
    val expectedWriterEpoch: Long?,
    val admittedAtEpochMillis: Long?,
    val recognitionVersion: Long? = null,
    val catalogVersion: Long? = null,
    val previousAttemptId: String? = null,
    val reasonCode: SupporterJournalReason? = null,
    val backoffAtEpochMillis: Long? = null,
    val nextAttemptAtEpochMillis: Long? = null,
    val alert: SupporterJournalAlert? = null,
    val quarantinedAtEpochMillis: Long? = null,
    val previousRunId: String? = null,
    val runBaseRevision: Long = 0L,
    val replayRequestId: String? = null,
    val mappingDeclarationSha256: String? = null,
)

internal data class SupporterJournalAdmission(val snapshot: SupporterJournalSnapshot, val owned: Boolean)

internal enum class SupporterJournalPhase(val prefix: String, val kindPrefix: String) {
    PUBLICATION("retry", "supporter-recovery"),
    VERIFICATION("verify", "supporter-verification");

    val publication: Boolean get() = this == PUBLICATION
    val completedLiteral: String get() = if (publication) "APPLIED" else "VERIFIED"
    val exhaustedAlertKind: String get() = if (publication) SupporterRecoveryAlert.retryExhaustedUnconfirmed else "RETRY_EXHAUSTED_UNVERIFIED"
    val conflictAlertKind: String get() = if (publication) SupporterRecoveryAlert.publicationConflict else "DECLARATION_CONFLICT"

    fun reasonLiteral(reason: SupporterJournalReason): String = when (reason) {
        SupporterJournalReason.UNCONFIRMED -> if (publication) "PUBLICATION_UNCONFIRMED" else "PROVIDER_UNAVAILABLE"
        SupporterJournalReason.CONFLICT -> if (publication) "PUBLICATION_CONFLICT" else "DECLARATION_CONFLICT"
    }
}
