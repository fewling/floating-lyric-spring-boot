package com.floating.lyrics.core.config

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice(assignableTypes = [RuntimeConfigController::class])
class RuntimeConfigErrors {

    @ExceptionHandler(RuntimeConfigUnavailableException::class)
    fun unavailable(): ResponseEntity<Map<String, String>> = ResponseEntity
        .status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(
            mapOf(
                "code" to "POLICY_UNAVAILABLE",
                "message" to "Runtime configuration is unavailable.",
            ),
        )
}
