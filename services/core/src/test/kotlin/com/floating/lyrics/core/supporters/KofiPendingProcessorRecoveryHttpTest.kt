package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.AdmissionAckLoss
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.Delivery
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.PublicationTraffic
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.accept
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.assertPublicPrivacy
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.backoff
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.exhaustion
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.json
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.request
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.startApplication
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.started
import com.floating.lyrics.core.supporters.KofiPendingProcessorRecoveryTestSupport.withClients
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext

/** Real discovered processing; fixed scheduling clocks and labelled SDK faults are not TCP/provider or wall-time proof. */
@Tag("local-dynamodb")
class KofiPendingProcessorRecoveryHttpTest {
    @Test
    fun `discovered Ko-fi backoff survives ordinary restart without remapping or early readmission`() {
        val initialTraffic = PublicationTraffic()
        val restartedTraffic = PublicationTraffic()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val observed = startApplication(database.endpoint).use { context ->
                val admitted = admit(context, backoff)
                withClients(database.endpoint, initialTraffic) { clients ->
                    val consumer = clients.processor(started)
                    initialTraffic.withholdNextEffect()
                    val first = assertOutcome(consumer.process(request, 1), admitted.receipt, "BACKOFF", 1)
                    assertEquals(admitted.receipt, first.receipt)
                    val saved = checkNotNull(clients.journal.read(admitted.receipt))
                    assertEquals("BACKOFF", saved.state.name)
                    assertEquals(1L, saved.attemptCount)
                    assertEquals(1, initialTraffic.constructed.size)
                    assertEquals(1, initialTraffic.withheld.get())
                    assertEquals(0, initialTraffic.forwarded.get())
                    assertEquals(0, initialTraffic.completed.get())

                    // The same consumer observes the same due gate, not a new
                    // automatic slot. No sleep or scheduling clock is advanced.
                    val immediate = assertOutcome(consumer.process(request, 1), admitted.receipt, "BACKOFF", 1)
                    assertEquals(first, immediate)
                    assertEquals(saved, clients.journal.read(admitted.receipt))
                    assertEquals(1, initialTraffic.constructed.size)
                    assertUnchangedEmpty(context, admitted)
                    PendingObservation(admitted, saved)
                }
            }

            // All Spring/writer/discovery/journal clients have closed. Reopen
            // this exact owned dataset ordinarily, without reseeding or repair.
            database.stop()
            database.restart()
            startApplication(database.endpoint).use { context ->
                val applied = withClients(database.endpoint, restartedTraffic) { clients ->
                    assertEquals(observed.admission.receipt, clients.events.receipt(backoff.key))
                    assertEquals(observed.snapshot, clients.journal.read(observed.admission.receipt))
                    assertOutcome(clients.processor(started.plusSeconds(1)).process(request, 1),
                        observed.admission.receipt, "BACKOFF", 1)
                    assertTrue(restartedTraffic.constructed.isEmpty(), "Fresh clients before due time cannot construct an effect.")
                    assertUnchangedEmpty(context, observed.admission)

                    // +6s passes the existing five-second first delay. This is
                    // controlled policy time, never evidence of real elapsed time.
                    val due = assertOutcome(clients.processor(started.plusSeconds(6)).process(request, 1),
                        observed.admission.receipt, "APPLIED", 2)
                    assertEquals(SupporterReceiptState.APPLIED, due.receipt.state)
                    assertEquals(1L, due.receipt.recognitionVersion)
                    assertEquals(1L, due.receipt.catalogVersion)
                    assertEquals(due.receipt, clients.events.receipt(backoff.key))
                    assertEquals(1, restartedTraffic.constructed.size)
                    assertEquals(0, restartedTraffic.withheld.get())
                    assertEquals(1, restartedTraffic.forwarded.get())
                    assertEquals(1, restartedTraffic.completed.get())
                    val original = initialTraffic.constructed.single()
                    val retried = restartedTraffic.constructed.single()
                    assertFalse(original.clientRequestToken().isNullOrBlank())
                    assertEquals(original.clientRequestToken(), retried.clientRequestToken())
                    assertTrue(original.equalsBySdkFields(retried),
                        "Restart/backoff bookkeeping must not remap the original publication declaration.")

                    val page = publicPage(context)
                    assertEquals(json.readTree(backoff.publicItems), json.readTree(page.body()).get("items"))
                    assertPublicPrivacy(page.body())
                    val saved = checkNotNull(clients.journal.read(due.receipt))
                    assertEquals("APPLIED", saved.state.name)
                    assertEquals(2L, saved.attemptCount)
                    assertEquals(observed.snapshot.runId, saved.runId)
                    AppliedObservation(due.receipt, saved, page.body(), page.headers().firstValue("ETag").orElseThrow())
                }

                // Repeated form admission does not remap/republish an APPLIED
                // original. Another actual consumer sees no pending candidate.
                assertEquals(applied.receipt, accept(context, backoff))
                withClients(database.endpoint, restartedTraffic) { clients ->
                    val duplicate = clients.processor(started.plusSeconds(7)).process(request, 1)
                    assertTrue(duplicate.results.isEmpty())
                    assertEquals(0, duplicate.discovery.returnedCount)
                    assertEquals(applied.receipt, clients.events.receipt(backoff.key))
                    assertEquals(applied.snapshot, clients.journal.read(applied.receipt))
                    assertEquals(1, restartedTraffic.constructed.size)
                    assertEquals(1, restartedTraffic.forwarded.get())
                    assertEquals(1, restartedTraffic.completed.get())
                    val page = publicPage(context)
                    assertEquals(applied.body, page.body())
                    assertEquals(applied.etag, page.headers().firstValue("ETag").orElseThrow())
                    assertPublicPrivacy(page.body())
                }
            }
        }
    }

    @Test
    fun `discovered third admission survives discarded acknowledgement and quarantine never auto replays`() {
        val traffic = PublicationTraffic()
        val restartedTraffic = PublicationTraffic()
        val ackLoss = AdmissionAckLoss()
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val observed = startApplication(database.endpoint).use { context ->
                val admitted = admit(context, exhaustion)
                withClients(database.endpoint, traffic, ackLoss) { clients ->
                    traffic.withholdNextEffect()
                    assertOutcome(clients.processor(started).process(request, 1), admitted.receipt, "BACKOFF", 1)
                    val first = checkNotNull(clients.journal.read(admitted.receipt))
                    traffic.withholdNextEffect()
                    assertOutcome(clients.processor(started.plusSeconds(6)).process(request, 1), admitted.receipt, "BACKOFF", 2)
                    val second = checkNotNull(clients.journal.read(admitted.receipt))
                    assertEquals(first.attemptId, second.previousAttemptId)
                    assertEquals(first.runId, second.runId)

                    // +37s passes the existing second 30s delay. The metadata
                    // client really commits slot3, then deliberately discards its
                    // SDK ACK. Exact existing R1 readback, not rollback inference,
                    // can confirm ownership; publication itself is still withheld.
                    traffic.withholdNextEffect()
                    val third = assertOutcome(clients.processor(started.plusSeconds(37)).process(request, 1),
                        admitted.receipt, "QUARANTINED", 3)
                    assertEquals(admitted.receipt, third.receipt)
                    assertEquals(1, ackLoss.actualCommittedAdmissions.get())
                    assertEquals(1, ackLoss.acknowledgementsDiscarded.get())
                    assertEquals(3, traffic.constructed.size)
                    assertEquals(3, traffic.withheld.get())
                    assertEquals(0, traffic.forwarded.get())
                    assertEquals(0, traffic.completed.get())
                    val original = traffic.constructed.first()
                    assertFalse(original.clientRequestToken().isNullOrBlank())
                    for (attempt in traffic.constructed.drop(1)) {
                        assertEquals(original.clientRequestToken(), attempt.clientRequestToken())
                        assertTrue(original.equalsBySdkFields(attempt), "Consumed slots must retain the same original publication.")
                    }
                    val quarantined = checkNotNull(clients.journal.read(admitted.receipt))
                    assertEquals("QUARANTINED", quarantined.state.name)
                    assertEquals(3L, quarantined.attemptCount)
                    assertEquals(first.runId, quarantined.runId)
                    assertEquals(second.attemptId, quarantined.previousAttemptId)
                    assertEquals(admitted.receipt.rawPayloadSha256, quarantined.rawPayloadSha256)
                    assertEquals(SupporterRecoveryReason.PUBLICATION_UNCONFIRMED, quarantined.reasonCode)
                    assertNotNull(quarantined.quarantinedAtEpochMillis)
                    assertEquals(SupporterRecoveryAlert("RETRY_EXHAUSTED_UNCONFIRMED", "LOCAL_JOURNAL_ONLY"), quarantined.alert)
                    assertEquals(admitted.receipt, clients.events.receipt(exhaustion.key))
                    assertUnchangedEmpty(context, admitted)
                    PendingObservation(admitted, quarantined)
                }
            }

            database.stop()
            database.restart()
            startApplication(database.endpoint).use { context ->
                assertEquals(observed.admission.receipt, accept(context, exhaustion),
                    "An identical ingress retry is not authority to reset a quarantined run.")
                withClients(database.endpoint, restartedTraffic) { clients ->
                    assertEquals(observed.snapshot, clients.journal.read(observed.admission.receipt))
                    val consumer = clients.processor(started.plusSeconds(3600))
                    val late = assertOutcome(consumer.process(request, 1), observed.admission.receipt, "QUARANTINED", 3)
                    val repeated = assertOutcome(consumer.process(request, 1), observed.admission.receipt, "QUARANTINED", 3)
                    assertEquals(late, repeated)
                    assertEquals(observed.snapshot, clients.journal.read(observed.admission.receipt),
                        "Late processing must retain the same run/revision/attempt/history/alert, not auto-replay.")
                    assertEquals(observed.admission.receipt, clients.events.receipt(exhaustion.key))
                    assertTrue(restartedTraffic.constructed.isEmpty(), "A quarantined candidate cannot construct a fourth effect.")
                    assertEquals(0, restartedTraffic.forwarded.get())
                    assertEquals(0, restartedTraffic.completed.get())
                    assertEquals(3, traffic.constructed.size)
                    assertEquals(1, ackLoss.acknowledgementsDiscarded.get())
                    assertUnchangedEmpty(context, observed.admission)
                }
            }
        }
    }

    private fun assertOutcome(
        page: KofiPendingProcessingPage,
        received: SupporterEventReceipt,
        state: String,
        attempts: Long,
    ): SupporterRecoveryResult {
        assertEquals(1, page.discovery.returnedCount)
        assertEquals(1, page.results.size)
        val result = page.results.single()
        assertEquals(received.key, result.candidate.key)
        assertEquals(received.rawPayloadSha256, result.candidate.rawPayloadSha256)
        assertTrue(result.originalReceiptValidated, "A projected identity/digest is not enough to process a candidate.")
        assertEquals(state, result.outcome.name)
        return checkNotNull(result.recovery).also {
            assertEquals(state, it.state.name)
            assertEquals(attempts, it.attemptCount)
            assertEquals(received.key, it.receipt.key)
            assertEquals(received.rawPayloadSha256, it.receipt.rawPayloadSha256)
        }
    }

    private fun admit(context: ConfigurableApplicationContext, delivery: Delivery): AdmissionObservation {
        val store = context.getBean(SharedSupporterStore::class.java)
        store.initializeSynthetic(writerEpoch = 1)
        assertNull(store.receipt(delivery.key))
        val empty = publicPage(context)
        assertEquals(0, json.readTree(empty.body()).get("items").size())
        val received = accept(context, delivery)
        assertEquals(SupporterReceiptState.RECEIVED, received.state)
        assertNull(received.recognitionVersion)
        assertNull(received.catalogVersion)
        return AdmissionObservation(received, empty.body(), empty.headers().firstValue("ETag").orElseThrow()).also {
            assertUnchangedEmpty(context, it)
        }
    }

    private fun assertUnchangedEmpty(context: ConfigurableApplicationContext, expected: AdmissionObservation) {
        val response = publicPage(context)
        assertEquals(expected.emptyBody, response.body())
        assertEquals(expected.emptyEtag, response.headers().firstValue("ETag").orElseThrow())
        assertEquals(0, json.readTree(response.body()).get("items").size())
        assertPublicPrivacy(response.body())
    }

    private data class AdmissionObservation(val receipt: SupporterEventReceipt, val emptyBody: String, val emptyEtag: String)
    private data class PendingObservation(val admission: AdmissionObservation, val snapshot: SupporterRecoverySnapshot)
    private data class AppliedObservation(
        val receipt: SupporterEventReceipt,
        val snapshot: SupporterRecoverySnapshot,
        val body: String,
        val etag: String,
    )
}
