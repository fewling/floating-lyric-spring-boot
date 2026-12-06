package com.floating.lyrics.core.supporters

internal enum class AfdianPendingOutcome {
    APPLIED, PENDING, BACKOFF, RUNNING, QUARANTINED, CONFLICT, UNCONFIRMED, UNAVAILABLE,
}

internal data class AfdianPendingCandidateResult(
    val candidate: SupporterPendingCandidate,
    val outcome: AfdianPendingOutcome,
    val originalIngressValidated: Boolean,
    val verification: SupporterVerificationSnapshot? = null,
    val recovery: SupporterRecoveryResult? = null,
    val receipt: SupporterEventReceipt? = null,
)

internal data class AfdianPendingProcessingPage(
    val discovery: SupporterPendingPage,
    val results: List<AfdianPendingCandidateResult>,
)

/** One discovered page, one bounded verification and existing R1 decision per original candidate. */
internal class AfdianPendingProcessor(
    private val discovery: SupporterPendingDiscovery,
    private val inbox: AuthenticatedSupporterInbox,
    private val verification: LocalAfdianVerificationCoordinator,
    private val recovery: SupporterRecoveryCoordinator,
) {
    fun process(request: SupporterPendingRequest, expectedWriterEpoch: Long): AfdianPendingProcessingPage {
        require(request.platform == SupporterPlatform.AFDIAN)
        if (expectedWriterEpoch < 1L) throw SupporterStoreConflictException()
        val budget = SupporterPendingDiscoveryBudget()
        val page = discovery.discover(request, budget)
        if (page.platform != SupporterPlatform.AFDIAN || page.evaluatedCount > request.maxEvaluatedItems) {
            throw SupportersUnavailableException()
        }
        // The read-only discovery/encoding admission finishes before effects. Its budget
        // is not a whole processing deadline and does not cancel or roll back writes.
        val json = SupporterCatalogFormat
        val candidates = json.mapper.createArrayNode()
        for (candidate in page.candidates) {
            candidates.add(json.mapper.createObjectNode().put("platform", candidate.key.platform.wireName)
                .put("eventId", candidate.key.eventId).put("rawPayloadSha256", candidate.rawPayloadSha256))
        }
        val encoded = json.mapper.createObjectNode().put("platform", page.platform.wireName)
            .put("evaluatedCount", page.evaluatedCount).put("returnedCount", page.returnedCount)
            .put("queryCount", page.queryCount).put("endOfPass", page.endOfPass)
            .put("receiptsValidated", false).put("publicationPerformed", false).put("absenceProvesRollback", false)
        encoded.set("candidates", candidates)
        page.continuation?.let { encoded.put("continuation", it) } ?: encoded.putNull("continuation")
        budget.acceptEncodedPage(json.encode(encoded).size)
        return AfdianPendingProcessingPage(page, page.candidates.map { processCandidate(it, expectedWriterEpoch) })
    }

    private fun processCandidate(candidate: SupporterPendingCandidate, epoch: Long): AfdianPendingCandidateResult {
        var validated = false
        var verified: SupporterVerificationSnapshot? = null
        var mapped: SupporterEventReceipt? = null
        return try {
            val original = inbox.ingress(candidate.key) ?: throw SupporterStoreUnconfirmedException()
            val identity = when (original) {
                is SupporterIngressRecord.Unverified -> original.hint.identity
                is SupporterIngressRecord.Mapped -> SupporterHintIdentity(original.receipt.key, original.receipt.rawPayloadSha256)
            }
            if (identity.key != candidate.key || identity.rawPayloadSha256 != candidate.rawPayloadSha256) {
                throw SupporterStoreConflictException()
            }
            validated = true
            val observed = verification.verify(candidate.key, candidate.rawPayloadSha256)
            verified = observed.verification
            val ingress = observed.ingress
            if (ingress is SupporterIngressRecord.Unverified) {
                val state = verified?.state ?: throw SupporterStoreUnconfirmedException()
                val outcome = when (state) {
                    SupporterVerificationState.PENDING -> AfdianPendingOutcome.PENDING
                    SupporterVerificationState.RUNNING -> AfdianPendingOutcome.RUNNING
                    SupporterVerificationState.BACKOFF -> AfdianPendingOutcome.BACKOFF
                    SupporterVerificationState.QUARANTINED -> AfdianPendingOutcome.QUARANTINED
                    SupporterVerificationState.VERIFIED -> throw SupporterStoreUnconfirmedException()
                }
                AfdianPendingCandidateResult(candidate, outcome, true, verified)
            } else {
                ingress as SupporterIngressRecord.Mapped
                mapped = ingress.receipt
                val applied = recovery.recover(candidate.key, epoch, expectedRawPayloadSha256 = candidate.rawPayloadSha256)
                if (applied.receipt.key != candidate.key || applied.receipt.rawPayloadSha256 != candidate.rawPayloadSha256) {
                    throw SupporterStoreConflictException()
                }
                val outcome = when (applied.state) {
                    SupporterRecoveryState.APPLIED -> AfdianPendingOutcome.APPLIED
                    SupporterRecoveryState.PENDING -> AfdianPendingOutcome.PENDING
                    SupporterRecoveryState.BACKOFF -> AfdianPendingOutcome.BACKOFF
                    SupporterRecoveryState.RUNNING -> AfdianPendingOutcome.RUNNING
                    SupporterRecoveryState.QUARANTINED -> AfdianPendingOutcome.QUARANTINED
                    SupporterRecoveryState.UNCONFIRMED -> AfdianPendingOutcome.UNCONFIRMED
                }
                AfdianPendingCandidateResult(candidate, outcome, true, verified, applied, applied.receipt)
            }
        } catch (_: SupporterStoreConflictException) {
            AfdianPendingCandidateResult(candidate, AfdianPendingOutcome.CONFLICT, validated, verified, receipt = mapped)
        } catch (_: SupporterStoreUnconfirmedException) {
            AfdianPendingCandidateResult(candidate, AfdianPendingOutcome.UNCONFIRMED, validated, verified, receipt = mapped)
        } catch (_: Exception) {
            AfdianPendingCandidateResult(candidate, AfdianPendingOutcome.UNAVAILABLE, validated, verified, receipt = mapped)
        }
    }
}
