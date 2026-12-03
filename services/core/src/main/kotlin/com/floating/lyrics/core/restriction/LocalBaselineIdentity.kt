package com.floating.lyrics.core.restriction

/** Supplied local artifact pins, not authenticated owner/release authorization. */
internal data class LocalBaselineIdentity(
    val artifactSha256: String,
    val schemaSha256: String,
    val sourceCommit: String,
) {
    init {
        if (!Regex("[0-9a-f]{64}").matches(artifactSha256) ||
            !Regex("[0-9a-f]{64}").matches(schemaSha256) ||
            !Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})").matches(sourceCommit)
        ) throw LocalRestrictionCommandException()
    }
}
