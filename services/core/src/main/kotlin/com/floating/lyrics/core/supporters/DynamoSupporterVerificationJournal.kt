package com.floating.lyrics.core.supporters

import java.time.Instant
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue

/** Same journal engine and inbox, typed for verification rather than publication. Caller owns the client. */
internal class DynamoSupporterVerificationJournal(
    client: DynamoDbClient,
    settings: SupporterDynamoSettings,
    mappedItemFactory: (SyntheticMappedSupporterEvent) -> Map<String, AttributeValue>,
) : SupporterVerificationJournal {
    private val engine = DynamoSupporterJournalEngine(client, settings, SupporterJournalPhase.VERIFICATION, mappedItemFactory)

    override fun read(identity: SupporterHintIdentity): SupporterVerificationSnapshot? =
        engine.read(identity.binding())?.let(::SupporterVerificationSnapshot)

    override fun admit(identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission =
        engine.admit(identity.binding(), null, now).typed()

    override fun admitPending(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission =
        engine.admitPending(snapshot.journal, identity.binding(), now).typed()

    override fun admitRetry(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationAdmission =
        engine.admitRetry(snapshot.journal, identity.binding(), now).typed()

    override fun backoff(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant): SupporterVerificationSnapshot =
        SupporterVerificationSnapshot(engine.backoff(snapshot.journal, identity.binding(), now))

    override fun quarantine(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity, now: Instant,
                            reason: SupporterVerificationReason): SupporterVerificationSnapshot =
        SupporterVerificationSnapshot(engine.quarantine(snapshot.journal, identity.binding(), now, when (reason) {
            SupporterVerificationReason.PROVIDER_UNAVAILABLE -> SupporterJournalReason.UNCONFIRMED
            SupporterVerificationReason.DECLARATION_CONFLICT -> SupporterJournalReason.CONFLICT
        }))

    override fun readReplay(identity: SupporterHintIdentity, expectedRecoveryRevision: Long,
                            replayRequestId: String): SupporterRecoveryReplayAcknowledgement? =
        engine.readReplay(identity.binding(), expectedRecoveryRevision, replayRequestId)

    override fun replay(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity,
                        expectedRecoveryRevision: Long, replayRequestId: String): SupporterRecoveryReplayAcknowledgement =
        engine.replay(snapshot.journal, identity.binding(), expectedRecoveryRevision, replayRequestId)

    override fun complete(snapshot: SupporterVerificationSnapshot, identity: SupporterHintIdentity,
                          event: SyntheticMappedSupporterEvent): SupporterVerificationSnapshot =
        SupporterVerificationSnapshot(engine.completeVerification(snapshot.journal, identity, event))

    private fun SupporterHintIdentity.binding(): SupporterJournalReceipt =
        SupporterJournalReceipt(key, rawPayloadSha256, SupporterJournalReceiptState.PENDING)

    private fun SupporterJournalAdmission.typed(): SupporterVerificationAdmission =
        SupporterVerificationAdmission(SupporterVerificationSnapshot(snapshot), owned)
}
