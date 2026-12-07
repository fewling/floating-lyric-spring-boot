package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.floor
import tools.jackson.databind.JsonNode

/** Only verified order/sponsor evidence reaches the shared recognition mapper. */
internal object LocalAfdianRecognition {
    private const val jsDateLimitMillis = 8_640_000_000_000_000.0
    fun map(source: LocalAfdianVerifiedSource, now: Instant): String = try {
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
        mapping.set(LocalAfdianSourceProvenance.field, source.provenance.toJson())
        SupporterCatalogFormat.mapper.writeValueAsString(mapping)
    } catch (safe: LocalAfdianRejected) {
        throw safe
    } catch (_: Exception) {
        reject(LocalAfdianFailure.UNAVAILABLE)
    }

    /** Pin a previously validated snapshot; no timestamp-wins overwrite or implicit missing-head success. */
    fun expectedRecognitionVersion(mapping: String, baseline: List<StoredSupporterRecognition>): Long {
        val next = SupporterCatalogFormat.project(SupporterCatalogFormat.mapper.readTree(mapping))
        val previous = baseline.find { it.platform == next.platform && it.key == next.key } ?: return 0L
        if (Instant.parse(next.publicValue.get("supporterSince").stringValue()) !=
            Instant.parse(previous.publicValue.get("supporterSince").stringValue()) ||
            Instant.parse(next.publicValue.get("lastSupportAt").stringValue()).isBefore(
                Instant.parse(previous.publicValue.get("lastSupportAt").stringValue()))) {
            throw SupporterStoreConflictException()
        }
        return previous.version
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

}
