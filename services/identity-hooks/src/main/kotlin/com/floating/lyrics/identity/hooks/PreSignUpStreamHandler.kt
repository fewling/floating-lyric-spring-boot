package com.floating.lyrics.identity.hooks

import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import com.floating.lyrics.identity.protection.PublicIssuerSignupGuard
import com.floating.lyrics.identity.protection.PublicSignupDecision
import com.floating.lyrics.identity.protection.PublicSignupRequest
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.util.ArrayDeque
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Server composition only: neither field may be sourced from the incoming trigger event. */
data class TrustedSignupConfiguration(
	val userPoolId: String,
	val clientId: String,
) {
	val triggerSource: String = "PreSignUp_SignUp"
}

/** A safe issuer-visible denial without an event, alias, identifier or nested exception. */
class SignupDeniedException : RuntimeException("Signup unavailable")

private fun denySignup(): Nothing = throw SignupDeniedException()

/**
 * Injected stream boundary, not a deployable no-argument Lambda bootstrap.
 * Only the configured public signup operation can reach the fresh-signup decision.
 */
class PreSignUpStreamHandler(
	private val configuration: TrustedSignupConfiguration,
	private val signupGuard: PublicIssuerSignupGuard,
) : RequestStreamHandler {
	// First construction occurs inside an invocation's admission, not before its clock starts.
	private val json by lazy(LazyThreadSafetyMode.PUBLICATION) {
		val constraints = StreamReadConstraints.builder()
			.maxDocumentLength(MAX_INPUT_BYTES.toLong())
			.maxTokenCount(16_384L)
			.maxNestingDepth(32)
			.maxNameLength(1_024)
			.maxStringLength(32_768)
			.maxNumberLength(128)
			.build()
		val factory = JsonFactory.builder()
			.streamReadConstraints(constraints)
			.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
			.build()
		JsonMapper.builder(factory)
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
			.enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
			.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
			.build()
	}

	override fun handleRequest(input: InputStream, output: OutputStream, context: Context) {
		val enteredNanos = System.nanoTime()
		try {
			val admission = InvocationAdmission(enteredNanos, context)
			admission.check()
			if (configuration.userPoolId.isBlank() || configuration.clientId.isBlank()) denySignup()
			val raw = readBounded(input, admission)
			val source = UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(raw)).toString()
			admission.check()
			val mapper = json
			admission.check()
			val event = mapper.readTree(source) as? ObjectNode ?: denySignup()
			admission.check()
			validateDecodedUnicode(event, admission)

			if (requiredText(event, "version") != "1") denySignup()
			if (requiredText(event, "triggerSource") != configuration.triggerSource) denySignup()
			if (requiredText(event, "userPoolId") != configuration.userPoolId) denySignup()
			requiredText(event, "region")
			requiredText(event, "userName") // Opaque issuer username; never interpreted as the alias.
			val caller = requiredObject(event, "callerContext")
			if (requiredText(caller, "clientId") != configuration.clientId) denySignup()
			val request = requiredObject(event, "request")
			val attributes = requiredObject(request, "userAttributes")
			val email = requiredText(attributes, "email")
			val response = requiredObject(event, "response")
			for (field in GRANT_FLAGS) {
				val value = response.get(field)
				if (value != null && !value.isBoolean) denySignup()
			}
			// Metadata, validation data and input verification assertions are never proof sources.
			admission.check()
			if (signupGuard.decide(PublicSignupRequest(email)) != PublicSignupDecision.AllowFreshUnlinkedUnverified) {
				denySignup()
			}
			admission.check()
			for (field in GRANT_FLAGS) response.put(field, false)
			val result = mapper.writeValueAsBytes(event)
			admission.check()
			if (result.size > MAX_OUTPUT_BYTES) denySignup()
			var offset = 0
			while (offset < result.size) {
				admission.check()
				val count = minOf(BUFFER_BYTES, result.size - offset)
				output.write(result, offset, count)
				offset += count
				admission.check()
			}
			output.flush()
			admission.check()
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
			denySignup()
		} catch (_: Exception) {
			// Deliberately discard causes/payloads; Error/VM-fatal failures are not caught.
			denySignup()
		}
	}

	private fun validateDecodedUnicode(root: JsonNode, admission: InvocationAdmission) {
		val pending = ArrayDeque<JsonNode>()
		pending.addLast(root)
		while (pending.isNotEmpty()) {
			admission.check()
			val node = pending.removeLast()
			when {
				node.isObject -> for (entry in node.properties()) {
					validateScalarString(entry.key, admission)
					pending.addLast(entry.value)
				}
				node.isArray -> for (child in node) pending.addLast(child)
				node.isString -> validateScalarString(node.stringValue(), admission)
			}
		}
		admission.check()
	}

	private fun validateScalarString(value: String, admission: InvocationAdmission) {
		admission.check()
		var offset = 0
		while (offset < value.length) {
			val unit = value[offset++]
			if (Character.isHighSurrogate(unit)) {
				if (offset >= value.length || !Character.isLowSurrogate(value[offset])) denySignup()
				offset++
			} else if (Character.isLowSurrogate(unit)) {
				denySignup()
			}
		}
		admission.check()
	}

	private fun readBounded(input: InputStream, admission: InvocationAdmission): ByteArray {
		val bytes = ByteArrayOutputStream(BUFFER_BYTES)
		val buffer = ByteArray(BUFFER_BYTES)
		while (true) {
			admission.check()
			val count = input.read(buffer, 0, minOf(buffer.size, MAX_INPUT_BYTES + 1 - bytes.size()))
			admission.check()
			if (count < 0) break
			if (count > 0) bytes.write(buffer, 0, count)
			if (bytes.size() > MAX_INPUT_BYTES) denySignup()
		}
		return bytes.toByteArray()
	}

	private fun requiredObject(parent: ObjectNode, field: String): ObjectNode =
		parent.get(field) as? ObjectNode ?: denySignup()

	private fun requiredText(parent: ObjectNode, field: String): String {
		val value = parent.get(field) ?: denySignup()
		if (!value.isString) denySignup()
		return value.stringValue().takeUnless { it.isBlank() } ?: denySignup()
	}

	private class InvocationAdmission(enteredNanos: Long, private val context: Context) {
		private val startedNanos = enteredNanos
		private val allowanceNanos = minOf(5_000_000_000L, context.remainingTimeInMillis.toLong() * 1_000_000L)

		fun check() {
			if (
				allowanceNanos <= 0 ||
				System.nanoTime() - startedNanos >= allowanceNanos ||
				context.remainingTimeInMillis <= 0 ||
				Thread.currentThread().isInterrupted
			) {
				denySignup()
			}
		}
	}

	private companion object {
		const val MAX_INPUT_BYTES = 256 * 1_024
		const val MAX_OUTPUT_BYTES = MAX_INPUT_BYTES + 1_024
		const val BUFFER_BYTES = 8 * 1_024
		val GRANT_FLAGS = listOf("autoConfirmUser", "autoVerifyEmail", "autoVerifyPhone")
	}
}
