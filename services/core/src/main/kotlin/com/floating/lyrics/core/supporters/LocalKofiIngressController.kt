package com.floating.lyrics.core.supporters

import jakarta.servlet.http.HttpServletRequest
import java.util.Collections
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@Configuration(proxyBeanMethods = false)
@Profile("local-supporter-store")
@ConditionalOnProperty(name = ["local.supporters-kofi.enabled"], havingValue = "true", matchIfMissing = false)
internal class LocalKofiIngressConfiguration {
    @Bean
    fun kofiWebhookAdmission(store: SharedSupporterStore, environment: Environment): KofiWebhookAdmission {
        require(environment.activeProfiles.contentEquals(arrayOf("local-supporter-store")) &&
            environment.getProperty("server.address") == "127.0.0.1" &&
            environment.getProperty("local.supporters-kofi.enabled") == "true") {
            "Synthetic Ko-fi local configuration is invalid."
        }
        return KofiWebhookAdmission(store, environment.getProperty("local.supporters-kofi.verification-token", ""))
    }
}

/** Private local draft only; no generated carrier or private exception is returned or logged. */
@RestController
@Profile("local-supporter-store")
@ConditionalOnProperty(name = ["local.supporters-kofi.enabled"], havingValue = "true", matchIfMissing = false)
internal class LocalKofiIngressController(private val admission: KofiWebhookAdmission) {
    @PostMapping("/internal/local/supporters/kofi")
    fun receive(request: HttpServletRequest): ResponseEntity<Void> {
        return try {
            if (!supportedMedia(request)) return ResponseEntity.status(415).build()
            if (request.contentLengthLong > KofiWebhookAdmission.maxFormBytes) return ResponseEntity.status(413).build()
            // Do not ask Spring to materialize an arbitrarily large @RequestBody
            // or servlet form map before the raw-byte admission bound is checked.
            val bytes = request.inputStream.readNBytes(KofiWebhookAdmission.maxFormBytes + 1)
            admission.admit(bytes)
            ResponseEntity.ok().build()
        } catch (safe: KofiWebhookRejected) {
            val status = when (safe.failure) {
                KofiWebhookFailure.MALFORMED -> 400
                KofiWebhookFailure.UNAUTHENTICATED -> 401
                KofiWebhookFailure.CONFLICT -> 409
                KofiWebhookFailure.TOO_LARGE -> 413
                KofiWebhookFailure.UNAVAILABLE -> 503
            }
            ResponseEntity.status(status).build()
        } catch (_: Exception) {
            ResponseEntity.status(503).build()
        }
    }

    private fun supportedMedia(request: HttpServletRequest): Boolean = try {
        val values = Collections.list(request.getHeaders(HttpHeaders.CONTENT_TYPE))
        if (values.size != 1) false else {
            val media = MediaType.parseMediaType(values.single())
            media.type.equals("application", ignoreCase = true) &&
                media.subtype.equals("x-www-form-urlencoded", ignoreCase = true) &&
                (media.charset == null || media.charset == Charsets.UTF_8)
        }
    } catch (_: Exception) {
        false
    }
}
