package com.floating.lyrics.core.supporters

import java.time.Instant
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue

/** Existing publication interface/schema; the caller, not this adapter, owns the client. */
internal class DynamoSupporterRecoveryJournal(client: DynamoDbClient, settings: SupporterDynamoSettings) : SupporterRecoveryJournal {
    private val engine = DynamoSupporterJournalEngine(client, settings, SupporterJournalPhase.PUBLICATION)

    override fun read(receipt: SupporterEventReceipt): SupporterRecoverySnapshot? = engine.read(receipt.binding())?.publication()
    override fun readReplay(receipt: SupporterEventReceipt, expectedRecoveryRevision: Long,
                            replayRequestId: String): SupporterRecoveryReplayAcknowledgement? =
        engine.readReplay(receipt.binding(), expectedRecoveryRevision, replayRequestId)
    override fun replay(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt, expectedRecoveryRevision: Long,
                        replayRequestId: String): SupporterRecoveryReplayAcknowledgement =
        engine.replay(snapshot.journal(), receipt.binding(), expectedRecoveryRevision, replayRequestId)
    override fun admit(receipt: SupporterEventReceipt, expectedWriterEpoch: Long, now: Instant): SupporterRecoveryAdmission =
        engine.admit(receipt.binding(), expectedWriterEpoch, now).publication()
    override fun admitPending(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt, now: Instant): SupporterRecoveryAdmission =
        engine.admitPending(snapshot.journal(), receipt.binding(), now).publication()
    override fun admitRetry(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt, now: Instant): SupporterRecoveryAdmission =
        engine.admitRetry(snapshot.journal(), receipt.binding(), now).publication()
    override fun backoff(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt, now: Instant): SupporterRecoverySnapshot =
        engine.backoff(snapshot.journal(), receipt.binding(), now).publication()
    override fun quarantine(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt, now: Instant,
                            reason: SupporterRecoveryReason): SupporterRecoverySnapshot =
        engine.quarantine(snapshot.journal(), receipt.binding(), now, reason.journal()).publication()
    override fun complete(snapshot: SupporterRecoverySnapshot, receipt: SupporterEventReceipt): SupporterRecoverySnapshot =
        engine.complete(snapshot.journal(), receipt.binding()).publication()

    /** Intake checks the existing conflicted run without changing any of its rows. */
    internal fun receiveAfdianReconciliation(
        snapshot: SupporterRecoverySnapshot,
        receipt: SupporterEventReceipt,
        parent: Map<String, AttributeValue>,
        observation: Map<String, AttributeValue>,
    ) = engine.receiveAfdianReconciliation(snapshot.journal(), receipt.binding(), parent, observation)

    private fun SupporterEventReceipt.binding() = SupporterJournalReceipt(key, rawPayloadSha256,
        if (state == SupporterReceiptState.APPLIED) SupporterJournalReceiptState.COMPLETE else SupporterJournalReceiptState.PENDING,
        recognitionVersion, catalogVersion)

    private fun SupporterRecoveryReason.journal() = when (this) {
        SupporterRecoveryReason.PUBLICATION_UNCONFIRMED -> SupporterJournalReason.UNCONFIRMED
        SupporterRecoveryReason.PUBLICATION_CONFLICT -> SupporterJournalReason.CONFLICT
    }

    private fun SupporterRecoverySnapshot.journal() = SupporterJournalSnapshot(key, rawPayloadSha256, state, revision,
        runId, attemptId, attemptCount, expectedWriterEpoch, admittedAtEpochMillis, recognitionVersion, catalogVersion,
        previousAttemptId, reasonCode?.journal(), backoffAtEpochMillis, nextAttemptAtEpochMillis,
        alert?.let { SupporterJournalAlert(it.kind, it.delivery) }, quarantinedAtEpochMillis, previousRunId,
        runBaseRevision, replayRequestId)

    private fun SupporterJournalSnapshot.publication(): SupporterRecoverySnapshot {
        if (mappingDeclarationSha256 != null) throw SupportersUnavailableException()
        return SupporterRecoverySnapshot(key, rawPayloadSha256, state, revision, runId, attemptId, attemptCount,
            expectedWriterEpoch ?: throw SupportersUnavailableException(), admittedAtEpochMillis, recognitionVersion,
            catalogVersion, previousAttemptId, reasonCode?.let { when (it) {
                SupporterJournalReason.UNCONFIRMED -> SupporterRecoveryReason.PUBLICATION_UNCONFIRMED
                SupporterJournalReason.CONFLICT -> SupporterRecoveryReason.PUBLICATION_CONFLICT
            } }, backoffAtEpochMillis, nextAttemptAtEpochMillis, alert?.let { SupporterRecoveryAlert(it.kind, it.delivery) },
            quarantinedAtEpochMillis, previousRunId, runBaseRevision, replayRequestId)
    }

    private fun SupporterJournalAdmission.publication() = SupporterRecoveryAdmission(snapshot.publication(), owned)
}
