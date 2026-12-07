package com.floating.lyrics.core.supporters

import java.security.MessageDigest
import java.util.HexFormat

/** Original private lookup identity, not a provider delivery ID or public recognition. */
internal data class SupporterHintIdentity(val key: SupporterEventKey, val rawPayloadSha256: String) {
    init {
        if (key.platform != SupporterPlatform.AFDIAN || !rawPayloadSha256.matches(Regex("[0-9a-f]{64}"))) {
            throw SupportersUnavailableException()
        }
        SupporterPendingKeys.sortKey(key)
    }
}

/** Caller authenticates first. This declaration cannot carry a fabricated mapped event. */
internal class AuthenticatedSupporterHint(val key: SupporterEventKey, rawPayload: ByteArray) {
    private val payload = rawPayload.copyOf()
    val identity: SupporterHintIdentity

    init {
        SupporterVerificationKeys.headKey(key)
        if (payload.size > maxPayloadBytes) throw SupportersUnavailableException()
        val root = SupporterCatalogFormat.decodeJson(payload, maxPayloadBytes)
        val data = root.get("data")
        val order = data?.get("order")
        val hint = order?.get("out_trade_no")
        if (!root.isObject || data?.isObject != true || data.get("type")?.isString != true ||
            data.get("type").stringValue() != "order" || order?.isObject != true ||
            hint?.isString != true || hint.stringValue() != key.eventId) throw SupportersUnavailableException()
        identity = SupporterHintIdentity(key,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)))
    }

    fun rawPayloadBytes(): ByteArray = payload.copyOf()

    companion object {
        const val maxPayloadBytes = 65_536
        const val kind = "supporter-authenticated-hint-v1"
        const val state = "UNVERIFIED"
    }
}

/** A raw authenticated hint is not a RECEIVED/APPLIED mapped receipt. */
internal sealed interface SupporterIngressRecord {
    data class Unverified(val hint: AuthenticatedSupporterHint) : SupporterIngressRecord
    data class Mapped(
        val receipt: SupporterEventReceipt,
        val mappingDeclarationSha256: String,
        val afdianSource: LocalAfdianSourceProvenance? = null,
        val reconciliation: LocalAfdianReconciliationRequest? = null,
    ) : SupporterIngressRecord
}

internal interface AuthenticatedSupporterInbox {
    fun receiveAuthenticated(hint: AuthenticatedSupporterHint): SupporterIngressRecord
    fun ingress(key: SupporterEventKey): SupporterIngressRecord?
}
