package com.floating.lyrics.identity.protection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PublicIssuerSignupGuardTest {

	@Test
	fun `ready current catalogue permits unreserved signup without legacy ownership or verification`() {
		// Exact spelling is a synthetic test policy, not an approved production alias policy.
		val aliasPolicy = object : ServerAliasPolicy {
			override val version = "test-exact-v1"

			override fun canonicalize(rawAlias: String) = CanonicalAlias(rawAlias)
		}
		val authority = CatalogueAuthority(
			revision = "fixture-revision-001",
			readiness = CatalogueReadiness.READY,
			watermark = "fixture-watermark-001",
			requiredWatermark = "fixture-watermark-001",
			aliasPolicyVersion = aliasPolicy.version,
		)
		val catalogue = ReservationCatalogue { _, _ ->
			CatalogueRead.Available(authority = authority, retainedOwners = emptySet())
		}
		val guard = PublicIssuerSignupGuard(aliasPolicy, catalogue)

		assertEquals(
			PublicSignupDecision.AllowFreshUnlinkedUnverified,
			guard.decide(PublicSignupRequest(rawAlias = "new-owner@example.invalid")),
		)
	}

	@Test
	fun `signup uses the server canonical alias and its version at the catalogue boundary`() {
		// An explicit synthetic mapping, not a proposed case-folding or production policy.
		val policy = syntheticPolicy(policyVersion = "test-map-v1") { rawAlias ->
			if (rawAlias == "Request-Sentinel@example.invalid") {
				CanonicalAlias("canonical-sentinel@example.invalid")
			} else {
				null
			}
		}
		val catalogue = ReservationCatalogue { alias, version ->
			if (alias.value == "canonical-sentinel@example.invalid" && version == "test-map-v1") {
				available(authority = readyAuthority().copy(aliasPolicyVersion = "test-map-v1"))
			} else {
				CatalogueRead.Unavailable
			}
		}

		assertEquals(
			PublicSignupDecision.AllowFreshUnlinkedUnverified,
			PublicIssuerSignupGuard(policy, catalogue)
				.decide(PublicSignupRequest("Request-Sentinel@example.invalid")),
		)
	}

	@Test
	fun `a reserved alias cannot create a fresh owner even with a ready current catalogue`() {
		assertGenericDenial(decision(read = available(owners = setOf(LegacyUid("Opaque-Legacy-Owner")))))
	}

	@Test
	fun `competing legacy owners block signup rather than selecting or merging an owner`() {
		val owners = setOf(LegacyUid("Opaque-Legacy-Owner"), LegacyUid("opaque-legacy-owner"))

		assertGenericDenial(decision(read = available(owners = owners)))
	}

	@Test
	fun `unavailable catalogue authority cannot be interpreted as an unreserved alias`() {
		assertGenericDenial(decision(read = CatalogueRead.Unavailable))
	}

	@Test
	fun `an unpublished catalogue cannot authorize a fresh signup`() {
		val authority = readyAuthority().copy(readiness = CatalogueReadiness.NOT_READY)

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `a view without an authoritative revision cannot authorize signup`() {
		assertGenericDenial(decision(read = available(authority = readyAuthority().copy(revision = ""))))
	}

	@Test
	fun `whitespace does not supply an authoritative revision`() {
		assertGenericDenial(decision(read = available(authority = readyAuthority().copy(revision = " \t"))))
	}

	@Test
	fun `an unwatermarked view cannot establish catalogue coverage`() {
		assertGenericDenial(decision(read = available(authority = readyAuthority().copy(watermark = ""))))
	}

	@Test
	fun `missing required watermark cannot establish current coverage`() {
		val authority = readyAuthority().copy(requiredWatermark = "")

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `matching empty watermarks do not prove current coverage`() {
		val authority = readyAuthority().copy(watermark = "", requiredWatermark = "")

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `a view inconsistent with its required watermark cannot authorize a fresh signup`() {
		val authority = readyAuthority().copy(requiredWatermark = "fixture-watermark-002")

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `catalogue evidence from a different alias policy cannot establish absence`() {
		val authority = readyAuthority().copy(aliasPolicyVersion = "different-test-policy-v1")

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `unversioned catalogue alias evidence cannot authorize signup`() {
		val authority = readyAuthority().copy(aliasPolicyVersion = "")

		assertGenericDenial(decision(read = available(authority = authority)))
	}

	@Test
	fun `a missing public alias cannot be authorized by a permissive reader`() {
		val policy = syntheticPolicy { CanonicalAlias("synthetic-canonical@example.invalid") }

		assertGenericDenial(decision(policy = policy, rawAlias = ""))
	}

	@Test
	fun `a blank public alias cannot be authorized by a permissive reader`() {
		val policy = syntheticPolicy { CanonicalAlias("synthetic-canonical@example.invalid") }

		assertGenericDenial(decision(policy = policy, rawAlias = " \t"))
	}

	@Test
	fun `an alias rejected by the server policy cannot become a fresh signup`() {
		assertGenericDenial(decision(policy = syntheticPolicy { null }))
	}

	@Test
	fun `an empty canonical alias cannot authorize signup`() {
		assertGenericDenial(decision(policy = syntheticPolicy { CanonicalAlias("") }))
	}

	@Test
	fun `a blank canonical alias cannot authorize signup`() {
		assertGenericDenial(decision(policy = syntheticPolicy { CanonicalAlias(" \t") }))
	}

	@Test
	fun `an unversioned server policy cannot authorize signup`() {
		val view = available(authority = readyAuthority().copy(aliasPolicyVersion = ""))

		assertGenericDenial(decision(read = view, policy = syntheticPolicy(policyVersion = "")))
	}

	@Test
	fun `whitespace does not supply a server policy version`() {
		val view = available(authority = readyAuthority().copy(aliasPolicyVersion = " \t"))

		assertGenericDenial(decision(read = view, policy = syntheticPolicy(policyVersion = " \t")))
	}

	@Test
	fun `ordinary catalogue read failure returns only generic denial`() {
		val catalogue = ReservationCatalogue { _, _ ->
			throw IllegalStateException("synthetic catalogue unavailable")
		}

		assertGenericDenial(
			PublicIssuerSignupGuard(syntheticPolicy(), catalogue)
				.decide(PublicSignupRequest("new-owner@example.invalid")),
		)
	}

	@Test
	fun `ordinary server canonicalization failure returns only generic denial`() {
		val policy = syntheticPolicy { throw IllegalStateException("synthetic policy unavailable") }

		assertGenericDenial(decision(policy = policy))
	}

	@Test
	fun `failure to read the server policy version returns only generic denial`() {
		val policy = object : ServerAliasPolicy {
			override val version: String
				get() = throw IllegalStateException("synthetic policy version unavailable")

			override fun canonicalize(rawAlias: String) = CanonicalAlias(rawAlias)
		}

		assertGenericDenial(decision(policy = policy))
	}

	@Test
	fun `interrupted catalogue reads deny signup and restore the interrupt flag`() {
		val previouslyInterrupted = Thread.interrupted()
		try {
			val catalogue = ReservationCatalogue { _, _ ->
				throw InterruptedException("synthetic read interruption")
			}

			assertGenericDenial(
				PublicIssuerSignupGuard(syntheticPolicy(), catalogue)
					.decide(PublicSignupRequest("new-owner@example.invalid")),
			)
			assertTrue(Thread.currentThread().isInterrupted)
		} finally {
			Thread.interrupted()
			if (previouslyInterrupted) Thread.currentThread().interrupt()
		}
	}

	@Test
	fun `a VM-fatal catalogue error is not disguised as unavailable authority`() {
		val fatal = object : VirtualMachineError("synthetic fatal sentinel") {}
		val catalogue = ReservationCatalogue { _, _ -> throw fatal }
		val guard = PublicIssuerSignupGuard(syntheticPolicy(), catalogue)

		val propagated = assertFailsWith<VirtualMachineError> {
			guard.decide(PublicSignupRequest("new-owner@example.invalid"))
		}

		assertSame(fatal, propagated)
	}

	@Test
	fun `a VM-fatal policy error is not disguised as an ordinary signup denial`() {
		val fatal = object : VirtualMachineError("synthetic fatal sentinel") {}
		val policy = syntheticPolicy { throw fatal }

		val propagated = assertFailsWith<VirtualMachineError> {
			decision(policy = policy)
		}

		assertSame(fatal, propagated)
	}

	@Test
	fun `mutating a catalogue backing set cannot release a retained reservation`() {
		val backingSet = mutableSetOf(LegacyUid("Opaque-Legacy-Owner"))
		val observedView = CatalogueRead.Available(
			authority = readyAuthority(),
			retainedOwners = backingSet,
		)
		backingSet.clear()
		val catalogue = ReservationCatalogue { _, _ -> observedView }

		assertGenericDenial(
			PublicIssuerSignupGuard(syntheticPolicy(), catalogue)
				.decide(PublicSignupRequest("new-owner@example.invalid")),
		)
	}

	private fun readyAuthority() = CatalogueAuthority(
		revision = "fixture-revision-001",
		readiness = CatalogueReadiness.READY,
		watermark = "fixture-watermark-001",
		requiredWatermark = "fixture-watermark-001",
		aliasPolicyVersion = "test-exact-v1",
	)

	private fun available(
		authority: CatalogueAuthority = readyAuthority(),
		owners: Set<LegacyUid> = emptySet(),
	) = CatalogueRead.Available(authority = authority, retainedOwners = owners)

	// Both synthetic policies are test-only candidates, not production alias-policy approval.
	private fun syntheticPolicy(
		policyVersion: String = "test-exact-v1",
		canonicalizer: (String) -> CanonicalAlias? = { CanonicalAlias(it) },
	): ServerAliasPolicy = object : ServerAliasPolicy {
		override val version = policyVersion

		override fun canonicalize(rawAlias: String) = canonicalizer(rawAlias)
	}

	private fun decision(
		read: CatalogueRead = available(),
		policy: ServerAliasPolicy = syntheticPolicy(),
		rawAlias: String = "new-owner@example.invalid",
	): PublicSignupDecision = PublicIssuerSignupGuard(policy, ReservationCatalogue { _, _ -> read })
		.decide(PublicSignupRequest(rawAlias))

	private fun assertGenericDenial(actual: PublicSignupDecision) {
		assertEquals(
			PublicSignupDecision.Denied(SignupDenialReason.AUTHORITY_NOT_ESTABLISHED),
			actual,
		)
	}
}
