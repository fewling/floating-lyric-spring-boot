package com.floating.lyrics.core.supporters

import java.nio.file.Files
import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

@Configuration
internal class SupporterCatalogSources {
    @Bean
    @Profile("local-fixture")
    fun persistedSyntheticSupporters(@Value("\${local.supporters-file:}") file: String): SupporterCatalogReadPort =
        LocalSupporterCatalogAdapter(file)

    @Bean
    @Profile("!local-fixture & !local-supporter-store")
    fun unconfiguredSupporters(): SupporterCatalogReadPort = SupporterCatalogReadPort {
        throw SupportersUnavailableException()
    }
}

/** Local synthetic read only. No default catalog, cloud connection, inbox or provider writer. */
internal class LocalSupporterCatalogAdapter(private val file: String) : SupporterCatalogReadPort {
    override fun read(): SupporterCatalog = try {
        if (file.isBlank()) throw SupportersUnavailableException()
        val path = Path.of(file)
        if (!path.isAbsolute || !Files.isRegularFile(path)) throw SupportersUnavailableException()
        val bytes = Files.newInputStream(path).use { it.readNBytes(SupporterCatalogFormat.maxSourceBytes + 1) }
        SupporterCatalogFormat.decodeCatalog(bytes)
    } catch (_: Exception) {
        // Do not expose filesystem paths, parser content, credentials or private event values.
        throw SupportersUnavailableException()
    }
}
