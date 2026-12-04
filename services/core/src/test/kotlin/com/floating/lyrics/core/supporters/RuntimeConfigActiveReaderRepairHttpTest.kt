package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.Artifact
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertNotModified
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertPolicy
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.assertUnavailable
import com.floating.lyrics.core.supporters.RuntimeConfigActiveReaderTestSupport.withFixture
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Tag

/** Manual private pointer writes and artifact faults are fixture setup, never activation/CAS proof. */
@Tag("local-dynamodb")
class RuntimeConfigActiveReaderRepairHttpTest {
    @Test
    fun `one running API selects A B A and recovers after artifact or declared provenance faults`() {
        withFixture("active-reader-repair") { fixture ->
            fixture.select(Artifact.A, "01-initial-a")
            fixture.withServer { server ->
                val originalA = server.read("01-a")
                val aTag = assertPolicy(originalA, Artifact.A)
                assertNotModified(server.read("02-a-conditional", aTag), aTag)

                fixture.select(Artifact.B, "02-selected-b")
                val selectedB = server.read("03-b-with-a-validator", aTag)
                val bTag = assertPolicy(selectedB, Artifact.B)
                assertNotEquals(aTag, bTag)
                assertNotModified(server.read("04-b-conditional", bTag), bTag)

                fixture.select(Artifact.A, "03-selected-a-again")
                val selectedA = server.read("05-a-with-b-validator", bTag)
                val aAgainTag = assertPolicy(selectedA, Artifact.A)
                assertNotEquals(bTag, aAgainTag)
                assertEquals(aTag, aAgainTag)
                assertArrayEquals(originalA.body(), selectedA.body())
                assertNotModified(server.read("06-a-again-conditional", aTag), aTag)

                // Only this fixture's copied digest file is damaged; the verified resource stays untouched.
                Files.writeString(fixture.artifactPath(Artifact.A), "{}\n")
                assertUnavailable(server.read("07-corrupt-a-star", "*"))
                assertUnavailable(server.read("08-corrupt-a-old-validator", aTag))
                fixture.restoreArtifact(Artifact.A)
                val repairedCorruption = server.read("09-corrupt-a-repaired")
                assertEquals(aTag, assertPolicy(repairedCorruption, Artifact.A))
                assertArrayEquals(originalA.body(), repairedCorruption.body())
                assertNotModified(server.read("10-corrupt-a-repaired-conditional", aTag), aTag)

                Files.delete(fixture.artifactPath(Artifact.A))
                assertUnavailable(server.read("11-missing-a-star", "*"))
                assertUnavailable(server.read("12-missing-a-old-validator", aTag))
                fixture.restoreArtifact(Artifact.A)
                val repairedAbsence = server.read("13-missing-a-repaired")
                assertEquals(aTag, assertPolicy(repairedAbsence, Artifact.A))
                assertArrayEquals(originalA.body(), repairedAbsence.body())
                assertNotModified(server.read("14-missing-a-repaired-conditional", aTag), aTag)

                // These are real, well-shaped but mismatching commits, not malformed IDs or fake envelopes.
                fixture.select(Artifact.A, "04-wrong-source-commit", sourceCommit = Artifact.B.sourceCommit)
                assertUnavailable(server.read("15-wrong-source-star", "*"))
                assertUnavailable(server.read("16-wrong-source-old-validator", aTag))
                fixture.select(Artifact.A, "05-source-commit-restored")
                val repairedSource = server.read("17-source-commit-repaired")
                assertEquals(aTag, assertPolicy(repairedSource, Artifact.A))
                assertArrayEquals(originalA.body(), repairedSource.body())
                assertNotModified(server.read("18-source-commit-repaired-conditional", aTag), aTag)

                fixture.select(Artifact.A, "06-wrong-schema-commit", schemaCommit = Artifact.A.sourceCommit)
                assertUnavailable(server.read("19-wrong-schema-star", "*"))
                assertUnavailable(server.read("20-wrong-schema-old-validator", aTag))
                fixture.select(Artifact.A, "07-schema-commit-restored")
                val repairedSchema = server.read("21-schema-commit-repaired")
                assertEquals(aTag, assertPolicy(repairedSchema, Artifact.A))
                assertArrayEquals(originalA.body(), repairedSchema.body())
                assertNotModified(server.read("22-schema-commit-repaired-conditional", aTag), aTag)

                println("CONFIG_ACTIVE_READER_REPAIR_CONFIRMED processId=${server.processId} " +
                    "endpoint=${server.endpoint} evidence=${fixture.evidence}")
            }
        }
    }
}
