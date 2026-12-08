package com.floating.lyrics.identity.catalogue

import com.floating.lyrics.identity.catalogue.generated.AliasOwnershipFile
import com.floating.lyrics.identity.catalogue.generated.CatalogueManifest
import com.floating.lyrics.identity.catalogue.generated.IdentityReservationFile
import com.floating.lyrics.identity.catalogue.generated.ProofReferenceFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** A generic format denial without document contents, identifiers or a nested cause. */
class CatalogueFormatException : RuntimeException("Catalogue format rejected")

/**
 * Strict format boundary. Returned generated beans are mutable transport, never catalogue authority.
 * No schema, root name, class name or external reference is selected by document input.
 */
class StrictCatalogueDocuments {
	fun parseManifest(bytes: ByteArray): CatalogueManifest =
		CatalogueDocumentFormat.parse(bytes, "manifest", CatalogueManifest::class.java)

	fun parseIdentityReservations(bytes: ByteArray): IdentityReservationFile =
		CatalogueDocumentFormat.parse(bytes, "identityReservations", IdentityReservationFile::class.java)

	fun parseAliasOwnership(bytes: ByteArray): AliasOwnershipFile =
		CatalogueDocumentFormat.parse(bytes, "aliasOwnership", AliasOwnershipFile::class.java)

	fun parseProofReferences(bytes: ByteArray): ProofReferenceFile =
		CatalogueDocumentFormat.parse(bytes, "proofReferences", ProofReferenceFile::class.java)
}

private fun rejectCatalogueFormat(): Nothing = throw CatalogueFormatException()

private object CatalogueDocumentFormat {
	private const val MAX_FILE_BYTES = 8_388_608
	private const val MAX_DEPTH = 32
	private const val MAX_STRING_BYTES = 16_384
	private const val MAX_ARRAY_ITEMS = 5_000
	private const val BUNDLE_BYTES = 45_519
	private const val BUNDLE_SHA256 = "f68efeeda008b6cbc88f9742d67f838557941e306d5255a965e1c5ce24b78c5c"
	private const val SOURCE_SHA256 = "ba446a701dbe93e3a39688a892d82bb280a23807a97d8c53238ac1df0a952eec"
	private const val REF = "\$ref"
	private const val REF_PREFIX = "#/components/schemas/"
	private const val UTC_PATTERN = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$"
	private val patterns = setOf(UTC_PATTERN, "^[a-f0-9]{64}$", "^[A-Za-z0-9][A-Za-z0-9._/-]*$")
		.associateWith(::Regex)
	private val annotations = setOf("description", "x-semantic-rules")
	private val roots = mapOf(
		"manifest" to "CatalogueManifest",
		"identityReservations" to "IdentityReservationFile",
		"aliasOwnership" to "AliasOwnershipFile",
		"proofReferences" to "ProofReferenceFile",
	)
	private val limits = mapOf(
		"maxFileBytes" to MAX_FILE_BYTES.toLong(),
		"maxTotalDetachedBytes" to 16_777_216L,
		"maxJsonDepth" to MAX_DEPTH.toLong(),
		"maxUtf8BytesPerString" to MAX_STRING_BYTES.toLong(),
		"maxDirectoryFiles" to 128L,
		"maxIdentityRecordsPerFile" to MAX_ARRAY_ITEMS.toLong(),
		"maxAliasGroupsPerFile" to MAX_ARRAY_ITEMS.toLong(),
		"maxProofReferencesPerFile" to MAX_ARRAY_ITEMS.toLong(),
	)
	private val mapper = JsonMapper.builder()
		.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
		.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
		.build()
	private val bundle by lazy { loadBundle() }

	private data class Bundle(val definitions: Map<String, JsonNode>, val maximumObjectMembers: Int)

	fun <T : Any> parse(bytes: ByteArray, root: String, target: Class<T>): T = try {
		if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES) rejectCatalogueFormat()
		val profile = bundle
		val text = decode(bytes.copyOf())
		LexicalCheck(text, profile.maximumObjectMembers).validate()
		val tree = mapper.readTree(text)
		val model = roots[root] ?: rejectCatalogueFormat()
		validate(tree, profile.definitions.getValue(model), profile.definitions, model)
		if (root == "proofReferences") validateProofReferenceChronology(tree)
		// Conversion happens only after token, shape and lossy-default evidence checks.
		requireNotNull(mapper.treeToValue(tree, target))
	} catch (_: InterruptedException) {
		Thread.currentThread().interrupt()
		rejectCatalogueFormat()
	} catch (_: Exception) {
		// Never attach parser messages, document contents, identifiers or the original cause.
		rejectCatalogueFormat()
	}

	private fun loadBundle(): Bundle {
		val bytes = StrictCatalogueDocuments::class.java
			.getResourceAsStream("/identity-catalogue/identity-catalogue.schema-bundle.json")
			?.use { it.readNBytes(BUNDLE_BYTES + 1) } ?: rejectCatalogueFormat()
		if (bytes.size != BUNDLE_BYTES || sha256(bytes) != BUNDLE_SHA256) rejectCatalogueFormat()
		val text = decode(bytes)
		// Trusted, hash-pinned resource has at most 31 definition members, not arbitrary schema input.
		LexicalCheck(text, 64).validate()
		val value = mapper.readTree(text)
		val fields = members(value)
		if (fields.keys != setOf(
				"format", "version", "sourceSha256", "schemaDialect",
				"parserLimits", "documentRoots", "definitions", "semanticRules",
			) ||
			string(fields["format"]) != "PRIVATE_IDENTITY_CATALOGUE_SCHEMA_BUNDLE" ||
			string(fields["version"]) != "1" || string(fields["sourceSha256"]) != SOURCE_SHA256 ||
			string(fields["schemaDialect"]) != "https://json-schema.org/draft/2020-12/schema"
		) rejectCatalogueFormat()
		val actualLimits = members(fields["parserLimits"])
		if (actualLimits.keys != limits.keys ||
			limits.any { (name, bound) -> integer(actualLimits[name]) != bound }
		) rejectCatalogueFormat()
		val actualRoots = members(fields["documentRoots"])
		if (actualRoots.keys != roots.keys ||
			roots.any { (name, model) -> string(actualRoots[name]) != model }
		) rejectCatalogueFormat()
		val definitions = members(fields["definitions"])
		if (definitions.size != 31 || !definitions.keys.containsAll(roots.values) ||
			definitions.keys.any { !Regex("[A-Za-z][A-Za-z0-9]*").matches(it) }
		) rejectCatalogueFormat()
		val ruleTexts = elements(fields["semanticRules"]).map(::string)
		val ruleIds = ruleTexts.map { it.substringBefore(':') }
		if (ruleTexts.isEmpty() || ruleIds.toSet().size != ruleIds.size ||
			ruleIds.any { !Regex("[A-Z]+-[0-9]{2}").matches(it) }
		) rejectCatalogueFormat()
		val maximumMembers = definitions.values.maxOf { schema ->
			if (string(schema.get("type")) != "object") rejectCatalogueFormat()
			inspectSchema(schema, definitions.keys, ruleIds.toSet())
		}
		return Bundle(definitions.toMap(), maximumMembers)
	}

	/** Recognize only the actual pinned subset; no unknown validation keyword is ignored. */
	private fun inspectSchema(schema: JsonNode, definitions: Set<String>, rules: Set<String>): Int {
		val fields = members(schema)
		fields["description"]?.let(::string)
		fields["x-semantic-rules"]?.let { value ->
			val references = elements(value).map(::string)
			if (references.isEmpty() || references.toSet().size != references.size ||
				references.any { it !in rules }
			) rejectCatalogueFormat()
		}
		if (REF in fields) {
			if (fields.keys.any { it !in annotations + REF }) rejectCatalogueFormat()
			reference(fields.getValue(REF), definitions)
			return 0
		}
		val type = string(fields["type"])
		val allowed = annotations + when (type) {
			"object" -> setOf("type", "properties", "required", "additionalProperties")
			"array" -> setOf("type", "items", "minItems", "maxItems", "uniqueItems")
			"string" -> setOf("type", "enum", "minLength", "maxLength", "pattern")
			"integer" -> setOf("type", "format", "minimum", "maximum")
			"boolean" -> setOf("type")
			else -> rejectCatalogueFormat()
		}
		if (fields.keys.any { it !in allowed }) rejectCatalogueFormat()
		return when (type) {
			"object" -> {
				val closed = fields["additionalProperties"]
				if (closed?.isBoolean != true || closed.booleanValue()) rejectCatalogueFormat()
				val properties = members(fields["properties"])
				val required = elements(fields["required"]).map(::string)
				if (properties.isEmpty() || required.toSet().size != required.size ||
					required.any { it !in properties }
				) rejectCatalogueFormat()
				maxOf(properties.size, properties.values.maxOf { inspectSchema(it, definitions, rules) })
			}
			"array" -> {
				val minimum = integer(fields["minItems"])
				val maximum = integer(fields["maxItems"])
				if (minimum < 0 || maximum < minimum || maximum > MAX_ARRAY_ITEMS) rejectCatalogueFormat()
				fields["uniqueItems"]?.let { if (!it.isBoolean) rejectCatalogueFormat() }
				inspectSchema(fields["items"] ?: rejectCatalogueFormat(), definitions, rules)
			}
			"string" -> {
				val minimum = fields["minLength"]?.let(::integer) ?: 0L
				val maximum = fields["maxLength"]?.let(::integer) ?: MAX_STRING_BYTES.toLong()
				if (minimum < 0 || maximum < minimum) rejectCatalogueFormat()
				fields["enum"]?.let { node ->
					val values = elements(node).map(::string)
					if (values.isEmpty() || values.toSet().size != values.size) rejectCatalogueFormat()
				}
				fields["pattern"]?.let { if (string(it) !in patterns) rejectCatalogueFormat() }
				0
			}
			"integer" -> {
				if (string(fields["format"]) != "int64" ||
					integer(fields["minimum"]) > integer(fields["maximum"])
				) rejectCatalogueFormat()
				0
			}
			else -> 0
		}
	}

	private fun validate(value: JsonNode, schema: JsonNode, definitions: Map<String, JsonNode>, model: String? = null) {
		if (value.isNull) rejectCatalogueFormat()
		if (schema.has(REF)) {
			val name = reference(schema.get(REF), definitions.keys)
			validate(value, definitions.getValue(name), definitions, name)
			return
		}
		when (string(schema.get("type"))) {
			"object" -> {
				val fields = members(value)
				val properties = members(schema.get("properties"))
				val required = elements(schema.get("required")).map(::string)
				if (fields.keys.any { it !in properties } || required.any { it !in fields }) rejectCatalogueFormat()
				fields.forEach { (name, child) -> validate(child, properties.getValue(name), definitions) }
				if (model?.endsWith("Evidence") == true) validateEvidence(value)
			}
			"array" -> {
				if (!value.isArray ||
					value.size().toLong() !in integer(schema.get("minItems"))..integer(schema.get("maxItems"))
				) rejectCatalogueFormat()
				if (schema.get("uniqueItems")?.booleanValue() == true &&
					value.toList().toSet().size != value.size()
				) rejectCatalogueFormat()
				value.forEach { validate(it, schema.get("items"), definitions) }
			}
			"string" -> {
				val text = string(value)
				val count = text.codePointCount(0, text.length).toLong()
				val minimum = schema.get("minLength")?.let(::integer) ?: 0L
				val maximum = schema.get("maxLength")?.let(::integer) ?: MAX_STRING_BYTES.toLong()
				if (count !in minimum..maximum) rejectCatalogueFormat()
				if (schema.has("enum") && elements(schema.get("enum")).none { string(it) == text }) rejectCatalogueFormat()
				schema.get("pattern")?.let { node ->
					val pattern = string(node)
					if (!patterns.getValue(pattern).matches(text)) rejectCatalogueFormat()
					if (pattern == UTC_PATTERN) OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
				}
			}
			"integer" -> {
				val number = integer(value)
				if (number !in integer(schema.get("minimum"))..integer(schema.get("maximum"))) rejectCatalogueFormat()
			}
			"boolean" -> if (!value.isBoolean) rejectCatalogueFormat()
			else -> rejectCatalogueFormat()
		}
	}

	/** Recorded metadata chronology only; this does not establish a current proof or grant. */
	private fun validateProofReferenceChronology(document: JsonNode) {
		for (reference in elements(document.get("proofReferences"))) {
			val issued = members(reference.get("issuedAt"))
			val expires = members(reference.get("expiresAt"))
			if (string(issued["status"]) == "KNOWN" && string(expires["status"]) == "KNOWN") {
				val issuedAt = OffsetDateTime.parse(string(issued["value"]), DateTimeFormatter.ISO_OFFSET_DATE_TIME)
				val expiresAt = OffsetDateTime.parse(string(expires["value"]), DateTimeFormatter.ISO_OFFSET_DATE_TIME)
				if (expiresAt.isBefore(issuedAt)) rejectCatalogueFormat()
			}
		}
	}

	/** Must run before generated defaults or Set conversion can erase original presence. */
	private fun validateEvidence(value: JsonNode) {
		val known = string(value.get("status")) == "KNOWN"
		if (known) {
			if (!value.has("value") || value.has("reasonCode")) rejectCatalogueFormat()
			return
		}
		if (value.has("value") || !value.has("reasonCode")) rejectCatalogueFormat()
		val policyReason = string(value.get("reasonCode")) == "NOT_APPLICABLE_BY_POLICY"
		if (string(value.get("status")) == "NOT_APPLICABLE") {
			if (!policyReason || elements(value.get("provenance")).none {
					string(it.get("method")) == "POLICY_RULE"
				}
			) rejectCatalogueFormat()
		} else if (policyReason) rejectCatalogueFormat()
	}

	private fun reference(value: JsonNode?, definitions: Set<String>): String {
		val ref = string(value)
		if (!ref.startsWith(REF_PREFIX)) rejectCatalogueFormat()
		val name = ref.removePrefix(REF_PREFIX)
		if (name !in definitions || '/' in name || '~' in name) rejectCatalogueFormat()
		return name
	}

	private fun members(value: JsonNode?): Map<String, JsonNode> {
		if (value?.isObject != true) rejectCatalogueFormat()
		return value.properties().associate { it.key to it.value }
	}

	private fun elements(value: JsonNode?): List<JsonNode> {
		if (value?.isArray != true) rejectCatalogueFormat()
		return value.toList()
	}

	private fun string(value: JsonNode?): String {
		if (value?.isString != true) rejectCatalogueFormat()
		return value.stringValue()
	}

	private fun integer(value: JsonNode?): Long {
		if (value?.isIntegralNumber != true) rejectCatalogueFormat()
		return value.decimalValue().longValueExact()
	}

	private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
		.onMalformedInput(CodingErrorAction.REPORT)
		.onUnmappableCharacter(CodingErrorAction.REPORT)
		.decode(ByteBuffer.wrap(bytes)).toString()

	private fun sha256(bytes: ByteArray): String =
		HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

	/**
	 * A bounded JSON lexical pass before Jackson allocates its tree.
	 * It preserves decoded spellings, rejects duplicate decoded keys and permits only int64 tokens.
	 */
	private class LexicalCheck(private val text: String, private val maximumMembers: Int) {
		private var position = 0

		fun validate() {
			value(0)
			whitespace()
			if (position != text.length) rejectCatalogueFormat()
		}

		private fun value(depth: Int) {
			whitespace()
			when (peek()) {
				'{' -> {
					if (depth >= MAX_DEPTH) rejectCatalogueFormat()
					objectValue(depth + 1)
				}
				'[' -> {
					if (depth >= MAX_DEPTH) rejectCatalogueFormat()
					arrayValue(depth + 1)
				}
				'"' -> quoted()
				't' -> literal("true")
				'f' -> literal("false")
				'-', in '0'..'9' -> number()
				else -> rejectCatalogueFormat()
			}
		}

		private fun objectValue(depth: Int) {
			position++
			whitespace()
			if (take('}')) return
			val names = HashSet<String>()
			while (true) {
				whitespace()
				if (peek() != '"') rejectCatalogueFormat()
				val name = quoted()
				if (!names.add(name) || names.size > maximumMembers) rejectCatalogueFormat()
				whitespace()
				expect(':')
				value(depth)
				whitespace()
				if (take('}')) return
				expect(',')
			}
		}

		private fun arrayValue(depth: Int) {
			position++
			whitespace()
			if (take(']')) return
			var count = 0
			while (true) {
				if (++count > MAX_ARRAY_ITEMS) rejectCatalogueFormat()
				value(depth)
				whitespace()
				if (take(']')) return
				expect(',')
			}
		}

		private fun quoted(): String {
			expect('"')
			val decoded = StringBuilder()
			var utf8Bytes = 0
			while (true) {
				val first = next()
				if (first == '"') return decoded.toString()
				val point = if (first == '\\') {
					when (val escaped = next()) {
						'"', '\\', '/' -> escaped.code
						'b' -> 8
						'f' -> 12
						'n' -> 10
						'r' -> 13
						't' -> 9
						'u' -> {
							val unit = hexUnit()
							when {
								Character.isHighSurrogate(unit) -> {
									expect('\\')
									expect('u')
									val low = hexUnit()
									if (!Character.isLowSurrogate(low)) rejectCatalogueFormat()
									Character.toCodePoint(unit, low)
								}
								Character.isLowSurrogate(unit) -> rejectCatalogueFormat()
								else -> unit.code
							}
						}
						else -> rejectCatalogueFormat()
					}
				} else {
					if (first.code < 32) rejectCatalogueFormat()
					when {
						Character.isHighSurrogate(first) -> {
							val low = next()
							if (!Character.isLowSurrogate(low)) rejectCatalogueFormat()
							Character.toCodePoint(first, low)
						}
						Character.isLowSurrogate(first) -> rejectCatalogueFormat()
						else -> first.code
					}
				}
				utf8Bytes += when {
					point <= 0x7f -> 1
					point <= 0x7ff -> 2
					point <= 0xffff -> 3
					else -> 4
				}
				if (utf8Bytes > MAX_STRING_BYTES) rejectCatalogueFormat()
				decoded.appendCodePoint(point)
			}
		}

		private fun hexUnit(): Char {
			var unit = 0
			repeat(4) {
				val digit = when (val character = next()) {
					in '0'..'9' -> character - '0'
					in 'a'..'f' -> character - 'a' + 10
					in 'A'..'F' -> character - 'A' + 10
					else -> rejectCatalogueFormat()
				}
				unit = unit * 16 + digit
			}
			return unit.toChar()
		}

		private fun number() {
			val start = position
			take('-')
			if (take('0')) {
				if (peek() in '0'..'9') rejectCatalogueFormat()
			} else {
				if (peek() !in '1'..'9') rejectCatalogueFormat()
				while (peek() in '0'..'9') {
					position++
					if (position - start > 20) rejectCatalogueFormat()
				}
			}
			if (text.substring(start, position).toLongOrNull() == null) rejectCatalogueFormat()
			if (peek() == '.' || peek() == 'e' || peek() == 'E') rejectCatalogueFormat()
		}

		private fun literal(value: String) {
			if (!text.startsWith(value, position)) rejectCatalogueFormat()
			position += value.length
		}

		private fun whitespace() {
			while (position < text.length && text[position] in " \t\r\n") position++
		}

		private fun take(character: Char): Boolean {
			if (peek() != character) return false
			position++
			return true
		}

		private fun expect(character: Char) {
			if (!take(character)) rejectCatalogueFormat()
		}

		private fun peek(): Char = text.getOrNull(position) ?: '\u0000'

		private fun next(): Char {
			if (position >= text.length) rejectCatalogueFormat()
			return text[position++]
		}
	}
}
