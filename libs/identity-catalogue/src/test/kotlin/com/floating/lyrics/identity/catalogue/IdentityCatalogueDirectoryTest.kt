package com.floating.lyrics.identity.catalogue

import com.floating.lyrics.identity.catalogue.generated.CatalogueManifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

class IdentityCatalogueDirectoryTest {

	@Test
	fun `valid reserved manifest parses into its generated carrier without establishing authority`() {
		val bytes = requireNotNull(javaClass.getResourceAsStream("/identity-catalogue/reserved/manifest.json")) {
			"Required synthetic reserved manifest fixture is missing"
		}.use { it.readAllBytes() }

		val manifest: CatalogueManifest = try {
			StrictCatalogueDocuments().parseManifest(bytes)
		} catch (_: CatalogueFormatException) {
			fail("A valid bounded synthetic manifest must parse into its generated carrier")
		}

		assertEquals("synthetic-catalogue-v1", manifest.catalogueRevision)
		assertEquals(CatalogueManifest.HandlingLabelEnum.SYNTHETIC_DRY_RUN, manifest.handlingLabel)
		// Parsing this declared synthetic carrier does not establish current catalogue authority.
	}

	@Test
	fun `reserved identity records retain exact identifiers and explicit false and empty evidence`() {
		val carrier = parser.parseIdentityReservations(fixture("reserved/identity-reservations.json"))
		val identity = carrier.identities.single()

		assertEquals("synthetic-catalogue-v1", carrier.catalogueRevision)
		assertEquals("Synthetic-Legacy-Owner", identity.legacyUid)
		assertEquals("synthetic-record-v1", identity.recordRevision)
		assertEquals("KNOWN", identity.deleted.status.value)
		assertEquals(false, identity.deleted.value)
		assertEquals("KNOWN", identity.recoveryChannels.status.value)
		assertTrue(requireNotNull(identity.recoveryChannels.value).isEmpty())
		assertEquals("Reserved-Synthetic@example.invalid", requireNotNull(identity.aliases.value).single().rawValue)
	}

	@Test
	fun `reserved alias ownership parses into the generated relation without releasing its owner`() {
		val carrier = parser.parseAliasOwnership(fixture("reserved/alias-ownership.json"))
		val group = carrier.aliasOwnerships.single()

		assertEquals("Reserved-Synthetic@example.invalid", group.canonicalAlias)
		assertEquals("synthetic-exact-v1", group.aliasPolicyVersion)
		assertEquals("Synthetic-Legacy-Owner", group.owners.single().legacyUid)
		assertEquals(setOf("synthetic-email-claim"), group.owners.single().claimRefs)
		assertEquals("KNOWN", group.collision.status.value)
		assertEquals(false, group.collision.value)
	}

	@Test
	fun `proof references parse only as recorded metadata with explicitly unknown consumption`() {
		val carrier = parser.parseProofReferences(fixture("proof-references.json"))
		val reference = carrier.proofReferences.single()

		assertEquals("synthetic-audit-reference-NOT-A-GRANT", reference.referenceId)
		assertEquals("Synthetic-Legacy-Owner", reference.legacyUid)
		assertEquals("AUTHORIZED_OPERATOR", reference.kind.value)
		assertEquals("ADMIN_EXCEPTION", reference.operation.value)
		assertEquals("synthetic-pool", reference.target.poolRef)
		assertEquals("UNKNOWN", reference.consumption.status.value)
		assertEquals("NOT_OBSERVED", reference.consumption.reasonCode?.value)
		assertNull(reference.consumption.value)
	}

	@Test
	fun `collision fixtures preserve both case distinct retained owners in generated carriers`() {
		val manifest = parser.parseManifest(fixture("collision/manifest.json"))
		val identities = parser.parseIdentityReservations(fixture("collision/identity-reservations.json"))
		val aliases = parser.parseAliasOwnership(fixture("collision/alias-ownership.json"))
		val expected = listOf("Synthetic-Legacy-Owner", "synthetic-legacy-owner")

		assertEquals("synthetic-catalogue-v1", manifest.catalogueRevision)
		assertEquals(expected, identities.identities.map { it.legacyUid })
		assertEquals(expected, aliases.aliasOwnerships.single().owners.map { it.legacyUid })
		assertEquals(true, aliases.aliasOwnerships.single().collision.value)
	}

	@Test
	fun `opaque identifiers are not trimmed case folded normalized or required to be UUIDs`() {
		for (uid in listOf("  Opaque-Owner  ", "opaque-owner", "e\u0301-owner", "not-a-UUID/owner")) {
			val bytes = changed("reserved/identity-reservations.json") {
				objectAt(it, "/identities/0").put("legacyUid", uid)
			}
			assertEquals(uid, parser.parseIdentityReservations(bytes).identities.single().legacyUid)
		}
	}

	@Test
	fun `valid raw and escaped astral scalars survive carrier conversion exactly`() {
		val uid = "owner-\uD83D\uDE00-e\u0301"
		val bytes = changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0").put("legacyUid", uid)
		}
		assertEquals(uid, parser.parseIdentityReservations(bytes).identities.single().legacyUid)
		assertEquals("\uD83D\uDE00", parser.parseManifest(revisionLiteral("\"\\uD83D\\uDE00\"")).catalogueRevision)
	}

	@Test
	fun `string limits count Unicode scalars and admit the exact UTF8 boundary`() {
		val uid = "\uD83D\uDE00".repeat(4_096)
		val boundary = changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0").put("legacyUid", uid)
		}
		assertEquals(16_384, uid.toByteArray(Charsets.UTF_8).size)
		assertEquals(uid, parser.parseIdentityReservations(boundary).identities.single().legacyUid)
		for (tooLong in listOf("a".repeat(4_097), "\uD83D\uDE00".repeat(4_097))) {
			rejected(changed("reserved/identity-reservations.json") {
				objectAt(it, "/identities/0").put("legacyUid", tooLong)
			}, parser::parseIdentityReservations)
		}
	}

	@Test
	fun `only ordinary JSON whitespace may surround a valid document`() {
		val bytes = " \t\r\n".toByteArray() + fixture("reserved/manifest.json") + "\n\r\t ".toByteArray()
		assertEquals("synthetic-catalogue-v1", parser.parseManifest(bytes).catalogueRevision)
		for (space in listOf("\u000B", "\u000C", "\u00A0")) {
			rejected(space.toByteArray(Charsets.UTF_8) + fixture("reserved/manifest.json"))
		}
	}

	@Test
	fun `document kinds are fixed and proof references cannot become directory records`() {
		val documents = documents()
		for (target in documents) {
			for (source in documents.filter { it.fixture != target.fixture }) {
				rejected(fixture(source.fixture), target.read)
			}
		}
		for (role in listOf("PROOF_REFERENCES", "READY")) {
			rejected(changed("reserved/manifest.json") { objectAt(it, "/files/0").put("role", role) })
		}
	}

	@Test
	fun `malformed UTF8 inside an otherwise valid string is never replaced or ignored`() {
		val parts = String(revisionLiteral("\"UTF8_SLOT\""), Charsets.UTF_8).split("UTF8_SLOT")
		assertEquals(2, parts.size)
		val malformed = listOf(
			byteArrayOf(0xC3.toByte(), 0x28),
			byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
			byteArrayOf(0x80.toByte()),
			byteArrayOf(0xC0.toByte(), 0x80.toByte()),
			byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x98.toByte()),
		)
		for (invalid in malformed) {
			rejected(parts[0].toByteArray() + invalid + parts[1].toByteArray())
		}
	}

	@Test
	fun `decoded unpaired high low reversed and interrupted surrogates are rejected`() {
		for (literal in listOf(
			"\"\\uD800\"", "\"\\uDC00\"", "\"\\uD800x\"", "\"\\uDC00\\uD800\"",
			"\"\\uD800\\u0041\"", "\"\\uD800\\uD800\"", "\"\\uDE00\\uDE00\"",
		)) {
			rejected(revisionLiteral(literal))
		}
	}

	@Test
	fun `invalid escapes and unescaped control characters cannot enter strings`() {
		for (literal in listOf(
			"\"\\x41\"", "\"\\u12\"", "\"\\uZZZZ\"", "\"\\u１２３４\"",
			"\"line\nbreak\"", "\"raw\ttab\"", "\"raw\u0001control\"",
		)) {
			rejected(revisionLiteral(literal))
		}
	}

	@Test
	fun `duplicate ordinary and escaped object keys are rejected before conversion`() {
		val source = String(fixture("reserved/manifest.json"), Charsets.UTF_8)
		for (secondKey in listOf("catalogueRevision", "catalogue\\u0052evision")) {
			val duplicate = source.replaceFirst(
				"\"catalogueRevision\":",
				"\"catalogueRevision\":\"synthetic-catalogue-v1\",\"$secondKey\":",
			)
			rejected(duplicate.toByteArray(Charsets.UTF_8))
		}
		val nested = source.replaceFirst("\"scopeRef\":", "\"scopeRef\":{},\"scope\\u0052ef\":")
		rejected(nested.toByteArray(Charsets.UTF_8))
	}

	@Test
	fun `trailing documents tokens and comments are rejected rather than partially parsed`() {
		val valid = fixture("reserved/manifest.json")
		for (suffix in listOf("{}", "true", "0", "// comment", "/* comment */")) {
			rejected(valid + suffix.toByteArray())
		}
		rejected("/* comment */".toByteArray() + valid)
		val inside = String(valid, Charsets.UTF_8).replaceFirst("{", "{/* comment */")
		rejected(inside.toByteArray())
	}

	@Test
	fun `empty input null arrays and scalar roots are denied by every fixed root method`() {
		for (document in documents()) {
			for (input in listOf("", " \n\t", "null", "[]", "true", "1", "\"manifest\"")) {
				rejected(input.toByteArray(), document.read)
			}
		}
	}

	@Test
	fun `explicit nulls in headers evidence objects values and array items are rejected`() {
		for (field in listOf("format", "schemaVersion", "handlingLabel", "catalogueRevision", "source", "files")) {
			rejected(changed("reserved/manifest.json") { it.putNull(field) })
		}
		rejected(changed("reserved/manifest.json") { objectAt(it, "/source").putNull("scopeRef") })
		rejected(changed("reserved/manifest.json") { objectAt(it, "/aliasPolicy/version").putNull("value") })
		rejected(changed("reserved/manifest.json") { arrayAt(it, "/files").set(0, json.readTree("null")) })
	}

	@Test
	fun `deep object and array inputs fail closed without accepting a prefix`() {
		for (depth in listOf(33, 1_024)) {
			rejected(("[".repeat(depth) + "0" + "]".repeat(depth)).toByteArray())
			rejected(("{\"nested\":".repeat(depth) + "0" + "}".repeat(depth)).toByteArray())
		}
	}

	@Test
	fun `file byte limit admits an exactly bounded document and rejects one extra whitespace byte`() {
		val valid = fixture("reserved/manifest.json")
		val boundary = ByteArray(8_388_608) { 0x20 }
		valid.copyInto(boundary)
		assertEquals("synthetic-catalogue-v1", parser.parseManifest(boundary).catalogueRevision)
		rejected(boundary + byteArrayOf(0x20))
	}

	@Test
	fun `closed objects reject unknown credential and authority looking fields`() {
		for (document in documents()) {
			for (field in listOf("unknown", "password", "READY", "allowSignup")) {
				rejected(changed(document.fixture) { it.put(field, "synthetic-not-authority") }, document.read)
			}
		}
		rejected(changed("reserved/manifest.json") { objectAt(it, "/source").put("password", "synthetic-only") })
		rejected(changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0/providers/value/0").put("credential", "synthetic-only")
		}, parser::parseIdentityReservations)
		rejected(changed("proof-references.json") {
			objectAt(it, "/proofReferences/0").put("valid", true)
		}, parser::parseProofReferences)
	}

	@Test
	fun `unsupported versions labels and enum spellings fail closed`() {
		for (document in documents()) {
			for (version in listOf("0", "2", "01", "1 ")) {
				rejected(changed(document.fixture) { it.put("schemaVersion", version) }, document.read)
			}
			rejected(changed(document.fixture) { it.put("handlingLabel", "READY") }, document.read)
		}
		for (status in listOf("known", "READY", "")) {
			rejected(changed("reserved/manifest.json") { objectAt(it, "/aliasPolicy/version").put("status", status) })
		}
		rejected(changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0/migration").put("value", "READY")
		}, parser::parseIdentityReservations)
	}

	@Test
	fun `scalar values are not coerced into header text evidence booleans or counts`() {
		for (document in documents()) {
			rejected(changed(document.fixture) { it.put("schemaVersion", 1) }, document.read)
			rejected(changed(document.fixture) { it.put("catalogueRevision", true) }, document.read)
		}
		rejected(changed("reserved/manifest.json") { objectAt(it, "/aliasPolicy/version").put("value", 1) })
		rejected(changed("reserved/manifest.json") { objectAt(it, "/coverage/readIdentityCount").put("value", "1") })
		for (value in listOf("false", "0", "true")) {
			rejected(changed("reserved/identity-reservations.json") {
				objectAt(it, "/identities/0/deleted").put("value", value)
			}, parser::parseIdentityReservations)
		}
		rejected(changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0/deleted").put("value", 0)
		}, parser::parseIdentityReservations)
	}

	@Test
	fun `integer fields reject fractional and exponent tokens even when mathematically integral`() {
		for (token in listOf("1.0", "1.5", "1e0", "1E+0", "0e0", "-0.0")) {
			rejected(byteLengthToken(token))
		}
	}

	@Test
	fun `integer lexical overflow signs and leading zeros are not accepted or rounded`() {
		for (token in listOf(
			"9223372036854775808", "-9223372036854775809", "9".repeat(100),
			"+1", "01", "-01", "\"1\"", "true", "null",
		)) {
			rejected(byteLengthToken(token))
		}
	}

	@Test
	fun `nonnegative integer bounds are preserved as exact long carrier values`() {
		for (value in listOf(0L, 9_007_199_254_740_991L)) {
			val bytes = changed("reserved/manifest.json") {
				objectAt(it, "/files/0").put("byteLength", value)
				objectAt(it, "/coverage/readIdentityCount").put("value", value)
			}
			val carrier = parser.parseManifest(bytes)
			assertEquals(value, carrier.files.first().byteLength)
			assertEquals(value, carrier.coverage.readIdentityCount.value)
		}
		// Parsing counts does not establish that detached files or coverage agree with them.
		for (value in listOf(-1L, 9_007_199_254_740_992L, Long.MAX_VALUE)) {
			rejected(byteLengthToken(value.toString()))
			rejected(changed("reserved/manifest.json") {
				objectAt(it, "/coverage/readIdentityCount").put("value", value)
			})
		}
	}

	@Test
	fun `all required document headers and root collections must be present`() {
		for (document in documents()) {
			for (field in listOf("format", "schemaVersion", "handlingLabel", "catalogueRevision", document.collection)) {
				rejected(changed(document.fixture) { it.remove(field) }, document.read)
			}
		}
		for (field in listOf("createdAt", "source", "custody", "aliasPolicy", "writerCoverage", "coverage")) {
			rejected(changed("reserved/manifest.json") { it.remove(field) })
		}
	}

	@Test
	fun `required fields within records references and provenance cannot be omitted`() {
		for (field in listOf(
			"legacyUid", "recordRevision", "provenance", "providers", "aliases", "emailVerified",
			"disabled", "deleted", "tombstoned", "recoveryChannels", "migration", "cohorts",
		)) {
			rejected(changed("reserved/identity-reservations.json") {
				objectAt(it, "/identities/0").remove(field)
			}, parser::parseIdentityReservations)
		}
		for (field in listOf(
			"referenceId", "legacyUid", "kind", "operation", "target", "catalogueRevision", "aliasPolicyVersion",
			"statusRevision", "consumption", "issuedAt", "expiresAt", "idempotencyRef", "provenance",
		)) {
			rejected(changed("proof-references.json") {
				objectAt(it, "/proofReferences/0").remove(field)
			}, parser::parseProofReferences)
		}
		for (field in listOf("evidenceRef", "recordedAt", "method")) {
			rejected(changed("reserved/manifest.json") {
				objectAt(it, "/aliasPolicy/version/provenance/0").remove(field)
			})
		}
		for (case in evidenceCases()) {
			for (field in listOf("status", "provenance")) {
				rejected(changed(case.document.fixture) { objectAt(it, case.pointer).remove(field) }, case.document.read)
			}
		}
	}

	@Test
	fun `object array and element types must match without singleton wrapping`() {
		rejected(changed("reserved/manifest.json") { it.set("source", json.createArrayNode()) })
		rejected(changed("reserved/manifest.json") { it.set("files", objectAt(it, "/files/0")) })
		rejected(changed("reserved/manifest.json") { arrayAt(it, "/files").set(0, json.readTree("\"file\"")) })
		rejected(changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0/providers").set("value", objectAt(it, "/identities/0/providers/value/0"))
		}, parser::parseIdentityReservations)
		rejected(changed("reserved/alias-ownership.json") {
			objectAt(it, "/aliasOwnerships/0/owners/0").put("claimRefs", "synthetic-email-claim")
		}, parser::parseAliasOwnership)
	}

	@Test
	fun `nonempty string minima and field specific maxima are enforced`() {
		for (revision in listOf("", "r".repeat(1_025))) {
			rejected(changed("reserved/manifest.json") { it.put("catalogueRevision", revision) })
		}
		val boundary = "r".repeat(1_024)
		assertEquals(boundary, parser.parseManifest(changed("reserved/manifest.json") {
			it.put("catalogueRevision", boundary)
		}).catalogueRevision)
		rejected(changed("reserved/identity-reservations.json") {
			objectAt(it, "/identities/0").put("legacyUid", "")
		}, parser::parseIdentityReservations)
		rejected(changed("reserved/manifest.json") {
			objectAt(it, "/aliasPolicy/version/provenance/0").put("evidenceRef", "r".repeat(1_025))
		})
	}

	@Test
	fun `manifest hashes and relative path spellings must match their closed lexical formats`() {
		for (hash in listOf("A".repeat(64), "a".repeat(63), "g".repeat(64))) {
			rejected(changed("reserved/manifest.json") { objectAt(it, "/files/0").put("sha256", hash) })
		}
		for (path in listOf("/absolute.json", "C:/file.json", "directory\\file.json", "has space.json", "")) {
			rejected(changed("reserved/manifest.json") { objectAt(it, "/files/0").put("relativePath", path) })
		}
	}

	@Test
	fun `manifest file and provenance arrays enforce minimum and maximum lengths`() {
		for (size in listOf(1, 129)) {
			rejected(changed("reserved/manifest.json") { resize(arrayAt(it, "/files"), size) })
		}
		for (size in listOf(0, 17)) {
			rejected(changed("reserved/manifest.json") { resize(arrayAt(it, "/aliasPolicy/version/provenance"), size) })
		}
		val boundary = parser.parseManifest(changed("reserved/manifest.json") {
			resize(arrayAt(it, "/aliasPolicy/version/provenance"), 16)
		})
		assertEquals(16, boundary.aliasPolicy.version.provenance.size)
	}

	@Test
	fun `fixed cohort and entity state array cardinalities cannot shrink or grow`() {
		for ((pointer, sizes) in listOf(
			"/coverage/cohortCounts" to listOf(8, 10),
			"/coverage/entityStateCounts" to listOf(6, 8),
		)) {
			for (size in sizes) rejected(changed("reserved/manifest.json") { resize(arrayAt(it, pointer), size) })
		}
		for (size in listOf(8, 10)) {
			rejected(changed("reserved/identity-reservations.json") { resize(arrayAt(it, "/identities/0/cohorts"), size) },
				parser::parseIdentityReservations)
		}
	}

	@Test
	fun `bounded record collections admit five thousand shapes but not five thousand and one`() {
		val boundary = changed("reserved/alias-ownership.json") { resize(arrayAt(it, "/aliasOwnerships"), 5_000) }
		assertTrue(boundary.size < 8_388_608, "The array control must not depend on the file byte limit")
		assertEquals(5_000, parser.parseAliasOwnership(boundary).aliasOwnerships.size)
		val oversized = changed("reserved/alias-ownership.json") { resize(arrayAt(it, "/aliasOwnerships"), 5_001) }
		assertTrue(oversized.size < 8_388_608, "The array control must not depend on the file byte limit")
		rejected(oversized, parser::parseAliasOwnership)
		// Shape acceptance is not semantic acceptance of repeated ownership groups.
	}

	@Test
	fun `evidence collection bounds apply before generated collection conversion`() {
		rejected(changed("reserved/alias-ownership.json") {
			arrayAt(it, "/aliasOwnerships/0/owners").removeAll()
		}, parser::parseAliasOwnership)
		for (pointer in listOf("/identities/0/providers/value", "/identities/0/aliases/value")) {
			rejected(changed("reserved/identity-reservations.json") { resize(arrayAt(it, pointer), 129) },
				parser::parseIdentityReservations)
		}
		for (size in listOf(0, 129)) {
			rejected(changed("reserved/alias-ownership.json") {
				val refs = arrayAt(it, "/aliasOwnerships/0/owners/0/claimRefs")
				refs.removeAll()
				repeat(size) { index -> refs.add("synthetic-claim-$index") }
			}, parser::parseAliasOwnership)
		}
	}

	@Test
	fun `unique claim references are checked before the generated Set can discard duplicates`() {
		for (raw in listOf(
			"[\"synthetic-email-claim\",\"synthetic-email-claim\"]",
			"[\"synthetic-email-claim\",\"synthetic-email-\\u0063laim\"]",
		)) {
			rejected(claimRefsLiteral(raw), parser::parseAliasOwnership)
		}
		val distinct = parser.parseAliasOwnership(claimRefsLiteral("[\"claim-A\",\"claim-a\"]"))
		assertEquals(setOf("claim-A", "claim-a"), distinct.aliasOwnerships.single().owners.single().claimRefs)
	}

	@Test
	fun `every KNOWN evidence kind requires an explicit value including generated default arrays`() {
		for (case in evidenceCases()) {
			rejected(changed(case.document.fixture) {
				objectAt(it, case.pointer).apply {
					put("status", "KNOWN")
					remove("reasonCode")
					remove("value")
				}
			}, case.document.read, "Missing KNOWN value at ${case.pointer}")
		}
	}

	@Test
	fun `every evidence kind rejects an explicit null value rather than treating it as absent`() {
		for (case in evidenceCases()) {
			rejected(changed(case.document.fixture) {
				objectAt(it, case.pointer).putNull("value")
			}, case.document.read)
		}
	}

	@Test
	fun `KNOWN evidence cannot carry a reason and nonKNOWN evidence must carry one`() {
		rejected(changed("reserved/manifest.json") {
			objectAt(it, "/aliasPolicy/version").put("reasonCode", "NOT_OBSERVED")
		})
		for (case in evidenceCases()) {
			rejected(changed(case.document.fixture) {
				objectAt(it, case.pointer).apply {
					put("status", "UNKNOWN")
					remove("value")
					remove("reasonCode")
				}
			}, case.document.read)
		}
	}

	@Test
	fun `UNKNOWN evidence with a present false zero or empty collection is rejected`() {
		val bool = changed("reserved/alias-ownership.json") {
			objectAt(it, "/aliasOwnerships/0/collision").put("status", "UNKNOWN").put("reasonCode", "NOT_OBSERVED")
		}
		rejected(bool, parser::parseAliasOwnership)
		rejected(changed("reserved/manifest.json") {
			objectAt(it, "/coverage/skippedIdentityCount").put("status", "UNKNOWN").put("reasonCode", "NOT_OBSERVED")
		})
		for (field in listOf("providers", "aliases", "recoveryChannels")) {
			rejected(changed("reserved/identity-reservations.json") {
				objectAt(it, "/identities/0/$field").apply {
					put("status", "UNKNOWN")
					put("reasonCode", "NOT_OBSERVED")
					set("value", json.createArrayNode())
				}
			}, parser::parseIdentityReservations)
		}
	}

	@Test
	fun `absent UNKNOWN arrays retain their status and reason without inferring an empty observation`() {
		val bytes = changed("reserved/identity-reservations.json") {
			for (field in listOf("providers", "aliases", "recoveryChannels")) {
				objectAt(it, "/identities/0/$field").apply {
					put("status", "UNKNOWN")
					put("reasonCode", "NOT_OBSERVED")
					remove("value")
				}
			}
		}
		val identity = parser.parseIdentityReservations(bytes).identities.single()
		assertEquals("UNKNOWN", identity.providers.status.value)
		assertEquals("NOT_OBSERVED", identity.providers.reasonCode?.value)
		assertEquals("UNKNOWN", identity.aliases.status.value)
		assertEquals("NOT_OBSERVED", identity.aliases.reasonCode?.value)
		assertEquals("UNKNOWN", identity.recoveryChannels.status.value)
		assertEquals("NOT_OBSERVED", identity.recoveryChannels.reasonCode?.value)
		// Generated default collections do not recover original JSON presence or establish absence.
	}

	@Test
	fun `NOT_APPLICABLE declarations require the policy reason and POLICY_RULE provenance`() {
		val valid = changed("reserved/alias-ownership.json") {
			objectAt(it, "/aliasOwnerships/0/collision").apply {
				put("status", "NOT_APPLICABLE")
				put("reasonCode", "NOT_APPLICABLE_BY_POLICY")
				remove("value")
			}
			objectAt(it, "/aliasOwnerships/0/collision/provenance/0").put("method", "POLICY_RULE")
		}
		val evidence = parser.parseAliasOwnership(valid).aliasOwnerships.single().collision
		assertEquals("NOT_APPLICABLE", evidence.status.value)
		assertEquals("NOT_APPLICABLE_BY_POLICY", evidence.reasonCode?.value)
		assertEquals("POLICY_RULE", evidence.provenance.single().method.value)
		assertNull(evidence.value)
		// These are parsed declarations, not an approved policy or trusted evidence source.
		for (reason in listOf("NOT_OBSERVED", "SOURCE_UNAVAILABLE")) {
			rejected(altered(valid) { objectAt(it, "/aliasOwnerships/0/collision").put("reasonCode", reason) },
				parser::parseAliasOwnership)
		}
		rejected(altered(valid) {
			objectAt(it, "/aliasOwnerships/0/collision/provenance/0").put("method", "SYNTHETIC_FIXTURE")
		}, parser::parseAliasOwnership)
	}

	@Test
	fun `policy not applicable reason cannot be reused by UNKNOWN or UNAVAILABLE evidence`() {
		for (status in listOf("UNKNOWN", "UNAVAILABLE")) {
			rejected(changed("reserved/alias-ownership.json") {
				objectAt(it, "/aliasOwnerships/0/collision").apply {
					put("status", status)
					put("reasonCode", "NOT_APPLICABLE_BY_POLICY")
					remove("value")
				}
				objectAt(it, "/aliasOwnerships/0/collision/provenance/0").put("method", "POLICY_RULE")
			}, parser::parseAliasOwnership)
		}
	}

	@Test
	fun `valid leap dates and nanosecond UTC timestamp spellings are preserved`() {
		for (timestamp in listOf("2024-02-29T23:59:59Z", "2024-02-29T23:59:59.123456789Z")) {
			val bytes = changed("reserved/manifest.json") {
				it.put("createdAt", timestamp)
				objectAt(it, "/source/observationStartedAt").put("value", timestamp)
				objectAt(it, "/aliasPolicy/version/provenance/0").put("recordedAt", timestamp)
			}
			val manifest = parser.parseManifest(bytes)
			assertEquals(timestamp, manifest.createdAt)
			assertEquals(timestamp, manifest.source.observationStartedAt.value)
			assertEquals(timestamp, manifest.aliasPolicy.version.provenance.single().recordedAt)
		}
	}

	@Test
	fun `impossible calendar dates and times fail even when the timestamp pattern matches`() {
		for (timestamp in listOf(
			"2026-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2026-13-01T00:00:00Z",
			"2026-01-00T00:00:00Z", "2026-01-01T24:00:00Z", "2026-01-01T00:00:60Z",
		)) {
			rejected(changed("reserved/manifest.json") { it.put("createdAt", timestamp) })
			rejected(changed("reserved/manifest.json") {
				objectAt(it, "/source/observationStartedAt").put("value", timestamp)
			})
			rejected(changed("reserved/manifest.json") {
				objectAt(it, "/aliasPolicy/version/provenance/0").put("recordedAt", timestamp)
			})
		}
	}

	@Test
	fun `timestamps require exact UTC Z syntax rather than offsets or permissive date parsing`() {
		for (timestamp in listOf(
			"2026-01-01T00:00:00+00:00", "2026-01-01T08:00:00+08:00", "2026-01-01T00:00:00",
			"2026-01-01t00:00:00z", "2026-1-1T00:00:00Z", "2026-01-01T00:00:00.1234567890Z",
		)) {
			rejected(changed("reserved/manifest.json") { it.put("createdAt", timestamp) })
		}
	}

	@Test
	fun `known proof-reference expiry before issuance is rejected without granting proof authority`() {
		val ordered = changed("proof-references.json") { document ->
			for ((field, timestamp) in listOf(
				"issuedAt" to "2026-01-01T00:00:00Z",
				"expiresAt" to "2026-01-01T01:00:00Z",
			)) {
				val evidence = objectAt(document, "/proofReferences/0/" + field)
				evidence.put("status", "KNOWN")
				evidence.put("value", timestamp)
				evidence.remove("reasonCode")
			}
		}
		val reference = parser.parseProofReferences(ordered).proofReferences.single()
		assertEquals("2026-01-01T00:00:00Z", reference.issuedAt.value)
		assertEquals("2026-01-01T01:00:00Z", reference.expiresAt.value)
		assertEquals("UNKNOWN", reference.consumption.status.value)
		assertNull(reference.consumption.value)

		val reversed = altered(ordered) { document ->
			objectAt(document, "/proofReferences/0/issuedAt").put("value", "2026-01-01T01:00:00Z")
			objectAt(document, "/proofReferences/0/expiresAt").put("value", "2026-01-01T00:00:00Z")
		}
		rejected(reversed, parser::parseProofReferences, "Known expiry before issuance")
	}

	private val parser = StrictCatalogueDocuments()
	private val json = JsonMapper.builder().build()

	private data class DocumentCase(val fixture: String, val collection: String, val read: (ByteArray) -> Any)
	private data class EvidenceCase(val document: DocumentCase, val pointer: String)

	private fun documents(): List<DocumentCase> = listOf(
		DocumentCase("reserved/manifest.json", "files", parser::parseManifest),
		DocumentCase("reserved/identity-reservations.json", "identities", parser::parseIdentityReservations),
		DocumentCase("reserved/alias-ownership.json", "aliasOwnerships", parser::parseAliasOwnership),
		DocumentCase("proof-references.json", "proofReferences", parser::parseProofReferences),
	)

	private fun evidenceCases(): List<EvidenceCase> {
		val documents = documents()
		return listOf(
			EvidenceCase(documents[0], "/aliasPolicy/version"),
			EvidenceCase(documents[0], "/source/observationStartedAt"),
			EvidenceCase(documents[0], "/coverage/readIdentityCount"),
			EvidenceCase(documents[2], "/aliasOwnerships/0/collision"),
			EvidenceCase(documents[1], "/identities/0/providers"),
			EvidenceCase(documents[1], "/identities/0/aliases"),
			EvidenceCase(documents[1], "/identities/0/recoveryChannels"),
			EvidenceCase(documents[1], "/identities/0/migration"),
			EvidenceCase(documents[3], "/proofReferences/0/consumption"),
		)
	}

	private fun fixture(name: String): ByteArray = requireNotNull(
		javaClass.getResourceAsStream("/identity-catalogue/$name"),
	) { "Required synthetic catalogue fixture is missing" }.use { it.readAllBytes() }

	private fun changed(name: String, change: (ObjectNode) -> Unit): ByteArray = altered(fixture(name), change)

	private fun altered(bytes: ByteArray, change: (ObjectNode) -> Unit): ByteArray {
		val document = json.readTree(bytes) as ObjectNode
		change(document)
		return json.writeValueAsBytes(document)
	}

	private fun objectAt(document: JsonNode, pointer: String): ObjectNode = document.at(pointer) as ObjectNode
	private fun arrayAt(document: JsonNode, pointer: String): ArrayNode = document.at(pointer) as ArrayNode

	private fun resize(array: ArrayNode, size: Int) {
		val item = requireNotNull(array.get(0))
		array.removeAll()
		repeat(size) { array.add(item) }
	}

	private fun revisionLiteral(literal: String): ByteArray = String(fixture("reserved/manifest.json"), Charsets.UTF_8)
		.replaceFirst("\"synthetic-catalogue-v1\"", literal).toByteArray(Charsets.UTF_8)

	private fun byteLengthToken(token: String): ByteArray {
		val source = String(fixture("reserved/manifest.json"), Charsets.UTF_8)
		val match = requireNotNull(Regex("\"byteLength\"\\s*:\\s*[0-9]+").find(source))
		return source.replaceRange(match.range, "\"byteLength\":$token").toByteArray(Charsets.UTF_8)
	}

	private fun claimRefsLiteral(literal: String): ByteArray {
		val source = String(fixture("reserved/alias-ownership.json"), Charsets.UTF_8)
		val match = requireNotNull(Regex("\"claimRefs\"\\s*:\\s*\\[[^]]*]").find(source))
		return source.replaceRange(match.range, "\"claimRefs\":$literal").toByteArray(Charsets.UTF_8)
	}

	private fun rejected(bytes: ByteArray, read: (ByteArray) -> Any = parser::parseManifest, label: String = "Rejected synthetic input") {
		val exception = assertFailsWith<CatalogueFormatException>(label) { read(bytes) }
		assertEquals("Catalogue format rejected", exception.message)
		assertNull(exception.cause)
	}
}
