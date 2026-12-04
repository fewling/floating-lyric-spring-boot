package com.floating.lyrics.core.supporters

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice(assignableTypes = [SupportersController::class])
internal class SupportersErrors {
    @ExceptionHandler(InvalidSupportersRequestException::class)
    fun invalidRequest(): ResponseEntity<Map<String, String>> = ResponseEntity.badRequest().body(
        mapOf("code" to "INVALID_SUPPORTERS_REQUEST", "message" to "Supporter request is invalid."),
    )

    @ExceptionHandler(SupportersUnavailableException::class)
    fun unavailable(): ResponseEntity<Map<String, String>> = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
        mapOf("code" to "SUPPORTERS_UNAVAILABLE", "message" to "Supporter recognition is unavailable."),
    )
}
