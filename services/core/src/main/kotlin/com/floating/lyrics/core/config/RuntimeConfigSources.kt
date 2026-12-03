package com.floating.lyrics.core.config

import com.floating.lyrics.core.restriction.LocalAiRestrictionStore
import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

@Configuration
internal class RuntimeConfigSources {

    @Bean
    @Profile("local-fixture")
    fun syntheticLocalConfiguration(
        @Value("\${local.runtime-config-file:}") file: String,
        @Value("\${local.runtime-config-artifact:}") artifactFile: String,
        @Value("\${local.runtime-config-artifact-sha256:}") artifactDigest: String,
        @Value("\${local.runtime-config-schema-sha256:}") schemaDigest: String,
        @Value("\${local.ai-restriction-state-directory:}") restrictionStateDirectory: String,
        @Value("\${local.ai-restriction-journal-directory:}") restrictionJournalDirectory: String,
    ): RuntimeConfigReadPort {
        // Preserve exact numbers for schema and delivery-metadata checks;
        // fractions must not round into supported integer values.
        val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
        // Any supplied artifact option selects this path. Invalid or incomplete
        // pins must not silently fall back to a different source.
        val artifactSelected = listOf(artifactFile, artifactDigest, schemaDigest).any { it.isNotEmpty() }
        val restrictionSelected = listOf(restrictionStateDirectory, restrictionJournalDirectory).any { it.isNotEmpty() }
        return RuntimeConfigReadPort {
            try {
                if (restrictionSelected && (restrictionStateDirectory.isBlank() || restrictionJournalDirectory.isBlank())) {
                    throw RuntimeConfigUnavailableException()
                }
                val baseline = if (artifactSelected) {
                    if (artifactFile.isBlank() || file.isNotEmpty()) throw RuntimeConfigUnavailableException()
                    RuntimeConfigArtifactReader.read(artifactFile, artifactDigest, schemaDigest)
                } else {
                    val source: Resource = if (file.isBlank()) {
                        ClassPathResource("local/runtime-config.json")
                    } else {
                        FileSystemResource(file)
                    }
                    source.inputStream.use { RuntimeConfigSelection.fromLocalFixture(mapper.readTree(it)) }
                }
                if (!restrictionSelected) {
                    baseline
                } else {
                    val state = Path.of(restrictionStateDirectory)
                    val journal = Path.of(restrictionJournalDirectory)
                    if (!state.isAbsolute || !journal.isAbsolute) throw RuntimeConfigUnavailableException()
                    val status = LocalAiRestrictionStore(state, journal).status(baseline.baselineIdentity)
                    val effective = if (status.globalAiRestricted) baseline.restrictAi() else baseline
                    effective.restrictModels(status.modelTargets)
                }
            } catch (exception: Exception) {
                throw RuntimeConfigUnavailableException(exception)
            }
        }
    }

    @Bean
    @Profile("!local-fixture")
    fun unconfiguredStorage(): RuntimeConfigReadPort = RuntimeConfigReadPort {
        throw RuntimeConfigUnavailableException()
    }
}
