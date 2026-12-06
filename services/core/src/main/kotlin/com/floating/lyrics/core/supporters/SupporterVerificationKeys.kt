package com.floating.lyrics.core.supporters

/** Validate the longest event-bound verification key before accepting durable responsibility. */
internal object SupporterVerificationKeys {
    fun headKey(key: SupporterEventKey): String =
        headKeyIfFits(key) ?: throw SupportersUnavailableException()

    /** A legacy mapped key can fit its original event/recovery roles but not this newer role. */
    fun headKeyIfFits(key: SupporterEventKey): String? {
        if (key.platform != SupporterPlatform.AFDIAN) throw SupportersUnavailableException()
        val event = SupporterPendingKeys.sortKey(key)
        val verification = "verify#" + event.removePrefix("event#")
        if (verification.toByteArray(Charsets.UTF_8).size > 1024) return null
        return verification
    }
}
