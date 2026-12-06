package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import kotlin.math.abs
import kotlin.math.floor
import tools.jackson.databind.JsonNode

internal enum class LocalAfdianFailure { MALFORMED, UNAUTHENTICATED, CONFLICT, TOO_LARGE, UNAVAILABLE }

/** Safe classification only: private callback/provider/store exception details never cross HTTP. */
internal class LocalAfdianRejected(val failure: LocalAfdianFailure) :
    RuntimeException("Synthetic Afdian ingress request rejected.")

/** One verified local operation is received durably; publication remains the separate existing R1. */
internal class LocalAfdianAdmission(
    private val store: SharedSupporterStore,
    verificationToken: String,
    private val provider: LocalAfdianProvider,
    private val clock: Clock,
) {
    private val expectedToken = verificationToken.also { value ->
        require(value.length in 16..128 && value.startsWith("synthetic-only-") && value.all { it.code in 0x21..0x7e }) {
            "Synthetic Afdian local configuration is invalid."
        }
    }.toByteArray(Charsets.UTF_8)

    fun admit(token: String?, rawCallback: ByteArray) {
        authenticate(token)
        if (rawCallback.size > maxCallbackBytes) reject(LocalAfdianFailure.TOO_LARGE)
        val outTradeNo = orderHint(rawCallback)
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, outTradeNo)
        try { SupporterPendingKeys.sortKey(key) } catch (_: Exception) { reject(LocalAfdianFailure.MALFORMED) }
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawCallback))

        // Authentication and exact receipt lookup precede provider I/O and every Clock sample.
        val existing = receipt(key)
        if (existing != null) {
            confirm(existing, key, digest)
            return
        }
        val now = try { Instant.ofEpochMilli(clock.millis()) }
        catch (_: Exception) { reject(LocalAfdianFailure.UNAVAILABLE) }
        val source = provider.verify(outTradeNo, now)
        val mapping = recognition(source, now)
        val event = SyntheticMappedSupporterEvent(key, rawCallback, mapping, 0L)
        val received = try {
            store.receive(event)
        } catch (failure: Exception) {
            when (failure) {
                is SupporterStoreConflictException, is SupporterStoreUnconfirmedException, is SupportersUnavailableException -> {
                    // Resolve one actual winner; no receive loop, remapping or implicit recovery.
                    val winner = receipt(key) ?: reject(LocalAfdianFailure.UNAVAILABLE)
                    confirm(winner, key, digest)
                    return
                }
                else -> reject(LocalAfdianFailure.UNAVAILABLE)
            }
        }
        confirm(received, key, digest)
    }

    private fun authenticate(token: String?) {
        if (token == null || token.length !in 1..128) reject(LocalAfdianFailure.UNAUTHENTICATED)
        val bytes = utf8(token, LocalAfdianFailure.UNAUTHENTICATED)
        if (bytes.size != expectedToken.size || !MessageDigest.isEqual(bytes, expectedToken)) {
            reject(LocalAfdianFailure.UNAUTHENTICATED)
        }
    }

    private fun orderHint(raw: ByteArray): String = try {
        val root = SupporterCatalogFormat.decodeJson(raw, maxCallbackBytes)
        val data = root.get("data")
        val order = data?.get("order")
        if (!root.isObject || data?.isObject != true || data.get("type")?.isString != true ||
            data.get("type").stringValue() != "order" || order?.isObject != true) reject(LocalAfdianFailure.MALFORMED)
        val hint = order.get("out_trade_no")
        if (hint?.isString != true || hint.stringValue().isEmpty()) reject(LocalAfdianFailure.MALFORMED)
        hint.stringValue().also { utf8(it, LocalAfdianFailure.MALFORMED) }
    } catch (safe: LocalAfdianRejected) {
        throw safe
    } catch (_: Exception) {
        reject(LocalAfdianFailure.MALFORMED)
    }

    private fun receipt(key: SupporterEventKey): SupporterEventReceipt? = try { store.receipt(key) }
    catch (_: Exception) { reject(LocalAfdianFailure.UNAVAILABLE) }

    private fun confirm(receipt: SupporterEventReceipt, key: SupporterEventKey, digest: String) {
        if (receipt.key != key || receipt.rawPayloadSha256 != digest) reject(LocalAfdianFailure.CONFLICT)
    }

    private fun recognition(source: LocalAfdianVerifiedSource, now: Instant): String = try {
        val sponsor = source.sponsor
        val user = sponsor.get("user")
        val plan = sponsor.get("current_plan")
        if (user?.isObject != true || plan?.isObject != true) reject(LocalAfdianFailure.UNAVAILABLE)
        val userId = requiredText(user.get("user_id"))
        val tier = requiredText(plan.get("name"))
        val rank = SupporterCatalogFormat.exactLong(plan.get("rank"))
        val first = number(sponsor.get("first_pay_time")) ?: reject(LocalAfdianFailure.UNAVAILABLE)
        val last = number(sponsor.get("last_pay_time")) ?: reject(LocalAfdianFailure.UNAVAILABLE)
        val period = number(source.order.get("month")) ?: number(plan.get("pay_month")) ?: 1.0
        val name = chosenName(optionalText(source.order.get("user_name"))) ?: chosenName(optionalText(user.get("name")))
        val avatar = optionalText(user.get("avatar"))
        val mapping = SupporterCatalogFormat.mapper.createObjectNode().put("platform", "afdian").put("userId", userId)
        if (name == null) mapping.putNull("displayName") else mapping.put("displayName", name)
        if (avatar == null) mapping.putNull("avatarUrl") else mapping.put("avatarUrl", avatar)
        mapping.put("tier", tier).put("rank", rank).put("supporterSince", timestamp(first).toString())
            .put("lastSupportAt", timestamp(last).toString()).put("active", active(last, period, now))
        SupporterCatalogFormat.mapper.writeValueAsString(mapping)
    } catch (safe: LocalAfdianRejected) {
        throw safe
    } catch (_: Exception) {
        reject(LocalAfdianFailure.UNAVAILABLE)
    }

    private fun requiredText(value: JsonNode?): String = optionalText(value) ?: reject(LocalAfdianFailure.UNAVAILABLE)

    private fun optionalText(value: JsonNode?): String? {
        if (value?.isString != true) return null
        return value.stringValue().takeIf { it.isNotEmpty() }?.also { utf8(it, LocalAfdianFailure.UNAVAILABLE) }
    }

    private fun number(value: JsonNode?): Double? =
        if (value?.isNumber == true) value.doubleValue().takeIf { it.isFinite() } else null

    private fun chosenName(value: String?): String? = value?.trim { character ->
        character in '\u0009'..'\u000D' || character == '\uFEFF' || Character.isSpaceChar(character)
    }?.takeIf { it.isNotEmpty() && !it.startsWith("爱发电用户_") }

    /** Timestamp.fromMillis uses floor seconds and fractional milliseconds, not a create-time fallback. */
    private fun timestamp(seconds: Double): Instant {
        val millis = seconds * 1000.0
        if (!millis.isFinite() || abs(millis) > jsDateLimitMillis) reject(LocalAfdianFailure.UNAVAILABLE)
        val wholeSeconds = floor(millis / 1000.0).toLong()
        val nanos = floor((millis - wholeSeconds * 1000.0) * 1_000_000.0).toLong()
        val instant = Instant.ofEpochSecond(wholeSeconds, nanos)
        // The unchanged public date contract has at most microsecond precision. Do not truncate to fit it.
        if (instant.atOffset(ZoneOffset.UTC).year !in 1..9999 || instant.nano % 1000 != 0) reject(LocalAfdianFailure.UNAVAILABLE)
        return instant
    }

    /** JS setUTCMonth preserves the day and rolls overflow; plusMonths on the original date would clamp. */
    private fun active(lastPaySeconds: Double, months: Double, now: Instant): Boolean = try {
        val millis = lastPaySeconds * 1000.0
        if (!millis.isFinite() || abs(millis) > jsDateLimitMillis) false else {
            val date = Instant.ofEpochMilli(millis.toLong()).atOffset(ZoneOffset.UTC) // JS TimeClip truncates toward zero.
            val monthIndex = date.monthValue - 1.0 + months
            if (!monthIndex.isFinite() || abs(monthIndex) > 12_000_000_000.0) false else {
                val day = LocalDate.of(date.year, 1, 1).plusMonths(monthIndex.toLong()).plusDays(date.dayOfMonth - 1L)
                val lapse = day.atTime(date.toLocalTime()).toInstant(ZoneOffset.UTC).toEpochMilli()
                abs(lapse.toDouble()) <= jsDateLimitMillis && now.toEpochMilli() < lapse
            }
        }
    } catch (_: Exception) {
        false // An invalid JS lapse is NaN and cannot be strictly later than now.
    }

    private fun utf8(value: String, failure: LocalAfdianFailure): ByteArray = try {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        ByteArray(encoded.remaining()).also { encoded.get(it) }
    } catch (_: Exception) { reject(failure) }

    private fun reject(failure: LocalAfdianFailure): Nothing = throw LocalAfdianRejected(failure)

    companion object {
        const val maxCallbackBytes = 65_536
        private const val jsDateLimitMillis = 8_640_000_000_000_000.0
    }
}
