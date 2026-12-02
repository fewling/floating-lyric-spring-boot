package com.floating.lyrics.core.config

import tools.jackson.databind.JsonNode

/** Boundary for authoritative configuration storage; no cloud SDK leaks into the read API. */
fun interface RuntimeConfigReadPort {
    fun read(): JsonNode
}

class RuntimeConfigUnavailableException(cause: Throwable? = null) :
    RuntimeException("Runtime configuration is unavailable.", cause)
