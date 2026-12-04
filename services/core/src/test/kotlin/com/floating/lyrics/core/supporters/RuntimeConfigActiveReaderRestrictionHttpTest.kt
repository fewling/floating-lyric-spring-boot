package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.Artifact
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertNotModified
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertPolicy
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertSnapshotUnchanged
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.withFixture
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Manual pointer selections below are fixture setup, not operator, CAS, or release proof. */
@Tag("local-dynamodb")
class RuntimeConfigActiveReaderRestrictionHttpTest {
    @Test
    fun `independent disable survives B A B selections without changing restriction storage`() {
        withFixture("restriction") { fixture ->
            val state = fixture.evidence.resolve("restriction-state")
            val journal = fixture.evidence.resolve("restriction-journal")
            assertFalse(Files.exists(state, NOFOLLOW_LINKS))
            assertFalse(Files.exists(journal, NOFOLLOW_LINKS))
            val restrictions = LocalAiRestrictionStore(state, journal)
            val initialized = restrictions.initializeSynthetic()
            assertFalse(initialized.restricted)
            assertFalse(initialized.globalAiRestricted)
            assertEquals(0, initialized.confirmedOperationCount)
            assertEquals(0, initialized.unconfirmedOperationCount)
            assertTrue(initialized.modelTargets.isEmpty())

            fun assertRestrictionsUnchanged(label: String, expected: Map<String, ByteArray>) {
                assertSnapshotUnchanged(expected, fixture.snapshotRestrictions(label, state, journal))
            }

            val initializedSnapshot = fixture.snapshotRestrictions("initialized-restrictions", state, journal)
            assertTrue(initializedSnapshot.isNotEmpty())
            fixture.select(Artifact.B, "initial-b-selection")
            assertRestrictionsUnchanged("after-initial-b-selection", initializedSnapshot)

            // One normal Spring context and HTTP endpoint serve every observation.
            fixture.withServer(state, journal) { server ->
                fun readUnchanged(label: String, snapshot: Map<String, ByteArray>, condition: String? = null) =
                    server.read(label, condition).also {
                        assertRestrictionsUnchanged("$label-restrictions", snapshot)
                    }

                val enabledB = readUnchanged("enabled-b", initializedSnapshot)
                val enabledValidator = assertPolicy(enabledB, Artifact.B, aiEnabled = true)
                assertNotModified(
                    readUnchanged("enabled-b-conditional", initializedSnapshot, enabledValidator),
                    enabledValidator,
                )

                // This independent mutation is the only restriction-store write after initialization.
                val disableId = "synthetic-active-reader-disable"
                val receipt = restrictions.disableAi(disableId, "synthetic-active-reader-restriction")
                val restrictedSnapshot = fixture.snapshotRestrictions("disabled-restrictions", state, journal)
                assertTrue(restrictedSnapshot.isNotEmpty())
                assertEquals(disableId, receipt.operationId)
                assertTrue(receipt.confirmed)
                assertTrue(receipt.receiptSha256?.matches(Regex("[0-9a-f]{64}")) == true)
                val restrictedStatus = restrictions.status()
                assertRestrictionsUnchanged("after-disabled-status", restrictedSnapshot)
                assertTrue(restrictedStatus.restricted)
                assertTrue(restrictedStatus.globalAiRestricted)
                assertEquals(1, restrictedStatus.confirmedOperationCount)
                assertEquals(0, restrictedStatus.unconfirmedOperationCount)
                assertTrue(restrictedStatus.modelTargets.isEmpty())

                // B was observably enabled above, so an ignored restriction cannot pass.
                val disabledB = readUnchanged("disabled-b", restrictedSnapshot, enabledValidator)
                val disabledBValidator = assertPolicy(disabledB, Artifact.B, aiEnabled = false)
                assertNotEquals(enabledValidator, disabledBValidator)
                assertNotModified(
                    readUnchanged("disabled-b-conditional", restrictedSnapshot, disabledBValidator),
                    disabledBValidator,
                )

                fixture.select(Artifact.A, "selected-a")
                assertRestrictionsUnchanged("after-selected-a", restrictedSnapshot)
                val selectedA = readUnchanged("disabled-a", restrictedSnapshot, disabledBValidator)
                val aValidator = assertPolicy(selectedA, Artifact.A, aiEnabled = false)
                assertNotEquals(disabledBValidator, aValidator)
                assertNotModified(
                    readUnchanged("disabled-a-conditional", restrictedSnapshot, aValidator),
                    aValidator,
                )

                fixture.select(Artifact.B, "selected-b-again")
                assertRestrictionsUnchanged("after-selected-b-again", restrictedSnapshot)
                val selectedBAgain = readUnchanged("disabled-b-again", restrictedSnapshot, aValidator)
                val bAgainValidator = assertPolicy(selectedBAgain, Artifact.B, aiEnabled = false)
                assertNotEquals(aValidator, bAgainValidator)
                assertEquals(disabledBValidator, bAgainValidator)
                assertArrayEquals(disabledB.body(), selectedBAgain.body())
                assertNotModified(
                    readUnchanged("disabled-b-again-conditional", restrictedSnapshot, bAgainValidator),
                    bAgainValidator,
                )

                val finalStatus = restrictions.status()
                assertRestrictionsUnchanged("after-final-status", restrictedSnapshot)
                assertEquals(restrictedStatus, finalStatus)
                println("CONFIG_ACTIVE_READER_RESTRICTION_CONFIRMED processId=${server.processId} " +
                    "endpoint=${server.endpoint} evidence=${fixture.evidence}")
            }
        }
    }
}
