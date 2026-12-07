package com.floating.lyrics.core.supporters

import java.time.Clock
import tools.jackson.databind.node.ObjectNode

internal data class LocalAfdianReconciliationResult(
    val observation: SupporterRecoveryResult?,
    val originalReceipt: SupporterEventReceipt?,
    val thisInvocationIntakeAttempted: Boolean,
)

/** A fresh observation, not a rebase of the quarantined original. Uses the one shared R1. */
internal class LocalAfdianReconciliationCoordinator(
    private val store: DynamoSupporterStore,
    private val journal: DynamoSupporterRecoveryJournal,
    private val provider: () -> LocalAfdianProvider,
    private val clock: Clock,
) {
    private val recovery = SupporterRecoveryCoordinator(store, journal, clock)

    fun reconcile(request: LocalAfdianReconciliationRequest): LocalAfdianReconciliationResult {
        // The winning immutable request outlives later baselines, provider outages and epoch changes.
        store.ingress(request.observationKey)?.let { return recoverWinning(request, it, intakeAttempted = false) }
        val parent = store.captureAfdianReconciliationParent(request)
        val original = parent.ingress.receipt
        if (original.state == SupporterReceiptState.APPLIED) {
            return LocalAfdianReconciliationResult(null, original, thisInvocationIntakeAttempted = false)
        }
        val quarantine = journal.read(original) ?: conflict()
        if (quarantine.state != SupporterRecoveryState.QUARANTINED ||
            quarantine.reasonCode != SupporterRecoveryReason.PUBLICATION_CONFLICT ||
            quarantine.revision != request.expectedRecoveryRevision || quarantine.expectedWriterEpoch != request.writerEpoch) conflict()

        // Validate the current local baseline/epoch before provider I/O; never invent an empty head.
        val baseline = store.captureAfdianReconciliationBaselines(request.writerEpoch)
        val now = clock.instant()
        val source = provider().verify(request.original.key.eventId, now)
        val mapping = LocalAfdianRecognition.map(source, now)
        val declaration = SupporterCatalogFormat.mapper.readTree(mapping) as ObjectNode
        val recognition = SupporterCatalogFormat.project(declaration)
        if (recognition.platform != parent.recognition.platform || recognition.key != parent.recognition.key) conflict()
        val expectedVersion = LocalAfdianRecognition.expectedRecognitionVersion(mapping, baseline)
        declaration.set(LocalAfdianReconciliationRequest.mappingField, request.toJson())
        val event = SyntheticMappedSupporterEvent(request.observationKey, request.rawPayloadBytes(),
            SupporterCatalogFormat.mapper.writeValueAsString(declaration), expectedVersion)
        // Atomic parent+quarantine+epoch fences. Unknown writes are reconciled only through the new row.
        val stored = store.receiveAfdianReconciliation(request, parent, quarantine, event)
        return recoverWinning(request, stored, intakeAttempted = true)
    }

    private fun recoverWinning(request: LocalAfdianReconciliationRequest, stored: SupporterIngressRecord,
        intakeAttempted: Boolean): LocalAfdianReconciliationResult {
        if (stored !is SupporterIngressRecord.Mapped || stored.reconciliation != request) conflict()
        val result = recovery.recover(request.observationKey, request.writerEpoch, stored.receipt.rawPayloadSha256)
        return LocalAfdianReconciliationResult(result, null, intakeAttempted)
    }

    private fun conflict(): Nothing = throw SupporterStoreConflictException()
}
