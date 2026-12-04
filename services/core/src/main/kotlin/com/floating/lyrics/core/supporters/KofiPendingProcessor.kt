package com.floating.lyrics.core.supporters

internal enum class KofiPendingOutcome {
    APPLIED, PENDING, BACKOFF, RUNNING, QUARANTINED, CONFLICT, UNCONFIRMED, UNAVAILABLE,
}

/** Safe observed outcome, never a fabricated zero-attempt receipt or rollback assertion. */
internal data class KofiPendingCandidateResult(
    val candidate: SupporterPendingCandidate,
    val outcome: KofiPendingOutcome,
    val originalReceiptValidated: Boolean,
    val recovery: SupporterRecoveryResult? = null,
)

internal data class KofiPendingProcessingPage(
    val discovery: SupporterPendingPage,
    val results: List<KofiPendingCandidateResult>,
)

/** One synthetic Ko-fi page and at most one existing R1 invocation per candidate. */
internal class KofiPendingProcessor(
    private val discovery: SupporterPendingDiscovery,
    private val events: SharedSupporterStore,
    private val recovery: SupporterRecoveryCoordinator,
) {
    fun process(request: SupporterPendingRequest, expectedWriterEpoch: Long): KofiPendingProcessingPage {
        require(request.platform == SupporterPlatform.KOFI)
        if (expectedWriterEpoch < 1L) throw SupporterStoreConflictException()
        val budget = SupporterPendingDiscoveryBudget()
        val page = discovery.discover(request, budget)
        if (page.platform != SupporterPlatform.KOFI || page.evaluatedCount > request.maxEvaluatedItems) {
            throw SupportersUnavailableException()
        }
        // Finish the read-only discovery/encoding budget before any effect.
        // R1 keeps its own bounded SDK calls and scheduling semantics; this is
        // not a whole-processing deadline and cannot cancel or roll back effects.
        val json = SupporterCatalogFormat
        val candidates = json.mapper.createArrayNode()
        for (candidate in page.candidates) {
            candidates.add(json.mapper.createObjectNode().put("platform", candidate.key.platform.wireName)
                .put("eventId", candidate.key.eventId).put("rawPayloadSha256", candidate.rawPayloadSha256))
        }
        val encodedPage = json.mapper.createObjectNode().put("platform", page.platform.wireName)
            .put("evaluatedCount", page.evaluatedCount).put("returnedCount", page.returnedCount)
            .put("queryCount", page.queryCount).put("endOfPass", page.endOfPass)
            .put("receiptsValidated", false).put("publicationPerformed", false).put("absenceProvesRollback", false)
        encodedPage.set("candidates", candidates)
        page.continuation?.let { encodedPage.put("continuation", it) } ?: encodedPage.putNull("continuation")
        budget.acceptEncodedPage(json.encode(encodedPage).size)
        return KofiPendingProcessingPage(page, page.candidates.map { processCandidate(it, expectedWriterEpoch) })
    }

    private fun processCandidate(candidate: SupporterPendingCandidate, epoch: Long): KofiPendingCandidateResult {
        var validated = false
        return try {
            // The real adapter reads/validates the full original payload and
            // mapped declaration. A projected Query row is never that proof.
            val original = try {
                events.receipt(candidate.key)
            } catch (_: Exception) {
                throw SupporterStoreUnconfirmedException()
            } ?: throw SupporterStoreUnconfirmedException()
            if (original.key != candidate.key || original.rawPayloadSha256 != candidate.rawPayloadSha256) {
                throw SupporterStoreConflictException()
            }
            validated = true
            val observed = recovery.recover(candidate.key, epoch,
                expectedRawPayloadSha256 = candidate.rawPayloadSha256)
            if (observed.receipt.key != candidate.key || observed.receipt.rawPayloadSha256 != candidate.rawPayloadSha256) {
                throw SupporterStoreConflictException()
            }
            val outcome = when (observed.state) {
                SupporterRecoveryState.APPLIED -> KofiPendingOutcome.APPLIED
                SupporterRecoveryState.PENDING -> KofiPendingOutcome.PENDING
                SupporterRecoveryState.BACKOFF -> KofiPendingOutcome.BACKOFF
                SupporterRecoveryState.RUNNING -> KofiPendingOutcome.RUNNING
                SupporterRecoveryState.QUARANTINED -> KofiPendingOutcome.QUARANTINED
                SupporterRecoveryState.UNCONFIRMED -> KofiPendingOutcome.UNCONFIRMED
            }
            KofiPendingCandidateResult(candidate, outcome, validated, observed)
        } catch (_: SupporterStoreConflictException) {
            KofiPendingCandidateResult(candidate, KofiPendingOutcome.CONFLICT, validated)
        } catch (_: SupporterStoreUnconfirmedException) {
            KofiPendingCandidateResult(candidate, KofiPendingOutcome.UNCONFIRMED, validated)
        } catch (_: Exception) {
            KofiPendingCandidateResult(candidate, KofiPendingOutcome.UNAVAILABLE, validated)
        }
    }
}
