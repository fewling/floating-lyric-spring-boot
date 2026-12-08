package com.floating.lyrics.identity.catalogue

import com.floating.lyrics.identity.protection.LegacyUid
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

class IdentityCatalogueSemanticsTest {
	@Test
	fun `complete synthetic collision directory retains every exact owner in an immutable non-authorizing preview`() {
		val fixture = requireNotNull(javaClass.getResource("/identity-catalogue/collision/manifest.json")) {
			"Required synthetic collision manifest fixture is missing"
		}
		val result = CatalogueDirectoryDryRun().inspect(Path.of(fixture.toURI()))
		val preview = assertIs<CatalogueDirectoryDryRunResult.Preview>(result).directory

		assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, preview.purpose)
		assertEquals("synthetic-catalogue-v1", preview.declaredCatalogueRevision)
		assertEquals(2L, preview.identityCount)
		val alias = preview.aliases.single()
		assertEquals("Reserved-Synthetic@example.invalid", alias.canonicalAlias)
		assertEquals("synthetic-exact-v1", alias.aliasPolicyVersion)
		assertEquals(
			setOf("Synthetic-Legacy-Owner", "synthetic-legacy-owner"),
			alias.retainedOwners.map { it.value }.toSet(),
		)
		assertEquals(2, alias.retainedOwners.size)
		assertTrue(alias.collision)
		assertTrue(CatalogueDirectoryBlocker.OWNERSHIP_COLLISION in preview.blockers)

		assertFailsWith<UnsupportedOperationException> {
			(alias.retainedOwners as MutableSet<LegacyUid>).clear()
		}
		assertFailsWith<UnsupportedOperationException> {
			(preview.aliases as MutableList<CatalogueAliasPreview>).clear()
		}
		assertFailsWith<UnsupportedOperationException> {
			(preview.blockers as MutableSet<CatalogueDirectoryBlocker>).clear()
		}
		assertEquals(2, alias.retainedOwners.size)
		assertEquals(1, preview.aliases.size)
	}

	@Test
	fun `reserved input retains its exact owner without collision or authority`() {
		withDirectory { directory ->
			val result = preview(directory)
			assertEquals(1L, result.identityCount)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
			assertEquals(CatalogueEvidenceState.KNOWN, result.declaredSourceRevision.state)
			assertEquals("synthetic-source-v1", result.declaredSourceRevision.value)
			assertEquals(setOf("Synthetic-Legacy-Owner"), result.aliases.single().retainedOwners.map { it.value }.toSet())
			assertFalse(result.aliases.single().collision)
			assertTrue(CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED in result.blockers)
			assertFalse(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
			assertFalse(CatalogueDirectoryBlocker.DISABLED_IDENTITY in result.blockers)
		}
	}

	@Test
	fun `multiple declared identity files retain both collision owners`() {
		withDirectory("collision") { directory ->
			val identities = read(directory, IDENTITIES)
			val records = arrayAt(identities, "/identities")
			val second = cloneNode(records[1])
			records.remove(1)
			write(directory, IDENTITIES, identities)
			val secondFile = cloneNode(identities) as ObjectNode
			arrayAt(secondFile, "/identities").removeAll().add(second)
			write(directory, "identity-second.json", secondFile)
			change(directory) { manifest ->
				val entry = cloneNode(arrayAt(manifest, "/files").first {
					it.path("role").stringValue() == "IDENTITY_RESERVATIONS"
				}) as ObjectNode
				entry.put("relativePath", "identity-second.json")
				arrayAt(manifest, "/files").add(entry)
			}
			rebind(directory)
			val result = preview(directory)
			assertEquals(2L, result.identityCount)
			assertEquals(setOf("Synthetic-Legacy-Owner", "synthetic-legacy-owner"),
				result.aliases.single().retainedOwners.map { it.value }.toSet())
		}
	}

	@Test
	fun `a consistent empty synthetic directory is only a non-authorizing preview`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) { arrayAt(it, "/identities").removeAll() }
			change(directory, ALIASES) { arrayAt(it, "/aliasOwnerships").removeAll() }
			change(directory) { manifest ->
				setIdentityTotals(manifest, 0)
				objectAt(manifest, "/coverage/expectedAliasOwnershipCount").put("value", 0)
				arrayAt(manifest, "/coverage/cohortCounts").forEach {
					objectAt(it, "/count").put("value", 0)
				}
			}
			rebind(directory)
			val result = preview(directory)
			assertEquals(0L, result.identityCount)
			assertTrue(result.aliases.isEmpty())
			assertTrue(result.blockers.isEmpty())
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
			val report = operatorReport(directory)
			assertEquals(CatalogueOperatorCode.PREVIEW_CONSISTENT_NOT_AUTHORITY, report.code)
			assertEquals(0, report.exitCode)
			assertTrue(report.humanLine().contains("identities=0 aliases=0 collisions=0"))
		}
	}

	@Test
	fun `a same-length whitespace change fails the actual detached hash`() {
		withDirectory { directory ->
			val path = directory.resolve(IDENTITIES)
			val bytes = Files.readAllBytes(path)
			val index = bytes.indexOf(0x0a.toByte())
			assertTrue(index >= 0)
			bytes[index] = 0x20
			Files.write(path, bytes)
			assertRejected(directory)
		}
	}

	@Test
	fun `declared byte length cannot differ from actual detached bytes`() {
		withDirectory { directory ->
			change(directory) {
				val entry = fileEntry(it, IDENTITIES)
				entry.put("byteLength", entry.path("byteLength").longValue() + 1L)
			}
			assertRejected(directory)
		}
	}

	@Test
	fun `declared file record count cannot differ from parsed records`() {
		withDirectory { directory ->
			change(directory) { fileEntry(it, IDENTITIES).put("recordCount", 2) }
			assertRejected(directory)
		}
	}

	@Test
	fun `detached revision handling and document kind must match the manifest`() {
		for ((field, value) in listOf(
			"catalogueRevision" to "synthetic-other-revision",
			"handlingLabel" to "RESTRICTED_AUTHORITATIVE",
			"format" to "ALIAS_OWNERSHIP_FILE",
		)) {
			withDirectory { directory ->
				change(directory, IDENTITIES) { it.put(field, value) }
				rebind(directory)
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `unsafe detached path declarations cannot escape or normalize the input root`() {
		for (path in listOf("../outside.json", "/absolute.json", "C:/outside.json", "dir//file.json",
			"dir/./file.json", "dir/../file.json", "dir\\file.json", "file://outside.json")) {
			withDirectory { directory ->
				change(directory) { fileEntry(it, ALIASES).put("relativePath", path) }
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `missing and undeclared files prevent a directory preview`() {
		withDirectory { directory ->
			Files.delete(directory.resolve(ALIASES))
			assertRejected(directory)
		}
		withDirectory { directory ->
			Files.writeString(directory.resolve("undeclared.txt"), "SYNTHETIC_DRY_RUN")
			assertRejected(directory)
		}
		withDirectory { directory ->
			Files.createDirectory(directory.resolve("undeclared-directory"))
			assertRejected(directory)
		}
	}

	@Test
	fun `relative and non-normalized manifest inputs are rejected`() {
		assertIs<CatalogueDirectoryDryRunResult.Rejected>(CatalogueDirectoryDryRun().inspect(Path.of("manifest.json")))
		withDirectory { directory ->
			val nonNormalized = directory.resolve("unneeded").resolve("..").resolve(MANIFEST)
			assertIs<CatalogueDirectoryDryRunResult.Rejected>(CatalogueDirectoryDryRun().inspect(nonNormalized))
		}
	}

	@Test
	fun `duplicate detached declarations are rejected before preview`() {
		withDirectory { directory ->
			change(directory) { arrayAt(it, "/files").add(cloneNode(arrayAt(it, "/files")[0])) }
			assertRejected(directory)
		}
	}

	@Test
	fun `proof references and caller ready flags are not directory authority`() {
		withDirectory { directory ->
			change(directory) { fileEntry(it, ALIASES).put("role", "PROOF_REFERENCES") }
			assertRejected(directory)
		}
		withDirectory { directory ->
			val proof = fixture("proof-references.json")
			Files.write(directory.resolve(ALIASES), proof)
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { it.put("ready", true) }
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { objectAt(it, "/custody/actorRef").put("value", "synthetic-claimed-administrator") }
			val result = preview(directory)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
			assertTrue(CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED in result.blockers)
			assertFalse(operatorReport(directory).humanLine().contains("synthetic-claimed-administrator"))
		}
	}

	@Test
	fun `duplicate exact identity UIDs cannot be silently overwritten`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) { arrayAt(it, "/identities").add(cloneNode(arrayAt(it, "/identities")[0])) }
			change(directory) { manifest ->
				setIdentityTotals(manifest, 2)
				setCohortCount(manifest, "PASSWORD", 2)
			}
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `duplicate identity-local claim references cannot disappear through set conversion`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val claims = arrayAt(it, "/identities/0/aliases/value")
				claims.add(cloneNode(claims[0]))
			}
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `duplicate canonical groups cannot masquerade as separate aliases`() {
		withDirectory { directory ->
			change(directory, ALIASES) { arrayAt(it, "/aliasOwnerships").add(cloneNode(arrayAt(it, "/aliasOwnerships")[0])) }
			change(directory) { objectAt(it, "/coverage/expectedAliasOwnershipCount").put("value", 2) }
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `missing and extra owners fail the full exact ownership relation`() {
		withDirectory("collision") { directory ->
			change(directory, ALIASES) {
				arrayAt(it, "/aliasOwnerships/0/owners").remove(1)
				objectAt(it, "/aliasOwnerships/0/collision").put("value", false)
			}
			change(directory, IDENTITIES) {
				arrayAt(it, "/identities").forEach { identity ->
					setMembership(identity as ObjectNode, "ALIAS_COLLISION", false, "NOT_APPLICABLE")
				}
			}
			change(directory) { setCohortCount(it, "ALIAS_COLLISION", 0) }
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory, ALIASES) {
				val owners = arrayAt(it, "/aliasOwnerships/0/owners")
				val extra = cloneNode(owners[0]) as ObjectNode
				extra.put("legacyUid", "Unresolved-Synthetic-Owner")
				owners.add(extra)
				objectAt(it, "/aliasOwnerships/0/collision").put("value", true)
			}
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `owner revisions and claim references must resolve exactly`() {
		for ((pointer, replacement) in listOf(
			"/aliasOwnerships/0/owners/0/identityRecordRevision" to "synthetic-wrong-record",
			"/aliasOwnerships/0/owners/0/claimRefs/0" to "synthetic-missing-claim",
		)) {
			withDirectory { directory ->
				change(directory, ALIASES) { replaceText(it, pointer, replacement) }
				rebind(directory)
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `canonical keys and policy versions cannot be reassigned`() {
		for ((filename, pointer) in listOf(
			ALIASES to "/aliasOwnerships/0/aliasPolicyVersion",
			ALIASES to "/aliasOwnerships/0/canonicalAlias",
			IDENTITIES to "/identities/0/aliases/value/0/canonicalPolicyVersion/value",
		)) {
			withDirectory { directory ->
				change(directory, filename) { replaceText(it, pointer, "synthetic-unreviewed-other-value") }
				rebind(directory)
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `declared collision must equal the complete distinct owner count`() {
		withDirectory("collision") { directory ->
			change(directory, ALIASES) { objectAt(it, "/aliasOwnerships/0/collision").put("value", false) }
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory, ALIASES) { objectAt(it, "/aliasOwnerships/0/collision").put("value", true) }
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `duplicate provider identifiers are not silently deduplicated`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val providers = arrayAt(it, "/identities/0/providers/value")
				providers.add(cloneNode(providers[0]))
			}
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `conflicting exact provider subjects block without merging distinct alias owners`() {
		withDirectory("collision") { directory ->
			separateCollisionAliases(directory)
			change(directory, IDENTITIES) {
				arrayAt(it, "/identities").forEach { identity ->
					objectAt(identity, "/providers/value/0/subject").put("value", "Synthetic-Shared-Provider-Subject")
				}
			}
			rebind(directory)
			val result = preview(directory)
			assertEquals(2L, result.identityCount)
			assertEquals(2, result.aliases.size)
			assertTrue(result.aliases.none { it.collision })
			assertTrue(CatalogueDirectoryBlocker.OWNERSHIP_COLLISION in result.blockers)
			assertEquals(setOf("Synthetic-Legacy-Owner", "synthetic-legacy-owner"),
				result.aliases.flatMap { it.retainedOwners }.map { it.value }.toSet())
		}
	}

	@Test
	fun `disabled identities retain reservation and an explicit restrictive disposition`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				objectAt(it, "/identities/0/disabled").put("value", true)
				setMembership(objectAt(it, "/identities/0"), "DISABLED", true, "DISABLED_BLOCKED")
			}
			change(directory) { setCohortCount(it, "DISABLED", 1) }
			rebind(directory)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.DISABLED_IDENTITY in result.blockers)
			assertEquals(setOf("Synthetic-Legacy-Owner"), result.aliases.single().retainedOwners.map { it.value }.toSet())
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
		}
	}

	@Test
	fun `deleted and tombstoned identities cannot become unreserved or enabled`() {
		for (field in listOf("deleted", "tombstoned")) {
			withDirectory { directory ->
				change(directory, IDENTITIES) {
					objectAt(it, "/identities/0/" + field).put("value", true)
					setMembership(objectAt(it, "/identities/0"), "DELETED_OR_TOMBSTONED", true, "DELETION_RETAINED_BLOCKED")
				}
				change(directory) { setCohortCount(it, "DELETED_OR_TOMBSTONED", 1) }
				rebind(directory)
				val result = preview(directory)
				assertTrue(CatalogueDirectoryBlocker.DELETED_IDENTITY in result.blockers)
				assertEquals(1, result.aliases.single().retainedOwners.size)
			}
		}
	}

	@Test
	fun `unverified contacts keep a restrictive disposition rather than verification authority`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				objectAt(it, "/identities/0/emailVerified").put("value", false)
				objectAt(it, "/identities/0/aliases/value/0/verified").put("value", false)
				setMembership(objectAt(it, "/identities/0"), "UNVERIFIED", true, "UNVERIFIED_NO_AUTO_VERIFY")
			}
			change(directory) { setCohortCount(it, "UNVERIFIED", 1) }
			rebind(directory)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.UNVERIFIED_CONTACT in result.blockers)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
		}
	}

	@Test
	fun `known anonymous input remains local-only without password or paid ownership conversion`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val identity = objectAt(it, "/identities/0")
				arrayAt(identity, "/providers/value").removeAll()
				arrayAt(identity, "/aliases/value").removeAll()
				notApplicable(objectAt(identity, "/emailVerified"))
				setMembership(identity, "PASSWORD", false, "NOT_APPLICABLE")
				setMembership(identity, "ANONYMOUS", true, "ANONYMOUS_LOCAL_ONLY")
			}
			change(directory, ALIASES) { arrayAt(it, "/aliasOwnerships").removeAll() }
			change(directory) {
				setCohortCount(it, "PASSWORD", 0)
				setCohortCount(it, "ANONYMOUS", 1)
				objectAt(it, "/coverage/expectedAliasOwnershipCount").put("value", 0)
			}
			rebind(directory)
			val result = preview(directory)
			assertTrue(result.aliases.isEmpty())
			assertTrue(CatalogueDirectoryBlocker.ANONYMOUS_LOCAL_ONLY in result.blockers)
			assertFalse(CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED in result.blockers)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
		}
	}

	@Test
	fun `federated-only input requires provider proof and is not routed to password verification`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val identity = objectAt(it, "/identities/0")
				objectAt(identity, "/providers/value/0").put("providerId", "synthetic-federated-provider")
				objectAt(identity, "/aliases/value/0/providerId").put("value", "synthetic-federated-provider")
				setMembership(identity, "PASSWORD", false, "NOT_APPLICABLE")
				setMembership(identity, "FEDERATED_ONLY", true, "PROVIDER_PROOF_REQUIRED")
			}
			change(directory) {
				setCohortCount(it, "PASSWORD", 0)
				setCohortCount(it, "FEDERATED_ONLY", 1)
			}
			rebind(directory)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.PROVIDER_PROOF_REQUIRED in result.blockers)
			assertFalse(CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED in result.blockers)
			assertEquals(1, result.aliases.single().retainedOwners.size)
		}
	}

	@Test
	fun `linked provider input retains all restrictions pending the real provider adapter`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val identity = objectAt(it, "/identities/0")
				val providers = arrayAt(identity, "/providers/value")
				val linked = cloneNode(providers[0]) as ObjectNode
				linked.put("providerId", "synthetic-linked-provider")
				providers.add(linked)
				setMembership(identity, "LINKED_PROVIDER", true, "PROVIDER_PROOF_REQUIRED")
			}
			change(directory) { setCohortCount(it, "LINKED_PROVIDER", 1) }
			rebind(directory)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.PROVIDER_PROOF_REQUIRED in result.blockers)
			assertTrue(CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED in result.blockers)
		}
	}

	@Test
	fun `stale or reassigned retained channels require ownership reconciliation`() {
		withDirectory { directory ->
			addRecoveryChannel(directory, unknownOwnership = false)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.RECOVERY_OWNERSHIP_RECONCILIATION in result.blockers)
			assertEquals(1, result.aliases.single().retainedOwners.size)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
		}
	}

	@Test
	fun `unknown retained-channel ownership cannot become an absent or verified recovery path`() {
		withDirectory { directory ->
			addRecoveryChannel(directory, unknownOwnership = true)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
			assertEquals(1, result.aliases.single().retainedOwners.size)
			assertEquals(3, operatorReport(directory).exitCode)
		}
	}

	@Test
	fun `known restriction facts cannot be hidden behind false cohort membership`() {
		for (field in listOf("disabled", "deleted", "tombstoned", "emailVerified")) {
			withDirectory { directory ->
				change(directory, IDENTITIES) {
					objectAt(it, "/identities/0/" + field).put("value", field != "emailVerified")
				}
				rebind(directory)
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `unknown writer watermark and completeness remain restrictive rather than ready`() {
		for (pointer in listOf("/writerCoverage/writerEpoch", "/writerCoverage/requiredWatermark",
			"/writerCoverage/fenceEvidenceRef", "/writerCoverage/writerInventoryComplete",
			"/writerCoverage/deltaReplayComplete")) {
			withDirectory { directory ->
				change(directory) { unknown(objectAt(it, pointer)) }
				val result = preview(directory)
				assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
				assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
				assertEquals(3, operatorReport(directory).exitCode)
			}
		}
		withDirectory { directory ->
			change(directory) { objectAt(it, "/writerCoverage/writerInventoryComplete").put("value", false) }
			assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in preview(directory).blockers)
		}
		withDirectory { directory ->
			change(directory) {
				val evidence = objectAt(it, "/writerCoverage/requiredWatermark")
				unknown(evidence)
				evidence.put("status", "UNAVAILABLE")
				evidence.put("reasonCode", "SOURCE_UNAVAILABLE")
			}
			assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in preview(directory).blockers)
		}
	}

	@Test
	fun `unknown ownership history pagination and expected coverage never establish absence`() {
		for (pointer in listOf("/coverage/ownershipHistoryComplete", "/coverage/sourcePaginationComplete",
			"/coverage/expectedIdentityCount", "/coverage/expectedAliasOwnershipCount")) {
			withDirectory { directory ->
				change(directory) { unknown(objectAt(it, pointer)) }
				val result = preview(directory)
				assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
				assertEquals(1L, result.identityCount)
				assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
			}
		}
	}

	@Test
	fun `unknown declared source revision remains unknown rather than an empty known value`() {
		withDirectory { directory ->
			change(directory) { unknown(objectAt(it, "/source/sourceRevision")) }
			val result = preview(directory)
			assertEquals(CatalogueEvidenceState.UNKNOWN, result.declaredSourceRevision.state)
			assertNull(result.declaredSourceRevision.value)
			assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
		}
	}

	@Test
	fun `unknown provider and recovery arrays cannot use DTO defaults as empty evidence`() {
		for (field in listOf("providers", "recoveryChannels")) {
			withDirectory { directory ->
				change(directory, IDENTITIES) { unknown(objectAt(it, "/identities/0/" + field)) }
				rebind(directory)
				val result = preview(directory)
				assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
				assertFalse(CatalogueDirectoryBlocker.ANONYMOUS_LOCAL_ONLY in result.blockers)
				assertEquals(setOf("Synthetic-Legacy-Owner"), result.aliases.single().retainedOwners.map { it.value }.toSet())
			}
		}
	}

	@Test
	fun `unknown disabled evidence and its cohort cannot silently become known false`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) {
				val identity = objectAt(it, "/identities/0")
				unknown(objectAt(identity, "/disabled"))
				val membership = cohort(identity, "DISABLED")
				unknown(objectAt(membership, "/membership"))
				membership.put("disposition", "UNKNOWN_BLOCKED")
			}
			change(directory) { unknown(objectAt(cohortCount(it, "DISABLED"), "/count")) }
			rebind(directory)
			val result = preview(directory)
			assertTrue(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE in result.blockers)
			assertFalse(CatalogueDirectoryBlocker.DISABLED_IDENTITY in result.blockers)
			assertEquals(CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY, result.purpose)
		}
	}

	@Test
	fun `unknown alias claims cannot leave an apparently unreserved complete graph`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) { unknown(objectAt(it, "/identities/0/aliases")) }
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `inconsistent required writer watermarks are rejected rather than treated as current`() {
		withDirectory { directory ->
			change(directory) { objectAt(it, "/writerCoverage/appliedThroughWatermark").put("value", "synthetic-other-watermark") }
			assertRejected(directory)
		}
	}

	@Test
	fun `all nine cohort kinds and their kind-specific dispositions are required`() {
		withDirectory { directory ->
			change(directory, IDENTITIES) { objectAt(it, "/identities/0/cohorts/8").put("kind", "PASSWORD") }
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory, IDENTITIES) { cohort(objectAt(it, "/identities/0"), "PASSWORD").put("disposition", "ANONYMOUS_LOCAL_ONLY") }
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory, IDENTITIES) { arrayAt(it, "/identities/0/cohorts").remove(8) }
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `cohort totals cannot contradict known membership or omit a required kind`() {
		withDirectory { directory ->
			change(directory) { setCohortCount(it, "PASSWORD", 0) }
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { objectAt(it, "/coverage/cohortCounts/8").put("kind", "PASSWORD") }
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { arrayAt(it, "/coverage/cohortCounts").remove(8) }
			assertRejected(directory)
		}
	}

	@Test
	fun `ALL is the identity total and the other six exhaustive migration buckets must reconcile`() {
		for ((state, count) in listOf("ALL" to 2L, "NOT_MIGRATED" to 2L, "LINK_ACTIVE" to 1L)) {
			withDirectory { directory ->
				change(directory) { manifest ->
					val entry = arrayAt(manifest, "/coverage/entityStateCounts").single { it.path("state").stringValue() == state }
					objectAt(entry, "/count").put("value", count)
				}
				assertRejected(directory)
			}
		}
		withDirectory { directory ->
			change(directory, IDENTITIES) { objectAt(it, "/identities/0/migration").put("value", "LINK_ACTIVE") }
			rebind(directory)
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { objectAt(it, "/coverage/entityStateCounts/6").put("state", "ALL") }
			assertRejected(directory)
		}
	}

	@Test
	fun `source intervals and evidence recording times cannot contradict manifest creation`() {
		withDirectory { directory ->
			change(directory) { objectAt(it, "/source/observationStartedAt").put("value", "2026-01-02T00:00:00Z") }
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory) { objectAt(it, "/source/observationEndedAt").put("value", "2026-01-02T00:00:00Z") }
			assertRejected(directory)
		}
		withDirectory { directory ->
			change(directory, IDENTITIES) { objectAt(it, "/identities/0/provenance/0").put("recordedAt", "2026-01-02T00:00:00Z") }
			rebind(directory)
			assertRejected(directory)
		}
	}

	@Test
	fun `invalid skipped or unreadable counts cannot produce a partial-success preview`() {
		for (field in listOf("invalidIdentityCount", "skippedIdentityCount", "unreadableIdentityCount")) {
			withDirectory { directory ->
				change(directory) { objectAt(it, "/coverage/" + field).put("value", 1) }
				assertRejected(directory)
			}
		}
	}

	@Test
	fun `operator JVM seam emits only sanitized blocked-preview counts not identity data`() {
		withDirectory { directory ->
			val report = operatorReport(directory)
			assertEquals(CatalogueOperatorCode.PREVIEW_BLOCKED_NOT_AUTHORITY, report.code)
			assertEquals(3, report.exitCode)
			assertEquals("identity_catalogue_dry_run code=PREVIEW_BLOCKED_NOT_AUTHORITY identities=1 aliases=1 collisions=0 blockers=PASSWORD_PROOF_REQUIRED",
				report.humanLine())
			assertSanitized(report.humanLine(), directory)
		}
		withDirectory("collision") { directory ->
			val report = operatorReport(directory)
			assertEquals(3, report.exitCode)
			assertTrue(report.humanLine().contains("identities=2 aliases=1 collisions=1"))
			assertTrue(report.humanLine().contains("OWNERSHIP_COLLISION"))
			assertSanitized(report.humanLine(), directory)
		}
	}

	@Test
	fun `operator arguments and directory rejection use generic unknown summaries`() {
		for (args in listOf(emptyArray<String>(), arrayOf("--wrong", "DO_NOT_ECHO@example.invalid"),
			arrayOf("--manifest", "relative.json"), arrayOf("--manifest"))) {
			val report = IdentityCatalogueOperator().run(args)
			assertEquals(CatalogueOperatorCode.INPUT_REJECTED, report.code)
			assertEquals(2, report.exitCode)
			assertTrue(report.humanLine().contains("identities=UNKNOWN aliases=UNKNOWN collisions=UNKNOWN blockers=UNKNOWN"))
			assertFalse(report.humanLine().contains("DO_NOT_ECHO"))
		}
		withDirectory { directory ->
			Files.delete(directory.resolve(ALIASES))
			val missing = operatorReport(directory)
			assertEquals(CatalogueOperatorCode.DIRECTORY_REJECTED, missing.code)
			assertEquals(2, missing.exitCode)
			assertSanitized(missing.humanLine(), directory)
			assertTrue(missing.humanLine().contains("blockers=UNKNOWN"))
		}
		withDirectory { directory ->
			change(directory) { it.put("schemaVersion", "999") }
			val invalid = operatorReport(directory)
			assertEquals(CatalogueOperatorCode.DIRECTORY_REJECTED, invalid.code)
			assertTrue(invalid.humanLine().contains("identities=UNKNOWN aliases=UNKNOWN collisions=UNKNOWN"))
			assertSanitized(invalid.humanLine(), directory)
		}
	}

	private val json = JsonMapper.builder().build()

	private fun fixture(name: String): ByteArray =
		requireNotNull(javaClass.getResourceAsStream("/identity-catalogue/" + name)) {
			"Required synthetic directory fixture is missing"
		}.use { it.readAllBytes() }

	private fun read(directory: Path, filename: String = MANIFEST): ObjectNode =
		json.readTree(Files.readAllBytes(directory.resolve(filename))) as ObjectNode

	private fun write(directory: Path, filename: String, document: JsonNode) {
		Files.write(directory.resolve(filename), json.writeValueAsBytes(document))
	}

	private fun change(directory: Path, filename: String = MANIFEST, edit: (ObjectNode) -> Unit) {
		val document = read(directory, filename)
		edit(document)
		write(directory, filename, document)
	}

	private fun cloneNode(node: JsonNode?): JsonNode =
		requireNotNull(json.readTree(json.writeValueAsBytes(requireNotNull(node))))
	private fun objectAt(node: JsonNode, pointer: String): ObjectNode = node.at(pointer) as ObjectNode
	private fun arrayAt(node: JsonNode, pointer: String): ArrayNode = node.at(pointer) as ArrayNode

	private fun replaceText(document: ObjectNode, pointer: String, replacement: String) {
		val parent = document.at(pointer.substringBeforeLast('/'))
		val key = pointer.substringAfterLast('/')
		val value = json.readTree(json.writeValueAsBytes(replacement))
		if (parent is ArrayNode) parent.set(key.toInt(), value)
		else (parent as ObjectNode).set(key, value)
	}

	private fun fileEntry(manifest: JsonNode, filename: String): ObjectNode =
		arrayAt(manifest, "/files").single { it.path("relativePath").stringValue() == filename } as ObjectNode

	/** Rebind actual detached bytes and row counts, never synthesize a success response. */
	private fun rebind(directory: Path) {
		change(directory) { manifest ->
			for (node in arrayAt(manifest, "/files")) {
				val entry = node as ObjectNode
				val bytes = Files.readAllBytes(directory.resolve(requireNotNull(entry.path("relativePath").stringValue())))
				entry.put("byteLength", bytes.size.toLong())
				entry.put("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
				val payload = json.readTree(bytes)
				val collection = when (entry.path("role").stringValue()) {
					"IDENTITY_RESERVATIONS" -> payload.path("identities")
					"ALIAS_OWNERSHIP" -> payload.path("aliasOwnerships")
					else -> null
				}
				if (collection != null && collection.isArray) entry.put("recordCount", collection.size().toLong())
			}
		}
	}

	private fun cohort(identity: JsonNode, kind: String): ObjectNode =
		arrayAt(identity, "/cohorts").single { it.path("kind").stringValue() == kind } as ObjectNode

	private fun cohortCount(manifest: JsonNode, kind: String): ObjectNode =
		arrayAt(manifest, "/coverage/cohortCounts").single { it.path("kind").stringValue() == kind } as ObjectNode

	private fun setMembership(identity: ObjectNode, kind: String, member: Boolean, disposition: String) {
		val entry = cohort(identity, kind)
		val evidence = objectAt(entry, "/membership")
		evidence.put("status", "KNOWN")
		evidence.put("value", member)
		evidence.remove("reasonCode")
		entry.put("disposition", disposition)
	}

	private fun setCohortCount(manifest: ObjectNode, kind: String, count: Long) {
		val evidence = objectAt(cohortCount(manifest, kind), "/count")
		evidence.put("status", "KNOWN")
		evidence.put("value", count)
		evidence.remove("reasonCode")
	}

	private fun setIdentityTotals(manifest: ObjectNode, total: Long) {
		objectAt(manifest, "/coverage/expectedIdentityCount").put("value", total)
		objectAt(manifest, "/coverage/readIdentityCount").put("value", total)
		for (entry in arrayAt(manifest, "/coverage/entityStateCounts")) {
			val state = entry.path("state").stringValue()
			objectAt(entry, "/count").put("value", if (state == "ALL" || state == "NOT_MIGRATED") total else 0L)
		}
	}

	private fun unknown(evidence: ObjectNode) {
		evidence.put("status", "UNKNOWN")
		evidence.put("reasonCode", "NOT_OBSERVED")
		evidence.remove("value")
	}

	private fun notApplicable(evidence: ObjectNode) {
		evidence.put("status", "NOT_APPLICABLE")
		evidence.put("reasonCode", "NOT_APPLICABLE_BY_POLICY")
		evidence.remove("value")
		objectAt(evidence, "/provenance/0").put("method", "POLICY_RULE")
	}

	private fun preview(directory: Path): CatalogueDirectoryPreview =
		assertIs<CatalogueDirectoryDryRunResult.Preview>(
			CatalogueDirectoryDryRun().inspect(directory.resolve(MANIFEST)),
		).directory

	private fun assertRejected(directory: Path) {
		val rejected = assertIs<CatalogueDirectoryDryRunResult.Rejected>(
			CatalogueDirectoryDryRun().inspect(directory.resolve(MANIFEST)),
		)
		assertTrue(rejected.code != CatalogueDirectoryRejection.VALIDATION_NOT_ESTABLISHED)
	}

	private fun operatorReport(directory: Path): CatalogueOperatorReport =
		IdentityCatalogueOperator().run(arrayOf("--manifest", directory.resolve(MANIFEST).toString()))

	private fun assertSanitized(line: String, directory: Path) {
		for (privateValue in listOf("Synthetic-Legacy-Owner", "synthetic-legacy-owner",
			"Reserved-Synthetic@example.invalid", directory.toString(), "synthetic-actor", "synthetic-audit")) {
			assertFalse(line.contains(privateValue))
		}
		assertFalse(line.contains("@"))
		assertFalse(line.contains("\n"))
	}

	private fun separateCollisionAliases(directory: Path) {
		change(directory, IDENTITIES) {
			val second = objectAt(it, "/identities/1/aliases/value/0")
			second.put("rawValue", "Other-Synthetic@example.invalid")
			objectAt(second, "/canonicalValue").put("value", "Other-Synthetic@example.invalid")
			arrayAt(it, "/identities").forEach { identity ->
				setMembership(identity as ObjectNode, "ALIAS_COLLISION", false, "NOT_APPLICABLE")
			}
		}
		change(directory, ALIASES) {
			val groups = arrayAt(it, "/aliasOwnerships")
			val original = groups[0] as ObjectNode
			val owners = arrayAt(original, "/owners")
			val secondOwner = cloneNode(owners[1])
			owners.remove(1)
			objectAt(original, "/collision").put("value", false)
			val other = cloneNode(original) as ObjectNode
			other.put("canonicalAlias", "Other-Synthetic@example.invalid")
			arrayAt(other, "/owners").removeAll().add(secondOwner)
			groups.add(other)
		}
		change(directory) {
			setCohortCount(it, "ALIAS_COLLISION", 0)
			objectAt(it, "/coverage/expectedAliasOwnershipCount").put("value", 2)
		}
	}

	private fun addRecoveryChannel(directory: Path, unknownOwnership: Boolean) {
		val manifest = read(directory)
		change(directory, IDENTITIES) {
			val identity = objectAt(it, "/identities/0")
			val channel = json.createObjectNode()
			channel.put("channelRef", "synthetic-retained-channel")
			channel.put("kind", "EMAIL")
			channel.set("rawValue", cloneNode(objectAt(identity, "/aliases/value/0/canonicalValue")))
			channel.set("verified", cloneNode(objectAt(identity, "/emailVerified")))
			channel.set("verifiedAt", cloneNode(objectAt(manifest, "/source/observationStartedAt")))
			channel.set("ownershipCurrent", cloneNode(objectAt(identity, "/disabled")))
			channel.set("staleOrReassigned", cloneNode(objectAt(identity, "/emailVerified")))
			channel.set("lastOwnershipCheckAt", cloneNode(objectAt(manifest, "/source/observationEndedAt")))
			channel.set("provenance", cloneNode(identity.path("provenance")))
			if (unknownOwnership) {
				unknown(objectAt(channel, "/ownershipCurrent"))
				objectAt(channel, "/staleOrReassigned").put("value", false)
				unknown(objectAt(channel, "/lastOwnershipCheckAt"))
				val assessment = cohort(identity, "STALE_OR_REASSIGNED_RECOVERY")
				unknown(objectAt(assessment, "/membership"))
				assessment.put("disposition", "UNKNOWN_BLOCKED")
			} else {
				setMembership(identity, "STALE_OR_REASSIGNED_RECOVERY", true,
					"RECOVERY_OWNERSHIP_RECONCILIATION_REQUIRED")
			}
			arrayAt(identity, "/recoveryChannels/value").add(channel)
		}
		change(directory) {
			if (unknownOwnership) unknown(objectAt(cohortCount(it, "STALE_OR_REASSIGNED_RECOVERY"), "/count"))
			else setCohortCount(it, "STALE_OR_REASSIGNED_RECOVERY", 1)
		}
		rebind(directory)
	}

	private fun withDirectory(kind: String = "reserved", action: (Path) -> Unit) {
		val scratch = Path.of(requireNotNull(System.getenv("TMPDIR")) { "Explicit owned TMPDIR is required" })
		require(scratch.isAbsolute && scratch.normalize() == scratch)
		require(Files.isDirectory(scratch, LinkOption.NOFOLLOW_LINKS))
		checkNoReparseAncestors(scratch)
		val owned = Files.createTempDirectory(scratch, "catalogue-semantics-")
		try {
			for (name in listOf(MANIFEST, IDENTITIES, ALIASES)) {
				Files.write(owned.resolve(name), fixture(kind + "/" + name))
			}
			action(owned)
		} finally {
			deleteOwned(owned, scratch)
		}
	}

	/** Validate the absolute owned root before any recursive cleanup; never follow links. */
	private fun deleteOwned(owned: Path, scratch: Path) {
		require(owned.isAbsolute && owned.normalize() == owned && owned != scratch && owned.startsWith(scratch))
		checkNoReparseAncestors(scratch)
		fun remove(path: Path) {
			require(path.isAbsolute && path.normalize() == path && path.startsWith(owned))
			val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
			if (isReparse(path, attrs)) {
				Files.delete(path) // Remove this test-owned link, never its target.
				return
			}
			if (attrs.isDirectory) Files.newDirectoryStream(path).use { entries -> entries.forEach(::remove) }
			Files.delete(path)
		}
		remove(owned)
	}

	private fun checkNoReparseAncestors(path: Path) {
		val chain = mutableListOf<Path>()
		var current: Path? = path
		while (current != null) {
			chain.add(current)
			current = current.parent
		}
		for (entry in chain.asReversed()) {
			val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
			require(!isReparse(entry, attrs))
		}
	}

	private fun isReparse(path: Path, attrs: BasicFileAttributes): Boolean =
		attrs.isSymbolicLink || attrs.isOther ||
			(File.separatorChar == '\\' &&
				((Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS) as Int) and 0x400) != 0)

	private companion object {
		const val MANIFEST = "manifest.json"
		const val IDENTITIES = "identity-reservations.json"
		const val ALIASES = "alias-ownership.json"
	}

}
