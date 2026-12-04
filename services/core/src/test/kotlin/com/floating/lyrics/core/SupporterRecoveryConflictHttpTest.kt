package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryCoordinator
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** A real version conflict must remain visible without rewriting its original declaration. */
@Tag("local-dynamodb")
class SupporterRecoveryConflictHttpTest {
    @Test
    fun `known business conflict quarantines once and replay cannot repair its original recognition expectation`() {
        val currentKey = SupporterEventKey(SupporterPlatform.AFDIAN, "conflict-current-001")
        val staleKey = SupporterEventKey(SupporterPlatform.AFDIAN, "conflict-stale-001")
        val recognition = """{"platform":"afdian","userId":"conflict-recognition-001","tier":"Synthetic conflict supporter","rank":30,"supporterSince":"2024-01-02T03:04:05Z","lastSupportAt":"2026-11-20T08:09:10Z","active":true,"displayName":null,"avatarUrl":null}"""
        val currentEvent = SyntheticMappedSupporterEvent(currentKey,
            """{"synthetic":true,"event":"conflict-current-001"}""".toByteArray(UTF_8), recognition, 0)
        val staleEvent = SyntheticMappedSupporterEvent(staleKey,
            """{"synthetic":true,"event":"conflict-stale-001","privatePayment":"conflict-private"}""".toByteArray(UTF_8),
            recognition, 0)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val at = Instant.parse("2026-12-04T08:00:00Z")

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                LocalSupporterDynamoClient.connect(database.endpoint).use { journalClient ->
                    DynamoSupporterStore(LocalSupporterDynamoClient.connect(database.endpoint), settings).use { events ->
                        events.initializeSynthetic(writerEpoch = 1)
                        val staleReceived = events.receive(staleEvent)
                        assertEquals(SupporterReceiptState.RECEIVED, staleReceived.state)
                        events.receive(currentEvent)
                        val currentApplied = events.publish(currentKey, expectedWriterEpoch = 1)
                        assertEquals(SupporterReceiptState.APPLIED, currentApplied.state)
                        assertEquals(1L, currentApplied.recognitionVersion)
                        assertEquals(1L, currentApplied.catalogVersion)
                        val publicBefore = publicPage(context)
                        val journal = DynamoSupporterRecoveryJournal(journalClient, settings)
                        val coordinator = SupporterRecoveryCoordinator(events, journal, Clock.fixed(at, ZoneOffset.UTC))

                        val attempt = runCatching { coordinator.recover(staleKey, expectedWriterEpoch = 1) }
                        assertTrue(attempt.isSuccess,
                            "A known business conflict must become inspectable quarantine, not an abandoned RUNNING admission: " +
                                attempt.exceptionOrNull()?.javaClass?.simpleName)
                        val quarantined = attempt.getOrThrow()
                        assertEquals("QUARANTINED", quarantined.state.name)
                        assertEquals(1L, quarantined.attemptCount)
                        assertEquals(staleReceived, quarantined.receipt)
                        val stored = checkNotNull(coordinator.inspect(staleKey).snapshot)
                        assertEquals("QUARANTINED", stored.state.name)
                        assertFalse(stored.reasonCode?.name.isNullOrBlank())
                        assertEquals(staleReceived, events.receipt(staleKey))
                        assertEquals(currentApplied, events.receipt(currentKey))
                        assertEquals(publicBefore.body(), publicPage(context).body())
                        assertEquals(publicBefore.headers().firstValue("ETag"), publicPage(context).headers().firstValue("ETag"))

                        val late = SupporterRecoveryCoordinator(events, journal,
                            Clock.fixed(at.plusSeconds(3600), ZoneOffset.UTC)).recover(staleKey, expectedWriterEpoch = 1)
                        assertEquals("QUARANTINED", late.state.name)
                        assertEquals(1L, late.attemptCount)
                        assertEquals(stored, journal.read(staleReceived))

                        // Replay is only new scheduling allowance. It cannot
                        // invent recognition version1 for this immutable event.
                        val replay = coordinator.replay(staleKey, stored.revision,
                            "70b81fca-7c7f-4790-983d-47632b08d370")
                        assertEquals(staleReceived, replay.receipt)
                        val pending = checkNotNull(journal.read(staleReceived))
                        assertEquals("PENDING", pending.state.name)
                        assertEquals(0L, pending.attemptCount)
                        assertEquals(stored.runId, pending.previousRunId)
                        val replayAttempt = runCatching { coordinator.recover(staleKey, expectedWriterEpoch = 1) }
                        assertTrue(replayAttempt.isSuccess)
                        val replayed = replayAttempt.getOrThrow()
                        assertEquals("QUARANTINED", replayed.state.name)
                        assertEquals(1L, replayed.attemptCount)
                        assertEquals(staleReceived, replayed.receipt)
                        assertEquals(staleReceived, events.receive(staleEvent))
                        assertEquals(staleReceived, events.receipt(staleKey))
                        assertEquals(currentApplied, events.receipt(currentKey))
                        val publicAfter = publicPage(context)
                        assertEquals(publicBefore.body(), publicAfter.body())
                        assertEquals(publicBefore.headers().firstValue("ETag"), publicAfter.headers().firstValue("ETag"))
                        for (privateValue in listOf("conflict-private", staleKey.eventId, "rawPayloadSha256",
                            "attemptId", "runId", "previousRunId", "\"recovery\"")) {
                            assertFalse(publicAfter.body().contains(privateValue))
                        }
                    }
                }
            }
        }
    }
}
