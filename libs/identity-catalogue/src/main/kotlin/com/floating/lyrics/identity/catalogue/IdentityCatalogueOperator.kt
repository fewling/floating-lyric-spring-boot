package com.floating.lyrics.identity.catalogue

import java.nio.file.Path
import java.util.Collections
import kotlin.system.exitProcess

internal enum class CatalogueOperatorCode {
	INPUT_REJECTED,
	DIRECTORY_REJECTED,
	PREVIEW_BLOCKED_NOT_AUTHORITY,
	PREVIEW_CONSISTENT_NOT_AUTHORITY,
}

/** Internal domain summary only: no JSON/wire DTO, paths, references or personal data. */
internal class CatalogueOperatorReport(
	val code: CatalogueOperatorCode,
	val identityCount: Long? = null,
	val aliasGroupCount: Long? = null,
	val collisionGroupCount: Long? = null,
	blockers: Set<CatalogueDirectoryBlocker> = emptySet(),
) {
	val blockers: Set<CatalogueDirectoryBlocker> = Collections.unmodifiableSet(LinkedHashSet(blockers))
	val exitCode: Int = when (code) {
		CatalogueOperatorCode.PREVIEW_CONSISTENT_NOT_AUTHORITY -> 0
		CatalogueOperatorCode.PREVIEW_BLOCKED_NOT_AUTHORITY -> 3
		else -> 2
	}

	fun humanLine(): String =
		"identity_catalogue_dry_run code=" + code.name +
			" identities=" + (identityCount?.toString() ?: "UNKNOWN") +
			" aliases=" + (aliasGroupCount?.toString() ?: "UNKNOWN") +
			" collisions=" + (collisionGroupCount?.toString() ?: "UNKNOWN") +
			" blockers=" + blockerSummary()

	private fun blockerSummary(): String = when (code) {
		CatalogueOperatorCode.INPUT_REJECTED, CatalogueOperatorCode.DIRECTORY_REJECTED -> "UNKNOWN"
		else -> if (blockers.isEmpty()) "NONE" else blockers.map { it.name }.sorted().joinToString(",")
	}
}

/** Read-only operator; a declared actor or plausible proof reference never authenticates it. */
internal class IdentityCatalogueOperator(
	private val directories: CatalogueDirectoryDryRun = CatalogueDirectoryDryRun(),
) {
	fun run(args: Array<String>): CatalogueOperatorReport {
		if (args.size != 2 || args[0] != "--manifest") {
			return CatalogueOperatorReport(CatalogueOperatorCode.INPUT_REJECTED)
		}
		return try {
			val path = Path.of(args[1])
			if (!path.isAbsolute) return CatalogueOperatorReport(CatalogueOperatorCode.INPUT_REJECTED)
			when (val result = directories.inspect(path)) {
				is CatalogueDirectoryDryRunResult.Rejected -> CatalogueOperatorReport(CatalogueOperatorCode.DIRECTORY_REJECTED)
				is CatalogueDirectoryDryRunResult.Preview -> {
					val preview = result.directory
					CatalogueOperatorReport(
						if (preview.blockers.isEmpty()) CatalogueOperatorCode.PREVIEW_CONSISTENT_NOT_AUTHORITY
						else CatalogueOperatorCode.PREVIEW_BLOCKED_NOT_AUTHORITY,
						preview.identityCount,
						preview.aliases.size.toLong(),
						preview.aliases.count { it.collision }.toLong(),
						preview.blockers,
					)
				}
			}
		} catch (_: Exception) {
			// No source/input/cause is echoed and VM-fatal Errors are not disguised.
			CatalogueOperatorReport(CatalogueOperatorCode.DIRECTORY_REJECTED)
		}
	}
}

fun main(args: Array<String>) {
	val report = IdentityCatalogueOperator().run(args)
	println(report.humanLine())
	exitProcess(report.exitCode)
}
