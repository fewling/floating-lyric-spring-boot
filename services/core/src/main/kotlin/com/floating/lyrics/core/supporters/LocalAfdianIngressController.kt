package com.floating.lyrics.core.supporters

import jakarta.servlet.http.HttpServletRequest
import java.net.URI
import java.time.Clock
import java.util.Collections
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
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
@ConditionalOnProperty(name = ["local.supporters-afdian.enabled"], havingValue = "true", matchIfMissing = false)
internal class LocalAfdianIngressConfiguration {
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun localAfdianClock(): Clock = Clock.systemUTC()

    @Bean
    fun localAfdianAdmission(store: DynamoSupporterStore, environment: Environment, clock: Clock): LocalAfdianAdmission {
        require(environment.activeProfiles.contentEquals(arrayOf("local-supporter-store")) &&
            environment.getProperty("server.address") == "127.0.0.1" &&
            environment.getProperty("local.supporters-afdian.enabled") == "true") {
            "Synthetic Afdian local configuration is invalid."
        }
        val endpoint = try {
            URI(environment.getProperty("local.supporters-afdian.provider-endpoint", ""))
        } catch (_: Exception) {
            throw IllegalArgumentException("Synthetic Afdian local configuration is invalid.")
        }
        val provider = LocalAfdianProvider(endpoint,
            environment.getProperty("local.supporters-afdian.creator-user-id", ""),
            environment.getProperty("local.supporters-afdian.api-token", ""))
        return LocalAfdianAdmission(store,
            LocalAfdianVerificationCoordinator(store, store.verificationJournal(), provider, clock, store::captureRecognitionBaselines),
            environment.getProperty("local.supporters-afdian.verification-token", ""))
    }
}

/** Private synthetic local receipt acknowledgement only; not a public/provider callback contract. */
@RestController
@Profile("local-supporter-store")
@ConditionalOnProperty(name = ["local.supporters-afdian.enabled"], havingValue = "true", matchIfMissing = false)
internal class LocalAfdianIngressController(private val admission: LocalAfdianAdmission) {
    @PostMapping("/internal/local/supporters/afdian")
    fun receive(request: HttpServletRequest): ResponseEntity<Void> = try {
        if (!supportedMedia(request)) ResponseEntity.status(415).build()
        else if (request.contentLengthLong > LocalAfdianAdmission.maxCallbackBytes) ResponseEntity.status(413).build()
        else {
            val token = request.getParameterValues("token")?.singleOrNull()
            val body = request.inputStream.readNBytes(LocalAfdianAdmission.maxCallbackBytes + 1)
            admission.admit(token, body)
            ResponseEntity.ok().build()
        }
    } catch (safe: LocalAfdianRejected) {
        val status = when (safe.failure) {
            LocalAfdianFailure.MALFORMED -> 400
            LocalAfdianFailure.UNAUTHENTICATED -> 401
            LocalAfdianFailure.CONFLICT -> 409
            LocalAfdianFailure.TOO_LARGE -> 413
            LocalAfdianFailure.UNAVAILABLE -> 503
        }
        ResponseEntity.status(status).build()
    } catch (_: Exception) {
        ResponseEntity.status(503).build()
    }

    private fun supportedMedia(request: HttpServletRequest): Boolean = try {
        val values = Collections.list(request.getHeaders(HttpHeaders.CONTENT_TYPE))
        if (values.size != 1) false else {
            val media = MediaType.parseMediaType(values.single())
            media.type.equals("application", ignoreCase = true) && media.subtype.equals("json", ignoreCase = true) &&
                (media.charset == null || media.charset == Charsets.UTF_8)
        }
    } catch (_: Exception) {
        false
    }
}
