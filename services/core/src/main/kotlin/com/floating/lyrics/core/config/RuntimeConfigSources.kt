package com.floating.lyrics.core.config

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
    ): RuntimeConfigReadPort {
        // Preserve exact numbers for schema and delivery-metadata checks;
        // fractions must not round into supported integer values.
        val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
        val source: Resource = if (file.isBlank()) {
            ClassPathResource("local/runtime-config.json")
        } else {
            FileSystemResource(file)
        }
        return RuntimeConfigReadPort {
            try {
                source.inputStream.use { RuntimeConfigSelection.fromLocalFixture(mapper.readTree(it)) }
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
