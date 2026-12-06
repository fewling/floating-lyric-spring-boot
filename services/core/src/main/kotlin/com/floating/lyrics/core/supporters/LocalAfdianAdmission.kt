package com.floating.lyrics.core.supporters

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal enum class LocalAfdianFailure { MALFORMED, UNAUTHENTICATED, CONFLICT, TOO_LARGE, UNAVAILABLE }

/** Safe classification only: private callback/provider/store exception details never cross HTTP. */
internal class LocalAfdianRejected(val failure: LocalAfdianFailure) :
    RuntimeException("Synthetic Afdian ingress request rejected.")

/** Persist authenticated work before verification; only mapped receive is acknowledged, never publication. */
internal class LocalAfdianAdmission(
    private val inbox: AuthenticatedSupporterInbox,
    private val verification: LocalAfdianVerificationCoordinator,
    verificationToken: String,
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
        try {
            // Read a mapped replay before constructing a new raw variant or sampling Clock/provider.
            val existing = inbox.ingress(key)
            if (existing is SupporterIngressRecord.Mapped) {
                val digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawCallback))
                confirm(existing.receipt, key, digest)
                return
            }
            val hint = try { AuthenticatedSupporterHint(key, rawCallback) }
                catch (_: Exception) { reject(LocalAfdianFailure.MALFORMED) }
            val received = inbox.receiveAuthenticated(hint)
            if (received is SupporterIngressRecord.Mapped) {
                confirm(received.receipt, key, hint.identity.rawPayloadSha256)
                return
            }
            val observed = verification.verify(key, hint.identity.rawPayloadSha256, initialOnly = true)
            val mapped = observed.ingress as? SupporterIngressRecord.Mapped ?: reject(LocalAfdianFailure.UNAVAILABLE)
            confirm(mapped.receipt, key, hint.identity.rawPayloadSha256)
        } catch (safe: LocalAfdianRejected) {
            throw safe
        } catch (_: SupporterStoreConflictException) {
            reject(LocalAfdianFailure.CONFLICT)
        } catch (_: Exception) {
            reject(LocalAfdianFailure.UNAVAILABLE)
        }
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

    private fun confirm(receipt: SupporterEventReceipt, key: SupporterEventKey, digest: String) {
        if (receipt.key != key || receipt.rawPayloadSha256 != digest) reject(LocalAfdianFailure.CONFLICT)
    }

    private fun utf8(value: String, failure: LocalAfdianFailure): ByteArray = try {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        ByteArray(encoded.remaining()).also { encoded.get(it) }
    } catch (_: Exception) { reject(failure) }

    private fun reject(failure: LocalAfdianFailure): Nothing = throw LocalAfdianRejected(failure)

    companion object {
        const val maxCallbackBytes = 65_536
    }
}
