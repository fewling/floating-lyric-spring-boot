package com.floating.lyrics.identity.catalogue

import com.floating.lyrics.identity.catalogue.generated.AliasOwnership
import com.floating.lyrics.identity.catalogue.generated.AliasSetEvidence
import com.floating.lyrics.identity.catalogue.generated.BooleanEvidence
import com.floating.lyrics.identity.catalogue.generated.CatalogueManifest
import com.floating.lyrics.identity.catalogue.generated.CountEvidence
import com.floating.lyrics.identity.catalogue.generated.EvidenceProvenance
import com.floating.lyrics.identity.catalogue.generated.IdentityReservation
import com.floating.lyrics.identity.catalogue.generated.MigrationEvidence
import com.floating.lyrics.identity.catalogue.generated.ProviderSetEvidence
import com.floating.lyrics.identity.catalogue.generated.RecoveryChannelSetEvidence
import com.floating.lyrics.identity.catalogue.generated.TextEvidence
import com.floating.lyrics.identity.catalogue.generated.TimestampEvidence
import com.floating.lyrics.identity.protection.LegacyUid
import java.io.File
import java.io.InterruptedIOException
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import java.util.HexFormat

enum class CatalogueDirectoryRejection {
	INPUT_REJECTED,
	FORMAT_REJECTED,
	DIRECTORY_INVALID,
	VALIDATION_NOT_ESTABLISHED,
}

enum class CatalogueDirectoryBlocker {
	OWNERSHIP_COLLISION,
	UNKNOWN_EVIDENCE,
	PASSWORD_PROOF_REQUIRED,
	DISABLED_IDENTITY,
	DELETED_IDENTITY,
	UNVERIFIED_CONTACT,
	ANONYMOUS_LOCAL_ONLY,
	PROVIDER_PROOF_REQUIRED,
	RECOVERY_OWNERSHIP_RECONCILIATION,
}

enum class CataloguePreviewPurpose {
	PREVIEW_ONLY_NO_AUTHORITY,
}

enum class CatalogueEvidenceState {
	KNOWN,
	UNKNOWN,
	UNAVAILABLE,
	NOT_APPLICABLE,
}

/** A declared value observation, never a verified source or an authorization grant. */
class CatalogueDeclaredText internal constructor(
	val state: CatalogueEvidenceState,
	val value: String?,
)

/** Immutable private input preview, never an owner selection or permission. */
class CatalogueAliasPreview internal constructor(
	val canonicalAlias: String,
	val aliasPolicyVersion: String,
	retainedOwners: Set<LegacyUid>,
	val collision: Boolean,
) {
	val retainedOwners: Set<LegacyUid> = Collections.unmodifiableSet(LinkedHashSet(retainedOwners))
}

/** DECLARED metadata and immutable views only. No READY, grant or adapter is created. */
class CatalogueDirectoryPreview internal constructor(
	val declaredCatalogueRevision: String,
	val declaredSourceRevision: CatalogueDeclaredText,
	val identityCount: Long,
	aliases: List<CatalogueAliasPreview>,
	blockers: Set<CatalogueDirectoryBlocker>,
) {
	val purpose: CataloguePreviewPurpose = CataloguePreviewPurpose.PREVIEW_ONLY_NO_AUTHORITY
	val aliases: List<CatalogueAliasPreview> = Collections.unmodifiableList(ArrayList(aliases))
	val blockers: Set<CatalogueDirectoryBlocker> = Collections.unmodifiableSet(LinkedHashSet(blockers))
}

sealed interface CatalogueDirectoryDryRunResult {
	data class Rejected(val code: CatalogueDirectoryRejection) : CatalogueDirectoryDryRunResult

	class Preview internal constructor(val directory: CatalogueDirectoryPreview) : CatalogueDirectoryDryRunResult
}

/**
 * Read-only logical directory inspection. The absolute manifest's parent is the
 * only input root. Source declarations, actor references and handling labels are
 * untrusted metadata; even a consistent preview establishes no current authority.
 */
class CatalogueDirectoryDryRun(
	private val documents: StrictCatalogueDocuments = StrictCatalogueDocuments(),
) {
	fun inspect(manifestPath: Path): CatalogueDirectoryDryRunResult {
		if (!manifestPath.isAbsolute || manifestPath.normalize() != manifestPath) {
			return CatalogueDirectoryDryRunResult.Rejected(CatalogueDirectoryRejection.INPUT_REJECTED)
		}
		return try {
			CatalogueDirectoryDryRunResult.Preview(inspectDirectory(manifestPath))
		} catch (_: ClosedByInterruptException) {
			Thread.currentThread().interrupt()
			CatalogueDirectoryDryRunResult.Rejected(CatalogueDirectoryRejection.INPUT_REJECTED)
		} catch (_: InterruptedIOException) {
			Thread.currentThread().interrupt()
			CatalogueDirectoryDryRunResult.Rejected(CatalogueDirectoryRejection.INPUT_REJECTED)
		} catch (_: CatalogueFormatException) {
			CatalogueDirectoryDryRunResult.Rejected(CatalogueDirectoryRejection.FORMAT_REJECTED)
		} catch (_: Exception) {
			// No input/path/identifier/cause is logged; VM-fatal Errors are not masked.
			CatalogueDirectoryDryRunResult.Rejected(CatalogueDirectoryRejection.DIRECTORY_INVALID)
		}
	}

	private fun inspectDirectory(manifestPath: Path): CatalogueDirectoryPreview {
		val root = manifestPath.parent ?: invalid()
		checkPath(root, directory = true)
		val manifest = documents.parseManifest(readBounded(manifestPath))
		val revision = nonblank(manifest.catalogueRevision)
		val handling = manifest.handlingLabel.value
		header(manifest.format.value, manifest.schemaVersion.value, handling, revision,
			"IDENTITY_CATALOGUE_MANIFEST", handling, revision)
		val context = Inspection(instant(manifest.createdAt), handling)
		val sourceRevision = inspectManifestEvidence(manifest, context)
		val paths = linkedMapOf<Path, com.floating.lyrics.identity.catalogue.generated.ManifestFile>()
		var declaredBytes = 0L
		for (entry in manifest.files) {
			val path = detachedPath(root, entry.relativePath)
			valid(path != manifestPath && paths.put(path, entry) == null)
			valid(entry.byteLength in 0L..MAX_FILE_BYTES.toLong())
			valid(entry.recordCount in 0L..MAX_RECORDS.toLong())
			declaredBytes = Math.addExact(declaredBytes, entry.byteLength)
			valid(declaredBytes <= MAX_DETACHED_BYTES)
		}
		valid(paths.isNotEmpty() && paths.size <= MAX_FILES)
		valid(paths.values.map { it.role.value }.toSet() == setOf("IDENTITY_RESERVATIONS", "ALIAS_OWNERSHIP"))
		checkDeclaredTree(root, manifestPath, paths.keys)
		val identities = mutableListOf<IdentityReservation>()
		val aliases = mutableListOf<AliasOwnership>()
		var actualBytes = 0L
		for ((path, entry) in paths) {
			val bytes = readBounded(path)
			actualBytes = Math.addExact(actualBytes, bytes.size.toLong())
			valid(actualBytes <= MAX_DETACHED_BYTES && bytes.size.toLong() == entry.byteLength)
			valid(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == entry.sha256)
			when (entry.role.value) {
				"IDENTITY_RESERVATIONS" -> {
					val file = documents.parseIdentityReservations(bytes)
					header(file.format.value, file.schemaVersion.value, file.handlingLabel.value, file.catalogueRevision,
						"IDENTITY_RESERVATION_FILE", handling, revision)
					valid(file.identities.size.toLong() == entry.recordCount)
					identities.addAll(file.identities)
				}
				"ALIAS_OWNERSHIP" -> {
					val file = documents.parseAliasOwnership(bytes)
					header(file.format.value, file.schemaVersion.value, file.handlingLabel.value, file.catalogueRevision,
						"ALIAS_OWNERSHIP_FILE", handling, revision)
					valid(file.aliasOwnerships.size.toLong() == entry.recordCount)
					aliases.addAll(file.aliasOwnerships)
				}
				else -> invalid() // Proof references are never a directory role.
			}
		}
		val facts = linkedMapOf<String, IdentityFacts>()
		val expectedAliases = linkedMapOf<AliasKey, MutableMap<String, MutableSet<String>>>()
		val providerOwners = mutableMapOf<ProviderKey, String>()
		for (identity in identities) {
			valid(!facts.containsKey(identity.legacyUid))
			facts[identity.legacyUid] = inspectIdentity(identity, context, expectedAliases, providerOwners)
		}
		val previews = inspectAliases(aliases, expectedAliases, facts, context)
		inspectCohortsAndCounts(manifest, facts, previews, context)
		return CatalogueDirectoryPreview(revision,
			CatalogueDeclaredText(sourceRevision.state, sourceRevision.value),
			identities.size.toLong(), previews, context.blockers)
	}

	private fun inspectManifestEvidence(manifest: CatalogueManifest, context: Inspection): Observation<String> {
		val source = manifest.source
		valid((manifest.handlingLabel.value == "SYNTHETIC_DRY_RUN") ==
			(source.system.value == "SYNTHETIC_FIXTURE"))
		context.reference(source.scopeRef)
		val revision = context.reference(source.sourceRevision)
		context.reference(source.sourceSchemaRef)
		val start = context.time(source.observationStartedAt)
		val end = context.time(source.observationEndedAt)
		context.requireKnown(start)
		context.requireKnown(end)
		if (start.value != null && end.value != null) {
			valid(!start.value.isAfter(end.value) && !end.value.isAfter(context.createdAt))
		}
		val custody = manifest.custody
		listOf(custody.accessDecisionRef, custody.custodianRef, custody.protectedOutputRef,
			custody.encryptionControlRef, custody.retentionDecisionRef, custody.actorRef).forEach(context::reference)
		val policy = manifest.aliasPolicy
		val version = context.reference(policy.version)
		context.policyVersion = version.value
		listOf(policy.ruleSourceRef, policy.issuerConfigurationRef, policy.reviewDecisionRef).forEach(context::reference)
		val writer = manifest.writerCoverage
		listOf(writer.writerEpoch, writer.snapshotWatermark, writer.fenceEvidenceRef).forEach(context::reference)
		val applied = context.reference(writer.appliedThroughWatermark)
		val required = context.reference(writer.requiredWatermark)
		if (applied.value != null && required.value != null) valid(applied.value == required.value)
		context.requireTrue(context.boolean(writer.writerInventoryComplete))
		context.requireTrue(context.boolean(writer.deltaReplayComplete))
		context.requireTrue(context.boolean(manifest.coverage.sourcePaginationComplete))
		context.requireTrue(context.boolean(manifest.coverage.ownershipHistoryComplete))
		return revision
	}

	private fun inspectIdentity(
		identity: IdentityReservation,
		context: Inspection,
		expectedAliases: MutableMap<AliasKey, MutableMap<String, MutableSet<String>>>,
		providerOwners: MutableMap<ProviderKey, String>,
	): IdentityFacts {
		val uid = exact(identity.legacyUid)
		nonblank(identity.recordRevision)
		context.provenance(identity.provenance)
		val providers = context.providers(identity.providers)
		context.requireKnown(providers)
		val providerIds = providers.value?.map { exact(it.providerId) }?.toSet()
		if (providers.value != null) {
			valid(providerIds?.size == providers.value.size)
			for (provider in providers.value) {
				context.provenance(provider.provenance)
				val subject = context.text(provider.subject)
				val issuer = context.text(provider.issuer)
				context.requireKnown(subject)
				context.requireKnown(issuer)
				if (subject.value != null && issuer.value != null) {
					val key = ProviderKey(provider.providerId, issuer.value, subject.value)
					val previous = providerOwners.putIfAbsent(key, uid)
					if (previous != null && previous != uid) context.blockers.add(CatalogueDirectoryBlocker.OWNERSHIP_COLLISION)
				}
			}
		}
		val email = context.boolean(identity.emailVerified)
		val disabled = context.boolean(identity.disabled)
		val deleted = context.boolean(identity.deleted)
		val tombstoned = context.boolean(identity.tombstoned)
		context.requireKnown(disabled)
		context.requireKnown(deleted)
		context.requireKnown(tombstoned)
		if (disabled.value == true) context.blockers.add(CatalogueDirectoryBlocker.DISABLED_IDENTITY)
		if (deleted.value == true || tombstoned.value == true) context.blockers.add(CatalogueDirectoryBlocker.DELETED_IDENTITY)
		val verification = mutableListOf(email)
		val rawAliases = context.aliases(identity.aliases)
		context.requireKnown(rawAliases)
		val claimRefs = mutableSetOf<String>()
		var completeCanonicalClaims = rawAliases.state == CatalogueEvidenceState.KNOWN
		for (claim in rawAliases.value.orEmpty()) {
			valid(claimRefs.add(exact(claim.claimRef)))
			exact(claim.rawValue)
			nonblank(claim.sourceField)
			context.provenance(claim.provenance)
			val provider = context.text(claim.providerId)
			if (provider.value != null && providerIds != null) valid(provider.value in providerIds)
			val claimVerified = context.boolean(claim.verified)
			verification.add(claimVerified)
			if (claim.kind.value == "EMAIL" || claim.kind.value == "PHONE") context.requireKnown(claimVerified)
			if (claim.kind.value == "EMAIL") context.requireKnown(email)
			val canonical = context.text(claim.canonicalValue)
			val policy = context.text(claim.canonicalPolicyVersion)
			if (canonical.value != null) {
				valid(policy.state == CatalogueEvidenceState.KNOWN)
				val policyValue = policy.value ?: invalid()
				if (context.policyVersion != null) valid(policy.value == context.policyVersion)
				val key = AliasKey(policyValue, canonical.value)
				expectedAliases.getOrPut(key) { linkedMapOf() }.getOrPut(uid) { linkedSetOf() }.add(claim.claimRef)
			} else {
				completeCanonicalClaims = false
				context.blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
			}
		}
		val recovery = inspectRecovery(identity.recoveryChannels, verification, context)
		val migration = context.migration(identity.migration)
		context.requireKnown(migration)
		if (migration.value == "BLOCKED") context.blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
		return IdentityFacts(identity, providerIds, completeCanonicalClaims, disabled, deleted, tombstoned,
			verification, recovery, migration.value ?: "UNKNOWN")
	}

	private fun inspectRecovery(
		evidence: RecoveryChannelSetEvidence,
		verification: MutableList<Observation<Boolean>>,
		context: Inspection,
	): Boolean? {
		val channels = context.recovery(evidence)
		context.requireKnown(channels)
		val values = channels.value ?: return null
		val refs = mutableSetOf<String>()
		var unknown = false
		var risk = false
		for (channel in values) {
			valid(refs.add(exact(channel.channelRef)))
			context.provenance(channel.provenance)
			val raw = context.text(channel.rawValue)
			val verified = context.boolean(channel.verified)
			context.requireKnown(verified)
			verification.add(verified)
			val verifiedAt = context.time(channel.verifiedAt)
			val current = context.boolean(channel.ownershipCurrent)
			val stale = context.boolean(channel.staleOrReassigned)
			val checkedAt = context.time(channel.lastOwnershipCheckAt)
			if (verifiedAt.value != null) valid(!verifiedAt.value.isAfter(context.createdAt))
			if (checkedAt.value != null) valid(!checkedAt.value.isAfter(context.createdAt))
			if (verifiedAt.value != null && checkedAt.value != null) valid(!verifiedAt.value.isAfter(checkedAt.value))
			if (verified.value == true) {
				context.requireKnown(raw)
				context.requireKnown(verifiedAt)
			}
			if (current.value == true) context.requireKnown(checkedAt)
			if (stale.value == true || current.value == false) risk = true
			if (stale.value == null || current.value == null) unknown = true
		}
		if (risk) {
			context.blockers.add(CatalogueDirectoryBlocker.RECOVERY_OWNERSHIP_RECONCILIATION)
			return true
		}
		return if (unknown) null else false
	}

	private fun inspectAliases(
		aliases: List<AliasOwnership>,
		expected: Map<AliasKey, Map<String, Set<String>>>,
		facts: Map<String, IdentityFacts>,
		context: Inspection,
	): List<CatalogueAliasPreview> {
		val seen = mutableSetOf<AliasKey>()
		val result = mutableListOf<CatalogueAliasPreview>()
		for (group in aliases) {
			val key = AliasKey(nonblank(group.aliasPolicyVersion), exact(group.canonicalAlias))
			valid(seen.add(key))
			if (context.policyVersion != null) valid(key.policy == context.policyVersion)
			val claims = expected[key] ?: invalid()
			val actual = linkedMapOf<String, Set<String>>()
			for (owner in group.owners) {
				val uid = exact(owner.legacyUid)
				context.provenance(owner.provenance)
				val identity = facts[uid]?.identity ?: invalid()
				valid(owner.identityRecordRevision == identity.recordRevision)
				valid(actual.put(uid, owner.claimRefs.toSet()) == null)
			}
			valid(actual == claims)
			val collision = context.boolean(group.collision)
			valid(collision.state == CatalogueEvidenceState.KNOWN && collision.value == (actual.size > 1))
			if (actual.size > 1) context.blockers.add(CatalogueDirectoryBlocker.OWNERSHIP_COLLISION)
			result.add(CatalogueAliasPreview(key.canonical, key.policy, actual.keys.map(::LegacyUid).toSet(), actual.size > 1))
		}
		valid(seen == expected.keys)
		return result
	}

	private fun inspectCohortsAndCounts(
		manifest: CatalogueManifest,
		facts: Map<String, IdentityFacts>,
		aliases: List<CatalogueAliasPreview>,
		context: Inspection,
	) {
		val memberships = linkedMapOf<String, MutableList<Observation<Boolean>>>()
		for (kind in COHORTS) memberships[kind] = mutableListOf()
		val states = STATES.associateWith { 0L }.toMutableMap()
		for ((uid, fact) in facts) {
			states[fact.migration] = Math.addExact(states[fact.migration] ?: invalid(), 1L)
			val assessments = fact.identity.cohorts
			valid(assessments.size == COHORTS.size && assessments.map { it.kind.value }.toSet() == COHORTS.toSet())
			val anonymous = assessments.single { it.kind.value == "ANONYMOUS" }
			val anonymousValue = context.boolean(anonymous.membership).value
			if (anonymousValue == true && fact.providerIds != null) valid(fact.providerIds.isEmpty())
			if (anonymousValue != true && fact.providerIds?.isEmpty() == true) {
				context.blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
			}
			val collision = aliases.any { it.collision && it.retainedOwners.any { owner -> owner.value == uid } }
			val factsByKind = mapOf(
				"PASSWORD" to fact.providerIds?.contains("password"),
				"ANONYMOUS" to anonymousValue, // Never infer anonymous solely from an empty provider list.
				"FEDERATED_ONLY" to fact.providerIds?.let { it.isNotEmpty() && "password" !in it },
				"LINKED_PROVIDER" to fact.providerIds?.let { it.size > 1 },
				"UNVERIFIED" to unverified(fact.verification),
				"DISABLED" to fact.disabled.value,
				"DELETED_OR_TOMBSTONED" to either(fact.deleted.value, fact.tombstoned.value),
				"ALIAS_COLLISION" to if (collision) true else if (fact.completeAliases) false else null,
				"STALE_OR_REASSIGNED_RECOVERY" to fact.recoveryRisk,
			)
			for (assessment in assessments) {
				val kind = assessment.kind.value
				val member = context.boolean(assessment.membership)
				memberships.getValue(kind).add(member)
				val disposition = when {
					member.state != CatalogueEvidenceState.KNOWN -> "UNKNOWN_BLOCKED"
					member.value == false -> "NOT_APPLICABLE"
					else -> DISPOSITIONS.getValue(kind)
				}
				valid(assessment.disposition.value == disposition)
				val observedFact = factsByKind.getValue(kind)
				if (observedFact != null && member.value != null) valid(member.value == observedFact)
				if (observedFact == null) context.blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
				if (member.value == true || observedFact == true) addCohortBlocker(kind, context.blockers)
			}
		}
		val coverage = manifest.coverage
		context.matchCount(coverage.expectedIdentityCount, facts.size.toLong())
		context.matchCount(coverage.readIdentityCount, facts.size.toLong())
		context.matchCount(coverage.expectedAliasOwnershipCount, aliases.size.toLong())
		listOf(coverage.invalidIdentityCount, coverage.skippedIdentityCount, coverage.unreadableIdentityCount)
			.forEach { context.matchCount(it, 0L) }
		valid(coverage.cohortCounts.size == COHORTS.size &&
			coverage.cohortCounts.map { it.kind.value }.toSet() == COHORTS.toSet())
		for (entry in coverage.cohortCounts) {
			val values = memberships.getValue(entry.kind.value)
			val declared = context.count(entry.count)
			context.requireKnown(declared)
			if (values.any { it.state != CatalogueEvidenceState.KNOWN }) {
				valid(declared.state != CatalogueEvidenceState.KNOWN)
				context.blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
			} else if (declared.value != null) {
				valid(declared.value == values.count { it.value == true }.toLong())
			}
		}
		val expectedStates = states + ("ALL" to facts.size.toLong())
		valid(coverage.entityStateCounts.size == expectedStates.size &&
			coverage.entityStateCounts.map { it.state.value }.toSet() == expectedStates.keys)
		for (entry in coverage.entityStateCounts) context.matchCount(entry.count, expectedStates.getValue(entry.state.value))
		valid(states.values.sum() == facts.size.toLong()) // ALL is not added a second time.
	}
}

private const val MAX_FILE_BYTES = 8_388_608
private const val MAX_DETACHED_BYTES = 16_777_216L
private const val MAX_FILES = 128
private const val MAX_RECORDS = 5_000
private const val WINDOWS_REPARSE_POINT = 0x400
private val NO_FOLLOW = LinkOption.NOFOLLOW_LINKS
private val COHORTS = listOf("PASSWORD", "ANONYMOUS", "FEDERATED_ONLY", "LINKED_PROVIDER", "UNVERIFIED",
	"DISABLED", "DELETED_OR_TOMBSTONED", "ALIAS_COLLISION", "STALE_OR_REASSIGNED_RECOVERY")
private val STATES = listOf("NOT_MIGRATED", "PROOF_VERIFIED_LINK_PENDING", "TARGET_CREATED_LINK_PENDING",
	"LINK_ACTIVE", "BLOCKED", "UNKNOWN")
private val DISPOSITIONS = mapOf(
	"PASSWORD" to "RESERVED_PASSWORD_PROOF_REQUIRED", "ANONYMOUS" to "ANONYMOUS_LOCAL_ONLY",
	"FEDERATED_ONLY" to "PROVIDER_PROOF_REQUIRED", "LINKED_PROVIDER" to "PROVIDER_PROOF_REQUIRED",
	"UNVERIFIED" to "UNVERIFIED_NO_AUTO_VERIFY", "DISABLED" to "DISABLED_BLOCKED",
	"DELETED_OR_TOMBSTONED" to "DELETION_RETAINED_BLOCKED", "ALIAS_COLLISION" to "COLLISION_RECONCILIATION_REQUIRED",
	"STALE_OR_REASSIGNED_RECOVERY" to "RECOVERY_OWNERSHIP_RECONCILIATION_REQUIRED",
)

private class DirectoryInvalid : RuntimeException("Catalogue directory rejected")
private fun invalid(): Nothing = throw DirectoryInvalid()
private fun valid(value: Boolean) { if (!value) invalid() }
private fun exact(value: String): String { valid(value.isNotEmpty()); return value }
private fun nonblank(value: String): String { valid(value.isNotBlank()); return value }
private fun instant(value: String): Instant = Instant.parse(value)
private data class AliasKey(val policy: String, val canonical: String)
private data class ProviderKey(val provider: String, val issuer: String, val subject: String)
private data class Observation<T>(val state: CatalogueEvidenceState, val value: T?)
private data class IdentityFacts(
	val identity: IdentityReservation,
	val providerIds: Set<String>?,
	val completeAliases: Boolean,
	val disabled: Observation<Boolean>,
	val deleted: Observation<Boolean>,
	val tombstoned: Observation<Boolean>,
	val verification: List<Observation<Boolean>>,
	val recoveryRisk: Boolean?,
	val migration: String,
)

private fun header(format: String, version: String, handling: String, revision: String,
	expectedFormat: String, expectedHandling: String, expectedRevision: String) {
	valid(format == expectedFormat && version == "1" && handling == expectedHandling && revision == expectedRevision)
}

private fun detachedPath(root: Path, raw: String): Path {
	valid(raw.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._/-]*$")) && raw.length <= 255)
	val segments = raw.split("/")
	valid(segments.none { it.isEmpty() || it == "." || it == ".." } && segments.size <= 32)
	val relative = Path.of(raw)
	valid(!relative.isAbsolute)
	val result = root.resolve(relative)
	valid(result.normalize() == result && result.startsWith(root) && result != root)
	return result
}

private fun attributes(path: Path): BasicFileAttributes {
	val chain = mutableListOf<Path>()
	var current: Path? = path
	while (current != null) { chain.add(current); current = current.parent }
	var result: BasicFileAttributes? = null
	for (entry in chain.asReversed()) {
		val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, NO_FOLLOW)
		valid(!attrs.isSymbolicLink && !attrs.isOther)
		if (File.separatorChar == '\\') {
			// This exact raw DOS attribute is supported by the pinned JDK Windows view.
			val raw = Files.getAttribute(entry, "dos:attributes", NO_FOLLOW) as Int
			valid((raw and WINDOWS_REPARSE_POINT) == 0)
		}
		result = attrs
	}
	return result ?: invalid()
}

private fun checkPath(path: Path, directory: Boolean) {
	val attrs = attributes(path)
	valid(if (directory) attrs.isDirectory else attrs.isRegularFile)
}

private fun readBounded(path: Path): ByteArray {
	val before = attributes(path)
	valid(before.isRegularFile && before.size() in 0L..MAX_FILE_BYTES.toLong())
	val options = setOf<OpenOption>(StandardOpenOption.READ, NO_FOLLOW)
	val bytes = Channels.newInputStream(Files.newByteChannel(path, options)).use { it.readNBytes(MAX_FILE_BYTES + 1) }
	valid(bytes.size <= MAX_FILE_BYTES && bytes.size.toLong() == before.size())
	val after = attributes(path)
	valid(after.isRegularFile && before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime() &&
		before.fileKey() == after.fileKey())
	return bytes
}

private fun checkDeclaredTree(root: Path, manifest: Path, detached: Set<Path>) {
	val files = buildSet {
		addAll(detached)
		add(manifest)
	}
	val directories = mutableSetOf(root)
	for (file in files) {
		var parent: Path? = file.parent
		while (parent != root) {
			val directory = parent ?: invalid()
			valid(directory.startsWith(root))
			directories.add(directory)
			parent = directory.parent
		}
	}
	val queue = ArrayDeque<Path>()
	queue.add(root)
	val found = mutableSetOf<Path>()
	while (queue.isNotEmpty()) {
		val directory = queue.removeFirst()
		checkPath(directory, directory = true)
		Files.newDirectoryStream(directory).use { entries ->
			for (entry in entries) {
				valid(entry in files || entry in directories)
				if (entry in directories) {
					checkPath(entry, directory = true)
					queue.add(entry)
				} else {
					checkPath(entry, directory = false)
					valid(found.add(entry))
				}
			}
		}
	}
	valid(found == files)
}

private fun either(first: Boolean?, second: Boolean?): Boolean? = when {
	first == true || second == true -> true
	first == false && second == false -> false
	else -> null
}

private fun unverified(values: List<Observation<Boolean>>): Boolean? = when {
	values.any { it.value == false } -> true
	values.any { it.state == CatalogueEvidenceState.UNKNOWN || it.state == CatalogueEvidenceState.UNAVAILABLE } -> null
	else -> false
}

private fun addCohortBlocker(kind: String, blockers: MutableSet<CatalogueDirectoryBlocker>) {
	blockers.add(when (kind) {
		"PASSWORD" -> CatalogueDirectoryBlocker.PASSWORD_PROOF_REQUIRED
		"ANONYMOUS" -> CatalogueDirectoryBlocker.ANONYMOUS_LOCAL_ONLY
		"FEDERATED_ONLY", "LINKED_PROVIDER" -> CatalogueDirectoryBlocker.PROVIDER_PROOF_REQUIRED
		"UNVERIFIED" -> CatalogueDirectoryBlocker.UNVERIFIED_CONTACT
		"DISABLED" -> CatalogueDirectoryBlocker.DISABLED_IDENTITY
		"DELETED_OR_TOMBSTONED" -> CatalogueDirectoryBlocker.DELETED_IDENTITY
		"ALIAS_COLLISION" -> CatalogueDirectoryBlocker.OWNERSHIP_COLLISION
		"STALE_OR_REASSIGNED_RECOVERY" -> CatalogueDirectoryBlocker.RECOVERY_OWNERSHIP_RECONCILIATION
		else -> invalid()
	})
}

private class Inspection(val createdAt: Instant, private val handling: String) {
	val blockers = linkedSetOf<CatalogueDirectoryBlocker>()
	var policyVersion: String? = null

	fun provenance(items: List<EvidenceProvenance>) {
		valid(items.isNotEmpty())
		for (item in items) {
			exact(item.evidenceRef)
			valid(!instant(item.recordedAt).isAfter(createdAt))
			item.sourceRevision?.let(::nonblank)
			item.actorRef?.let(::nonblank)
			if (handling != "SYNTHETIC_DRY_RUN" && item.method.value == "SYNTHETIC_FIXTURE") {
				blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
			}
		}
	}

	private fun <T : Any> evidence(status: String, items: List<EvidenceProvenance>, value: () -> T?): Observation<T> {
		provenance(items)
		val state = CatalogueEvidenceState.valueOf(status)
		if (state == CatalogueEvidenceState.KNOWN) return Observation(state, value() ?: invalid())
		if (state == CatalogueEvidenceState.UNKNOWN || state == CatalogueEvidenceState.UNAVAILABLE) {
			blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
		}
		// Never call optional collection getters for non-KNOWN states: DTO defaults are not evidence.
		return Observation(state, null)
	}

	fun boolean(item: BooleanEvidence): Observation<Boolean> = evidence(item.status.value, item.provenance) { item.value }
	fun text(item: TextEvidence): Observation<String> = evidence(item.status.value, item.provenance) { item.value }
	fun time(item: TimestampEvidence): Observation<Instant> =
		evidence(item.status.value, item.provenance) { item.value?.let(::instant) }
	fun count(item: CountEvidence): Observation<Long> = evidence(item.status.value, item.provenance) { item.value }
	fun providers(item: ProviderSetEvidence) = evidence(item.status.value, item.provenance) { item.value }
	fun aliases(item: AliasSetEvidence) = evidence(item.status.value, item.provenance) { item.value }
	fun recovery(item: RecoveryChannelSetEvidence) = evidence(item.status.value, item.provenance) { item.value }
	fun migration(item: MigrationEvidence): Observation<String> =
		evidence(item.status.value, item.provenance) { item.value?.value }

	fun reference(item: TextEvidence): Observation<String> {
		val observed = text(item)
		requireKnown(observed)
		if (observed.value != null) nonblank(observed.value)
		return observed
	}

	fun requireKnown(item: Observation<*>) {
		if (item.state != CatalogueEvidenceState.KNOWN) blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
	}

	fun requireTrue(item: Observation<Boolean>) {
		if (item.value != true) blockers.add(CatalogueDirectoryBlocker.UNKNOWN_EVIDENCE)
	}

	fun matchCount(item: CountEvidence, expected: Long) {
		val observed = count(item)
		requireKnown(observed)
		if (observed.value != null) valid(observed.value == expected)
	}
}
