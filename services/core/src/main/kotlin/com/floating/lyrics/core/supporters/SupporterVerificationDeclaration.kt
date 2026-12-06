package com.floating.lyrics.core.supporters

import java.security.MessageDigest
import java.util.HexFormat

/** Complete immutable mapping declaration; expected version is part of its identity. */
internal object SupporterVerificationDeclaration {
    private val digestPattern = Regex("[0-9a-f]{64}")

    fun sha256(mappingSha256: String, expectedRecognitionVersion: Long): String {
        if (!mappingSha256.matches(digestPattern) || expectedRecognitionVersion < 0L) throw SupportersUnavailableException()
        val declaration = SupporterCatalogFormat.mapper.createObjectNode()
            .put("mappingSha256", mappingSha256).put("expectedRecognitionVersion", expectedRecognitionVersion)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(SupporterCatalogFormat.encode(declaration)))
    }
}
