package com.floating.lyrics.identity.hooks

import com.amazonaws.services.lambda.runtime.ClientContext
import com.amazonaws.services.lambda.runtime.CognitoIdentity
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.floating.lyrics.identity.protection.CanonicalAlias
import com.floating.lyrics.identity.protection.CatalogueAuthority
import com.floating.lyrics.identity.protection.CatalogueRead
import com.floating.lyrics.identity.protection.CatalogueReadiness
import com.floating.lyrics.identity.protection.LegacyUid
import com.floating.lyrics.identity.protection.PublicIssuerSignupGuard
import com.floating.lyrics.identity.protection.ReservationCatalogue
import com.floating.lyrics.identity.protection.ServerAliasPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.function.Executable
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class PreSignUpStreamHandlerTest {

	@Test
	fun `fresh public signup returns the complete Cognito event without confirmation or verification grants`() {
		// An exact-spelling synthetic policy, not an approved production alias policy.
		val policy = object : ServerAliasPolicy {
			override val version = "test-exact-v1"

			override fun canonicalize(rawAlias: String) = CanonicalAlias(rawAlias)
		}
		val catalogue = ReservationCatalogue { alias, version ->
			if (alias.value == "fresh-owner@example.invalid" && version == "test-exact-v1") {
				CatalogueRead.Available(
					authority = CatalogueAuthority(
						revision = "fixture-revision-001",
						readiness = CatalogueReadiness.READY,
						watermark = "fixture-watermark-001",
						requiredWatermark = "fixture-watermark-001",
						aliasPolicyVersion = "test-exact-v1",
					),
					retainedOwners = emptySet(),
				)
			} else {
				CatalogueRead.Unavailable
			}
		}
		val handler: com.amazonaws.services.lambda.runtime.RequestStreamHandler = PreSignUpStreamHandler(
			configuration = TrustedSignupConfiguration("us-east-1_Fixture322", "fixture-client-322"),
			signupGuard = PublicIssuerSignupGuard(policy, catalogue),
		)
		val input = """
			{
			  "version": "1",
			  "triggerSource": "PreSignUp_SignUp",
			  "region": "us-east-1",
			  "userPoolId": "us-east-1_Fixture322",
			  "userName": "opaque-fixture-user-322",
			  "callerContext": {
			    "awsSdkVersion": "fixture-sdk",
			    "clientId": "fixture-client-322"
			  },
			  "request": {
			    "userAttributes": {
			      "email": "fresh-owner@example.invalid",
			      "email_verified": "false"
			    }
			  },
			  "response": {},
			  "fixtureAdditive": {"preserved": true}
			}
		""".trimIndent()
		val expected = """
			{
			  "version": "1",
			  "triggerSource": "PreSignUp_SignUp",
			  "region": "us-east-1",
			  "userPoolId": "us-east-1_Fixture322",
			  "userName": "opaque-fixture-user-322",
			  "callerContext": {
			    "awsSdkVersion": "fixture-sdk",
			    "clientId": "fixture-client-322"
			  },
			  "request": {
			    "userAttributes": {
			      "email": "fresh-owner@example.invalid",
			      "email_verified": "false"
			    }
			  },
			  "response": {
			    "autoConfirmUser": false,
			    "autoVerifyEmail": false,
			    "autoVerifyPhone": false
			  },
			  "fixtureAdditive": {"preserved": true}
			}
		""".trimIndent()
		val output = ByteArrayOutputStream()
		assertDoesNotThrow(
			Executable {
				handler.handleRequest(ByteArrayInputStream(input.toByteArray(UTF_8)), output, FixtureContext())
			},
			"Fresh unreserved signup should return its complete Cognito event",
		)
		val json = JsonMapper.builder().build()
		assertEquals(json.readTree(expected), json.readTree(output.toByteArray()))
	}

	@Test
	fun `escaped unpaired surrogate cannot establish a signup alias`() {
		val policy = object : ServerAliasPolicy {
			override val version = "test-exact-v1"

			override fun canonicalize(rawAlias: String) = CanonicalAlias(rawAlias)
		}
		val catalogue = ReservationCatalogue { _, _ ->
			CatalogueRead.Available(
				authority = CatalogueAuthority(
					revision = "fixture-revision-001",
					readiness = CatalogueReadiness.READY,
					watermark = "fixture-watermark-001",
					requiredWatermark = "fixture-watermark-001",
					aliasPolicyVersion = "test-exact-v1",
				),
				retainedOwners = emptySet(),
			)
		}
		val handler = PreSignUpStreamHandler(
			configuration = TrustedSignupConfiguration("us-east-1_Fixture322", "fixture-client-322"),
			signupGuard = PublicIssuerSignupGuard(policy, catalogue),
		)
		// Raw Kotlin text emits the literal ASCII JSON escape, not replacement UTF-8 bytes.
		val input = """
			{
			  "version": "1",
			  "triggerSource": "PreSignUp_SignUp",
			  "region": "us-east-1",
			  "userPoolId": "us-east-1_Fixture322",
			  "userName": "opaque-fixture-user-322",
			  "callerContext": {"clientId": "fixture-client-322"},
			  "request": {"userAttributes": {"email": "\uD800"}},
			  "response": {}
			}
		""".trimIndent()

		assertThrows(
			SignupDeniedException::class.java,
			Executable {
				handler.handleRequest(
					ByteArrayInputStream(input.toByteArray(UTF_8)),
					ByteArrayOutputStream(),
					FixtureContext(),
				)
			},
		)
	}

	@Test
	fun `valid astral pairs survive alias and additive metadata without rewriting`() {
		val alias = "fresh-\uD83D\uDE80@example.invalid"
		val expectedMetadata = jsonFixture().readTree("""{"\uD83D\uDE80":"\uD834\uDD1E"}""")
		val expectedAdditive = jsonFixture().readTree("""{"nested":["\uD83D\uDE80"]}""")
		val catalogue = ReservationCatalogue { candidate, version ->
			if (candidate.value == "fresh-\uD83D\uDE80@example.invalid" && version == "test-exact-v1") {
				readyView()
			} else CatalogueRead.Unavailable
		}
		val input = event {
			attributes(it).put("email", alias)
			request(it).set("clientMetadata", expectedMetadata)
			it.set("fixtureAdditive", expectedAdditive)
		}
		val actual = returnedEvent(component(catalogue = catalogue), input)

		assertEquals(alias, actual.get("request").get("userAttributes").get("email").stringValue())
		assertEquals(expectedMetadata, actual.get("request").get("clientMetadata"))
		assertEquals(expectedAdditive, actual.get("fixtureAdditive"))
	}

	@Test
	fun `a retained reservation denies the public stream signup`() {
		assertDenied(component(read = readyView(setOf(LegacyUid("Opaque-Legacy-Owner")))))
	}

	@Test
	fun `canonical alias collision denies rather than selecting an owner`() {
		assertDenied(component(read = readyView(setOf(LegacyUid("Owner-A"), LegacyUid("owner-a")))))
	}

	@Test
	fun `unavailable authority cannot authorize an otherwise valid stream event`() {
		assertDenied(component(read = CatalogueRead.Unavailable))
	}

	@Test
	fun `forged client metadata and validation data cannot release a reservation`() {
		val input = event {
			request(it).set("clientMetadata", jsonFixture().readTree("""{"allowMigration":"true","legacyUid":"Owner-A","trusted":"true"}"""))
			request(it).set("validationData", jsonFixture().readTree("""{"admin":"true","recoveryVerified":"true"}"""))
			attributes(it).put("custom:legacyUid", "Owner-A")
		}

		assertDenied(component(read = readyView(setOf(LegacyUid("Owner-A")))), input)
	}

	@Test
	fun `claimed trusted flags cannot replace missing authority`() {
		val input = event {
			request(it).set("clientMetadata", jsonFixture().readTree("""{"authorityReady":"true"}"""))
			request(it).set("validationData", jsonFixture().readTree("""{"allowSignup":"true"}"""))
		}

		assertDenied(component(read = CatalogueRead.Unavailable), input)
	}

	@Test
	fun `a different user pool cannot use this handler authority`() {
		assertDenied(component(), event { it.put("userPoolId", "us-east-1_OtherFixture") })
	}

	@Test
	fun `a different app client cannot use this handler authority`() {
		assertDenied(component(), event { (it.get("callerContext") as ObjectNode).put("clientId", "other-fixture-client") })
	}

	@Test
	fun `admin federation and migration sources do not select an exception`() {
		for (source in listOf("PreSignUp_AdminCreateUser", "PreSignUp_ExternalProvider", "UserMigration_Authentication")) {
			assertDenied(component(), event { it.put("triggerSource", source) })
		}
	}

	@Test
	fun `an unsupported event version cannot authorize signup`() {
		assertDenied(component(), event { it.put("version", "2") })
	}

	@Test
	fun `security context and alias fields require their documented JSON types`() {
		val mutations: List<(ObjectNode) -> Unit> = listOf(
			{ it.put("version", 1) },
			{ it.put("userPoolId", true) },
			{ it.put("triggerSource", 1) },
			{ it.put("userName", false) },
			{ it.put("region", true) },
			{ it.set("callerContext", jsonFixture().readTree("[]")) },
			{ (it.get("callerContext") as ObjectNode).put("clientId", 1) },
			{ it.set("request", jsonFixture().readTree("null")) },
			{ request(it).set("userAttributes", jsonFixture().readTree("[]")) },
			{ attributes(it).put("email", true) },
			{ it.set("response", jsonFixture().readTree("null")) },
		)
		for (mutation in mutations) assertDenied(component(), event(mutation))
	}

	@Test
	fun `duplicate security keys are rejected even when both values would allow`() {
		val duplicate = baseEventJson().replace(
			"\"triggerSource\": \"PreSignUp_SignUp\"",
			"\"triggerSource\": \"PreSignUp_SignUp\", \"triggerSource\": \"PreSignUp_SignUp\"",
		)

		assertDenied(component(), duplicate.toByteArray(UTF_8))
	}

	@Test
	fun `a second JSON value cannot follow an allowed event`() {
		assertDenied(component(), (baseEventJson() + " {}").toByteArray(UTF_8))
	}

	@Test
	fun `null and nonobject JSON roots cannot authorize signup`() {
		for (value in listOf("null", "[]", "true", "1", "\"text\"")) {
			assertDenied(component(), value.toByteArray(UTF_8))
		}
	}

	@Test
	fun `malformed UTF8 is not replacement decoded into an alias`() {
		val original = baseEventJson()
		val input = original.substringBefore("fresh-owner@example.invalid").toByteArray(UTF_8) +
			byteArrayOf(0xC3.toByte(), 0x28.toByte()) +
			original.substringAfter("fresh-owner@example.invalid").toByteArray(UTF_8)

		assertDenied(component(), input)
	}

	@Test
	fun `a large otherwise structured additive payload exceeds the admitted input bound`() {
		val items = List(9) { "\"" + "x".repeat(30_000) + "\"" }.joinToString(",", "[", "]")
		val input = event { it.set("fixtureAdditive", jsonFixture().readTree(items)) }

		assertDenied(component(), input)
	}

	@Test
	fun `deep additive JSON is rejected without changing the security fields`() {
		val nested = "[".repeat(40) + "0" + "]".repeat(40)

		assertDenied(component(), event { it.set("fixtureAdditive", jsonFixture().readTree(nested)) })
	}

	@Test
	fun `an escaped lone low surrogate cannot establish an alias`() {
		val input = baseEventJson().replace("fresh-owner@example.invalid", """\uDC00""")

		assertDenied(component(), input.toByteArray(UTF_8))
	}

	@Test
	fun `an unpaired surrogate in an unknown object key denies the event`() {
		val input = baseEventJson().dropLast(1) + """, "\uD800": "fixture"}"""

		assertDenied(component(), input.toByteArray(UTF_8))
	}

	@Test
	fun `nested unknown additive strings also require Unicode scalars`() {
		val input = baseEventJson().dropLast(1) + """, "fixtureAdditive": [{"value":"\uD800"}]}"""

		assertDenied(component(), input.toByteArray(UTF_8))
	}

	@Test
	fun `input confirmation and verification booleans are returned false`() {
		val input = event {
			it.set("response", jsonFixture().readTree("""{"autoConfirmUser":true,"autoVerifyEmail":true,"autoVerifyPhone":true}"""))
		}
		val actual = returnedEvent(component(), input)

		assertEquals(
			jsonFixture().readTree("""{"autoConfirmUser":false,"autoVerifyEmail":false,"autoVerifyPhone":false}"""),
			actual.get("response"),
		)
	}

	@Test
	fun `known grant flags cannot be strings numbers null arrays or objects`() {
		for (flag in listOf("autoConfirmUser", "autoVerifyEmail", "autoVerifyPhone")) {
			for (value in listOf("\"true\"", "1", "null", "[]", "{}")) {
				assertDenied(component(), event { (it.get("response") as ObjectNode).set(flag, jsonFixture().readTree(value)) })
			}
		}
	}

	@Test
	fun `repeated rejection does not poison a legitimate fresh retry or publish an allow`() {
		val handler = routedComponent()
		val reserved = event { attributes(it).put("email", "reserved@example.invalid") }
		assertDenied(handler, reserved)
		assertDenied(handler, reserved)
		returnedEvent(handler)
		assertDenied(handler, reserved)
	}

	@Test
	fun `parallel reserved requests all remain denied on one component`() {
		val reserved = event { attributes(it).put("email", "reserved@example.invalid") }

		assertEquals(listOf(false, false, false, false), parallelOutcomes(routedComponent(), List(4) { reserved }))
	}

	@Test
	fun `parallel fresh and reserved requests cannot share an allow decision`() {
		val reserved = event { attributes(it).put("email", "reserved@example.invalid") }
		val fresh = event()

		assertEquals(listOf(false, true, false, true), parallelOutcomes(routedComponent(), listOf(reserved, fresh, reserved, fresh)))
	}

	@Test
	fun `an initially expired context denies before reading payload bytes`() {
		val input = CountingInput(event())

		assertDenied(component(), input, ControlledContext { 0 })
		assertEquals(0, input.reads)
	}

	@Test
	fun `context expiry observed after input read stops the invocation`() {
		val expired = AtomicBoolean(false)
		val input = object : ByteArrayInputStream(event()) {
			override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
				val count = super.read(buffer, offset, length)
				if (count > 0) expired.set(true)
				return count
			}
		}

		assertDenied(component(), input, ControlledContext { if (expired.get()) 0 else 5_000 })
	}

	@Test
	fun `a later increasing context report cannot reset an observed expiry`() {
		val phase = AtomicInteger(0)
		val input = object : ByteArrayInputStream(event()) {
			override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
				val count = super.read(buffer, offset, length)
				if (count > 0) phase.compareAndSet(0, 1)
				return count
			}
		}
		val context = ControlledContext { if (phase.compareAndSet(1, 2)) 0 else 5_000 }

		assertDenied(component(), input, context)
		assertEquals(2, phase.get())
	}

	@Test
	fun `increasing reports cannot resurrect an initially expired admission`() {
		val reports = AtomicInteger(0)
		val input = CountingInput(event())
		val context = ControlledContext { if (reports.getAndIncrement() == 0) 0 else Int.MAX_VALUE }

		assertDenied(component(), input, context)
		assertEquals(0, input.reads)
	}

	@Test
	fun `fresh flow remains valid when later context reports increase`() {
		val reports = AtomicInteger(0)
		val context = ControlledContext { if (reports.getAndIncrement() == 0) 5_000 else Int.MAX_VALUE }

		returnedEvent(component(), context = context)
		assertTrue(reports.get() > 1)
	}

	@Test
	fun `ordinary input IO failure is a generic denial without its cause`() {
		val input = object : InputStream() {
			override fun read(): Int = throw IOException("fixture-private-marker")
		}

		assertDenied(component(), input)
	}

	@Test
	fun `ordinary output IO failure is a generic denial without its cause`() {
		val output = object : OutputStream() {
			override fun write(value: Int) = throw IOException("fixture-private-marker")
		}

		assertDenied(component(), ByteArrayInputStream(event()), output = output)
	}

	@Test
	fun `output flush failure is not an allowed invocation`() {
		val output = object : ByteArrayOutputStream() {
			override fun flush() = throw IOException("fixture-private-marker")
		}

		assertDenied(component(), ByteArrayInputStream(event()), output = output)
	}

	@Test
	fun `interrupted boundary failure restores the thread flag with test cleanup`() {
		val prior = Thread.interrupted()
		try {
			assertDenied(component(), ByteArrayInputStream(event()), ControlledContext { throw InterruptedException("fixture interruption") })
			assertTrue(Thread.currentThread().isInterrupted)
		} finally {
			Thread.interrupted()
			if (prior) Thread.currentThread().interrupt()
		}
	}

	@Test
	fun `a fatal catalogue error propagates through the stream boundary unchanged`() {
		val fatal = object : VirtualMachineError("synthetic fatal sentinel") {}
		val handler = component(catalogue = ReservationCatalogue { _, _ -> throw fatal })

		val actual = assertThrows(VirtualMachineError::class.java, Executable {
			handler.handleRequest(ByteArrayInputStream(event()), ByteArrayOutputStream(), FixtureContext())
		})
		assertSame(fatal, actual)
	}

	@Test
	fun `a fatal input error is not masked as ordinary denial`() {
		val fatal = object : VirtualMachineError("synthetic fatal sentinel") {}
		val input = object : InputStream() {
			override fun read(): Int = throw fatal
		}

		val actual = assertThrows(VirtualMachineError::class.java, Executable {
			component().handleRequest(input, ByteArrayOutputStream(), FixtureContext())
		})
		assertSame(fatal, actual)
	}

	@Test
	fun `reader failure leaks neither event data nor error detail through logger or denial`() {
		val logger = CapturingLogger()
		val handler = component(catalogue = ReservationCatalogue { _, _ -> throw IllegalStateException("fixture-private-marker") })
		val input = event { request(it).set("clientMetadata", jsonFixture().readTree("""{"fixture":"fixture-private-marker"}""")) }

		assertDenied(handler, ByteArrayInputStream(input), ControlledContext(logSink = logger) { 5_000 })
		assertTrue(logger.messages.isEmpty())
	}

	private fun jsonFixture() = JsonMapper.builder().build()

	private fun baseEventJson() = """
		{
		  "version": "1",
		  "triggerSource": "PreSignUp_SignUp",
		  "region": "us-east-1",
		  "userPoolId": "us-east-1_Fixture322",
		  "userName": "opaque-fixture-user-322",
		  "callerContext": {"clientId": "fixture-client-322"},
		  "request": {"userAttributes": {"email":"fresh-owner@example.invalid"}},
		  "response": {}
		}
	""".trimIndent()

	private fun event(change: (ObjectNode) -> Unit = {}): ByteArray {
		val json = jsonFixture()
		val root = json.readTree(baseEventJson()) as ObjectNode
		change(root)
		return json.writeValueAsBytes(root)
	}

	private fun request(root: ObjectNode) = root.get("request") as ObjectNode
	private fun attributes(root: ObjectNode) = request(root).get("userAttributes") as ObjectNode

	private fun readyView(owners: Set<LegacyUid> = emptySet()) = CatalogueRead.Available(
		authority = CatalogueAuthority("fixture-revision-001", CatalogueReadiness.READY, "fixture-watermark-001", "fixture-watermark-001", "test-exact-v1"),
		retainedOwners = owners,
	)

	private fun component(
		read: CatalogueRead = readyView(),
		catalogue: ReservationCatalogue = ReservationCatalogue { _, _ -> read },
	): PreSignUpStreamHandler {
		val policy = object : ServerAliasPolicy {
			override val version = "test-exact-v1"
			override fun canonicalize(rawAlias: String) = CanonicalAlias(rawAlias)
		}
		return PreSignUpStreamHandler(TrustedSignupConfiguration("us-east-1_Fixture322", "fixture-client-322"), PublicIssuerSignupGuard(policy, catalogue))
	}

	private fun routedComponent() = component(catalogue = ReservationCatalogue { alias, version ->
		if (version != "test-exact-v1") CatalogueRead.Unavailable
		else when (alias.value) {
			"fresh-owner@example.invalid" -> readyView()
			"reserved@example.invalid" -> readyView(setOf(LegacyUid("Opaque-Legacy-Owner")))
			else -> CatalogueRead.Unavailable
		}
	})

	private fun assertDenied(handler: PreSignUpStreamHandler, input: ByteArray = event()) =
		assertDenied(handler, ByteArrayInputStream(input))

	private fun assertDenied(
		handler: PreSignUpStreamHandler,
		input: InputStream,
		context: Context = FixtureContext(),
		output: OutputStream = ByteArrayOutputStream(),
	): SignupDeniedException {
		val denied = assertThrows(SignupDeniedException::class.java, Executable { handler.handleRequest(input, output, context) })
		assertEquals("Signup unavailable", denied.message)
		assertNull(denied.cause)
		assertTrue(denied.suppressed.isEmpty())
		return denied
	}

	private fun returnedEvent(
		handler: PreSignUpStreamHandler,
		input: ByteArray = event(),
		context: Context = FixtureContext(),
	): JsonNode {
		val output = ByteArrayOutputStream()
		assertDoesNotThrow(Executable { handler.handleRequest(ByteArrayInputStream(input), output, context) })
		return jsonFixture().readTree(output.toByteArray())
	}

	private fun parallelOutcomes(handler: PreSignUpStreamHandler, inputs: List<ByteArray>): List<Boolean> {
		// One shared test-coordination envelope, not an added per-request service allowance.
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
		fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
		val executor = Executors.newFixedThreadPool(inputs.size)
		val barrier = CyclicBarrier(inputs.size)
		try {
			val futures = inputs.map { input ->
				executor.submit(Callable {
					barrier.await(remaining(), TimeUnit.NANOSECONDS)
					try {
						handler.handleRequest(ByteArrayInputStream(input), ByteArrayOutputStream(), FixtureContext())
						true
					} catch (_: SignupDeniedException) {
						false
					}
				})
			}
			return futures.map { it.get(remaining(), TimeUnit.NANOSECONDS) }
		} finally {
			executor.shutdownNow()
			assertTrue(executor.awaitTermination(remaining(), TimeUnit.NANOSECONDS), "Bounded component test workers must terminate")
		}
	}

	private class CountingInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
		var reads = 0
		override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
			reads++
			return super.read(buffer, offset, length)
		}
	}

	private class ControlledContext(
		private val logSink: LambdaLogger = FixtureContext().getLogger(),
		private val remaining: () -> Int,
	) : Context by FixtureContext() {
		override fun getRemainingTimeInMillis() = remaining()
		override fun getLogger() = logSink
	}

	private class CapturingLogger : LambdaLogger {
		val messages = ArrayList<String>()
		override fun log(message: String) { messages.add(message) }
		override fun log(message: ByteArray) { messages.add(message.toString(UTF_8)) }
	}

	private class FixtureContext : Context {
		override fun getAwsRequestId() = "fixture-request-322"
		override fun getLogGroupName() = "fixture-log-group"
		override fun getLogStreamName() = "fixture-log-stream"
		override fun getFunctionName() = "fixture-pre-signup"
		override fun getFunctionVersion() = "fixture-version"
		override fun getInvokedFunctionArn() = "arn:aws:lambda:us-east-1:000000000000:function:fixture-pre-signup"
		override fun getIdentity(): CognitoIdentity? = null
		override fun getClientContext(): ClientContext? = null
		override fun getRemainingTimeInMillis() = 5_000
		override fun getMemoryLimitInMB() = 1_024
		override fun getLogger(): LambdaLogger = object : LambdaLogger {
			override fun log(message: String) = Unit
			override fun log(message: ByteArray) = Unit
		}
	}
}
