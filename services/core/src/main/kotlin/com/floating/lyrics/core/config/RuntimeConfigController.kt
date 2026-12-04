package com.floating.lyrics.core.config

import java.security.MessageDigest
import java.util.HexFormat
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@RestController
internal class RuntimeConfigController(private val configuration: RuntimeConfigReadPort) {

    @GetMapping("/v1/config", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun read(@RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?): ResponseEntity<ByteArray> {
        // Hash the selected representation, not merely its operator-supplied
        // revision. These exact bytes are also the successful response body.
        val selected = configuration.read()
        val body = selected.policy.toString().toByteArray(Charsets.UTF_8)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
        // Spring 7.0's automatic GET handling compares concrete tags but does
        // not treat '*' as existence. Resolve that case after the source read.
        val wildcard = ifNoneMatch?.trim() == "*"
        val response = ResponseEntity.status(if (wildcard) HttpStatus.NOT_MODIFIED else HttpStatus.OK)
            .contentType(MediaType.APPLICATION_JSON)
            .cacheControl(CacheControl.noCache())
            .header("Configuration-Refresh-After", selected.refreshAfterSeconds.toString())
            .eTag("\"$digest\"")
        return if (wildcard) response.build() else response.body(body)
    }
}
