package com.floating.lyrics.core.config

/** Private local release boundary; the declaration is SDK-free and already format-validated. */
internal fun interface LocalRuntimeConfigActivationPort {
    fun activate(declaration: LocalRuntimeConfigDeclaration): LocalRuntimeConfigActivationResult
}

internal sealed interface LocalRuntimeConfigActivationResult {
    data class Confirmed(
        val operationId: String,
        val generation: Long,
        val activeGeneration: Long,
        val replayed: Boolean,
    ) : LocalRuntimeConfigActivationResult

    data object Unconfirmed : LocalRuntimeConfigActivationResult
    data object Conflict : LocalRuntimeConfigActivationResult
    data object Unavailable : LocalRuntimeConfigActivationResult
}
