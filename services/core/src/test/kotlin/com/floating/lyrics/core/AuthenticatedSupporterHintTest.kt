package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.AuthenticatedSupporterHint
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterHintIdentity
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AuthenticatedSupporterHintTest {
    @Test
    fun newRawHintsFitTheirJournalWithoutNarrowingExistingMappedIdentity() {
        val accepted = SupporterEventKey(SupporterPlatform.AFDIAN, "x".repeat(757))
        assertEquals(accepted, AuthenticatedSupporterHint(accepted, callback(accepted)).identity.key)

        // This identity fits the original event key, but not the longer verification key.
        val existing = SupporterEventKey(SupporterPlatform.AFDIAN, "x".repeat(758))
        assertEquals(existing, SupporterHintIdentity(existing, "a".repeat(64)).key)
        assertThrows(SupportersUnavailableException::class.java) {
            AuthenticatedSupporterHint(existing, callback(existing))
        }
    }

    private fun callback(key: SupporterEventKey): ByteArray =
        """{"data":{"type":"order","order":{"out_trade_no":"${key.eventId}"}}}""".toByteArray(Charsets.UTF_8)
}
