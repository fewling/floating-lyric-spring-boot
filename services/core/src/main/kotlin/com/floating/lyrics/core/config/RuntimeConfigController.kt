package com.floating.lyrics.core.config

import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
class RuntimeConfigController(private val configuration: RuntimeConfigReadPort) {

    @GetMapping("/v1/config", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun read(): JsonNode = configuration.read()
}
