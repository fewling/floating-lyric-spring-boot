package com.floating.lyrics.core.supporters

/** Exact provider ownership, not an application identity or payment authority. */
internal enum class SupporterPlatform(val wireName: String) {
    AFDIAN("afdian"),
    KOFI("kofi"),
}

internal data class SupporterEventKey(val platform: SupporterPlatform, val eventId: String)

/**
 * Explicit synthetic driver input. An eventual provider adapter must establish
 * authenticity and chronology before calling the shared receipt boundary.
 */
internal class SyntheticMappedSupporterEvent(
    val key: SupporterEventKey,
    rawPayload: ByteArray,
    val recognitionJson: String,
    val expectedRecognitionVersion: Long,
) {
    private val payload = rawPayload.copyOf()

    fun rawPayloadBytes(): ByteArray = payload.copyOf()
}

internal enum class SupporterReceiptState { RECEIVED, APPLIED }

internal data class SupporterEventReceipt(
    val key: SupporterEventKey,
    val rawPayloadSha256: String,
    val state: SupporterReceiptState,
    val recognitionVersion: Long? = null,
    val catalogVersion: Long? = null,
)

/** One shared durable inbox/projection boundary for both provider namespaces. */
internal interface SharedSupporterStore {
    /** Explicit local synthetic initialization, never an implicit production empty success. */
    fun initializeSynthetic(writerEpoch: Long)

    /** A receipt acknowledges inbox persistence, not completed publication. */
    fun receive(event: SyntheticMappedSupporterEvent): SupporterEventReceipt

    fun receipt(key: SupporterEventKey): SupporterEventReceipt?

    fun publish(key: SupporterEventKey, expectedWriterEpoch: Long): SupporterEventReceipt
}

/** A known identity/declaration or writer/version precondition conflict, never an overwrite. */
internal class SupporterStoreConflictException : RuntimeException("Supporter store operation conflicts with durable state.")

/** The operation may have committed; absence/read failure does not establish rollback. */
internal class SupporterStoreUnconfirmedException : RuntimeException("Supporter store operation is unconfirmed; use exact readback or retry.")
