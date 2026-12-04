package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.supporters.generated.kofi.KofiWebhookPayload
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.ArrayDeque
import java.util.HexFormat
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal enum class KofiWebhookFailure { MALFORMED, UNAUTHENTICATED, CONFLICT, TOO_LARGE, UNAVAILABLE }

/** Safe classification only; parser/store exceptions and private input are not retained. */
internal class KofiWebhookRejected(val failure: KofiWebhookFailure) :
    RuntimeException("Synthetic Ko-fi ingress request rejected.")

/** Dummy-only receipt admission; no SDK, provider call, publication or recovery authority. */
internal class KofiWebhookAdmission(
    private val store: SharedSupporterStore,
    verificationToken: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val expectedToken = verificationToken.also { token ->
        require(token.length in 16..128 && token.startsWith("synthetic-only-") &&
            token.all { it.code in 0x21..0x7e }) { "Synthetic Ko-fi local configuration is invalid." }
    }.toByteArray(Charsets.UTF_8)

    fun admit(rawForm: ByteArray) {
        val payloadBytes = decodeForm(rawForm)
        val payload = decodePayload(payloadBytes)
        authenticate(payload.getVerificationToken())
        val type = payload.getType()
        if (type.isNullOrEmpty()) reject(KofiWebhookFailure.MALFORMED)
        val subscription = payload.getIsSubscriptionPayment()
        val firstSubscription = payload.getIsFirstSubscriptionPayment()
        if (firstSubscription == true && subscription != true) reject(KofiWebhookFailure.MALFORMED)
        if (type != "Donation" || subscription == true) return
        if (subscription != false || firstSubscription != false) reject(KofiWebhookFailure.MALFORMED)

        val transactionId = payload.getKofiTransactionId()
        if (transactionId.isNullOrBlank()) reject(KofiWebhookFailure.MALFORMED)
        val key = SupporterEventKey(SupporterPlatform.KOFI, transactionId)
        try { SupporterPendingKeys.sortKey(key) } catch (_: Exception) { reject(KofiWebhookFailure.MALFORMED) }
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payloadBytes))

        // Authenticate before reading; resolve the immutable winner before
        // mapping or sampling a missing/invalid timestamp's fallback clock.
        val existing = receipt(key)
        if (existing != null) {
            confirm(existing, key, digest)
            return
        }
        val mapping = json.createObjectNode().put("platform", "kofi").put("id", transactionId)
            .put("supportedAt", supportedAt(payload.getTimestamp())).putNull("avatarUrl")
        val name = if (payload.getIsPublic() == true) {
            // Match legacy ECMAScript trim: include FEFF, but retain C0 separators.
            payload.getFromName()?.trim { character ->
                character in '\u0009'..'\u000D' || character == '\uFEFF' || Character.isSpaceChar(character)
            }?.takeIf { it.isNotEmpty() }
        } else null
        if (name == null) mapping.putNull("displayName") else mapping.put("displayName", name)
        val event = SyntheticMappedSupporterEvent(key, payloadBytes, json.writeValueAsString(mapping), 0L)
        val received = try {
            store.receive(event)
        } catch (failure: Exception) {
            when (failure) {
                is SupporterStoreConflictException, is SupporterStoreUnconfirmedException, is SupportersUnavailableException -> {
                    // One readback, never a receive loop or a remapped date.
                    val winner = receipt(key) ?: reject(KofiWebhookFailure.UNAVAILABLE)
                    confirm(winner, key, digest)
                    return
                }
                else -> reject(KofiWebhookFailure.UNAVAILABLE)
            }
        }
        confirm(received, key, digest)
    }

    private fun receipt(key: SupporterEventKey): SupporterEventReceipt? = try {
        store.receipt(key)
    } catch (_: Exception) {
        reject(KofiWebhookFailure.UNAVAILABLE)
    }

    private fun confirm(receipt: SupporterEventReceipt, key: SupporterEventKey, digest: String) {
        if (receipt.key != key || receipt.rawPayloadSha256 != digest) reject(KofiWebhookFailure.CONFLICT)
    }

    private fun decodeForm(rawForm: ByteArray): ByteArray {
        if (rawForm.size > maxFormBytes) reject(KofiWebhookFailure.TOO_LARGE)
        val form = text(rawForm)
        val separator = form.indexOf('=')
        if (separator <= 0 || '&' in form) reject(KofiWebhookFailure.MALFORMED)
        if (text(formComponent(form.substring(0, separator))) != "data") reject(KofiWebhookFailure.MALFORMED)
        return formComponent(form.substring(separator + 1)).also { value ->
            if (value.size > maxJsonBytes) reject(KofiWebhookFailure.TOO_LARGE)
        }
    }

    private fun formComponent(value: String): ByteArray {
        val bytes = utf8(value)
        val decoded = ByteArrayOutputStream(bytes.size)
        var index = 0
        while (index < bytes.size) {
            when (val current = bytes[index].toInt() and 0xff) {
                '+'.code -> decoded.write(' '.code)
                '%'.code -> {
                    if (index + 2 >= bytes.size) reject(KofiWebhookFailure.MALFORMED)
                    decoded.write((hex(bytes[index + 1]) shl 4) or hex(bytes[index + 2]))
                    index += 2
                }
                else -> decoded.write(current)
            }
            index++
        }
        return decoded.toByteArray()
    }

    private fun hex(value: Byte): Int = when (val character = value.toInt() and 0xff) {
        in '0'.code..'9'.code -> character - '0'.code
        in 'a'.code..'f'.code -> character - 'a'.code + 10
        in 'A'.code..'F'.code -> character - 'A'.code + 10
        else -> reject(KofiWebhookFailure.MALFORMED)
    }

    private fun decodePayload(bytes: ByteArray): KofiWebhookPayload {
        val source = text(bytes)
        return try {
            val root = json.readTree(source)
            if (root?.isObject != true) reject(KofiWebhookFailure.MALFORMED)
            validateUnicode(root)
            // Jackson scalar-coercion settings alone do not prevent all
            // number-to-String conversions. Check the actual wire tree first.
            for (name in stringFields) {
                if (root.has(name) && root.get(name)?.isString != true) reject(KofiWebhookFailure.MALFORMED)
            }
            for (name in booleanFields) {
                if (root.has(name) && root.get(name)?.isBoolean != true) reject(KofiWebhookFailure.MALFORMED)
            }
            json.readValue(source, KofiWebhookPayload::class.java)
        } catch (safe: KofiWebhookRejected) {
            throw safe
        } catch (_: Exception) {
            reject(KofiWebhookFailure.MALFORMED)
        }
    }

    private fun validateUnicode(root: JsonNode) {
        val pending = ArrayDeque<JsonNode>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            when {
                node.isObject -> for (entry in node.properties()) {
                    utf8(entry.key)
                    pending.add(entry.value)
                }
                node.isArray -> for (child in node) pending.add(child)
                node.isString -> utf8(node.stringValue())
            }
        }
    }

    private fun authenticate(token: String?) {
        if (token == null || token.length !in 1..128) reject(KofiWebhookFailure.UNAUTHENTICATED)
        val candidate = utf8(token)
        if (candidate.size != expectedToken.size || !MessageDigest.isEqual(candidate, expectedToken)) {
            reject(KofiWebhookFailure.UNAUTHENTICATED)
        }
    }

    private fun supportedAt(timestamp: String?): String {
        val fraction = timestamp?.let { fractionalSeconds.find(it) }
        if (fraction != null && fraction.groupValues[1].length > 6) {
            // Check calendar/offset validity without accepting or publishing a
            // shortened value. This also rejects precision beyond JVM nanos.
            try {
                OffsetDateTime.parse(checkNotNull(timestamp).removeRange(fraction.range))
                reject(KofiWebhookFailure.MALFORMED)
            } catch (_: DateTimeException) {
                // Otherwise-invalid timestamp text still uses the fallback.
            }
        }
        val parsed = if (timestamp == null) null else try {
            OffsetDateTime.parse(timestamp).toInstant()
        } catch (_: DateTimeException) {
            null
        }
        if (parsed != null) {
            // The existing public contract rejects excess wire precision,
            // even trailing zero digits. Never silently truncate valid input.
            if (!publicYear(parsed)) reject(KofiWebhookFailure.MALFORMED)
            return parsed.toString()
        }
        // Millisecond precision matches the legacy JS Date fallback and fits
        // the unchanged public date contract. Sample the clock exactly once.
        val fallback = try { Instant.ofEpochMilli(clock.millis()) }
        catch (_: Exception) { reject(KofiWebhookFailure.UNAVAILABLE) }
        if (!publicYear(fallback)) reject(KofiWebhookFailure.UNAVAILABLE)
        return fallback.toString()
    }

    private fun publicYear(instant: Instant): Boolean = try {
        instant.atOffset(ZoneOffset.UTC).year in 0..9999
    } catch (_: DateTimeException) {
        false
    }

    private fun text(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        reject(KofiWebhookFailure.MALFORMED)
    }

    private fun utf8(value: String): ByteArray = try {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        ByteArray(encoded.remaining()).also { encoded.get(it) }
    } catch (_: Exception) {
        reject(KofiWebhookFailure.MALFORMED)
    }

    private fun reject(failure: KofiWebhookFailure): Nothing = throw KofiWebhookRejected(failure)

    companion object {
        const val maxFormBytes = 65_536
        private const val maxJsonBytes = 65_536
        private val fractionalSeconds = Regex("\\.([0-9]+)")
        private val stringFields = setOf("verification_token", "type", "kofi_transaction_id", "message_id",
            "timestamp", "from_name", "message")
        private val booleanFields = setOf("is_public", "is_subscription_payment", "is_first_subscription_payment")
        private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    }
}
