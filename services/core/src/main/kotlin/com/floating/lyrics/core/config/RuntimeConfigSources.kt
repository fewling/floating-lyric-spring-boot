package com.floating.lyrics.core.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import tools.jackson.databind.json.JsonMapper

@Configuration
class RuntimeConfigSources {

    @Bean
    @Profile("local-fixture")
    fun syntheticLocalConfiguration(
        @Value("\${local.runtime-config-file:}") file: String,
    ): RuntimeConfigReadPort {
        val mapper = JsonMapper.builder().build()
        val source: Resource = if (file.isBlank()) {
            ClassPathResource("local/runtime-config.json")
        } else {
            FileSystemResource(file)
        }
        return RuntimeConfigReadPort {
            try {
                source.inputStream.use(mapper::readTree)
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
