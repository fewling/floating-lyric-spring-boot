package com.floating.lyrics.identity.protection

import java.util.Collections

/** An opaque source identifier. No trimming, case folding or UUID conversion is performed. */
data class LegacyUid(val value: String)

/** An alias-policy output, not a substitute for an opaque source identifier. */
data class CanonicalAlias(val value: String)

/** Supplied by the server composition root; no production normalization policy is assumed here. */
interface ServerAliasPolicy {
	val version: String

	fun canonicalize(rawAlias: String): CanonicalAlias?
}

enum class CatalogueReadiness {
	READY,
	NOT_READY,
}

/**
 * Trusted reader evidence, never fields accepted from a public signup request.
 * Revision and watermarks are opaque source values, not production storage keys.
 */
data class CatalogueAuthority(
	val revision: String,
	val readiness: CatalogueReadiness,
	val watermark: String,
	val requiredWatermark: String,
	val aliasPolicyVersion: String,
)

sealed interface CatalogueRead {
	class Available(
		val authority: CatalogueAuthority,
		retainedOwners: Set<LegacyUid>,
	) : CatalogueRead {
		val retainedOwners: Set<LegacyUid> = Collections.unmodifiableSet(LinkedHashSet(retainedOwners))
	}

	data object Unavailable : CatalogueRead
}

/** Read-only authority boundary. It cannot create a UUID, link, account or verification claim. */
fun interface ReservationCatalogue {
	fun lookup(alias: CanonicalAlias, aliasPolicyVersion: String): CatalogueRead
}

/** A public alias is untrusted input. No client UID, metadata flag or exception grant is accepted. */
data class PublicSignupRequest(val rawAlias: String)

enum class SignupDenialReason {
	AUTHORITY_NOT_ESTABLISHED,
}

sealed interface PublicSignupDecision {
	/** Allows only fresh issuer signup; it grants no legacy link, app UUID or verification. */
	data object AllowFreshUnlinkedUnverified : PublicSignupDecision

	data class Denied(val reason: SignupDenialReason) : PublicSignupDecision
}

class PublicIssuerSignupGuard(
	private val aliasPolicy: ServerAliasPolicy,
	private val catalogue: ReservationCatalogue,
) {
	fun decide(request: PublicSignupRequest): PublicSignupDecision {
		val denied = PublicSignupDecision.Denied(SignupDenialReason.AUTHORITY_NOT_ESTABLISHED)
		return try {
			if (request.rawAlias.isBlank()) return denied
			val policyVersion = aliasPolicy.version
			if (policyVersion.isBlank()) return denied
			val alias = aliasPolicy.canonicalize(request.rawAlias) ?: return denied
			if (alias.value.isBlank()) return denied

			when (val read = catalogue.lookup(alias, policyVersion)) {
				CatalogueRead.Unavailable -> denied
				is CatalogueRead.Available -> {
					val authority = read.authority
					if (
						authority.readiness != CatalogueReadiness.READY ||
						authority.revision.isBlank() ||
						authority.watermark.isBlank() ||
						authority.requiredWatermark.isBlank() ||
						authority.watermark != authority.requiredWatermark ||
						authority.aliasPolicyVersion != policyVersion ||
						read.retainedOwners.isNotEmpty()
					) {
						denied
					} else {
						PublicSignupDecision.AllowFreshUnlinkedUnverified
					}
				}
			}
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
			denied
		} catch (_: Exception) {
			// Do not log alias/input or turn VM-fatal Errors into ordinary authority failures.
			denied
		}
	}
}
