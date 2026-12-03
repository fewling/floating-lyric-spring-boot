package com.floating.lyrics.core.config

/** Boundary for authoritative configuration storage; no cloud SDK leaks into the read API. */
internal fun interface RuntimeConfigReadPort {
    fun read(): RuntimeConfigSelection
}

class RuntimeConfigUnavailableException(cause: Throwable? = null) :
    RuntimeException("Runtime configuration is unavailable.", cause)
