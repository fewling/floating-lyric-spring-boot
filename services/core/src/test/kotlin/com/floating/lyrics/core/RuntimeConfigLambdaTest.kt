package com.floating.lyrics.core

import com.amazonaws.services.lambda.runtime.ClientContext
import com.amazonaws.services.lambda.runtime.CognitoIdentity
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class RuntimeConfigLambdaTest {

    @Test
    fun `HTTP API v2 event reaches the real Spring configuration read`() {
        val previousProfile = System.getProperty("spring.profiles.active")
        val previousFile = System.getProperty("local.runtime-config-file")
        val fixtureRoot = Files.createDirectories(Path.of("build", "local-runtime-config-tests"))
        val fixture = Files.createTempDirectory(fixtureRoot, "lambda-polling-").resolve("config.json").toAbsolutePath()
        val original = checkNotNull(javaClass.getResourceAsStream("/local/runtime-config.json"))
            .use { it.readAllBytes().toString(Charsets.UTF_8) }
        Files.writeString(fixture, original)
        try {
            System.setProperty("spring.profiles.active", "local-fixture")
            System.setProperty("local.runtime-config-file", fixture.toString())
            // AWS loads the public no-argument entry point by name too. No internal
            // collaborator or adapter is mocked in this local invocation.
            val handler = Class.forName("com.floating.lyrics.core.lambda.StreamLambdaHandler")
                .getConstructor().newInstance() as RequestStreamHandler
            val mapper = JsonMapper.builder().build()
            fun invoke(condition: String? = null): JsonNode {
                val event = checkNotNull(javaClass.getResourceAsStream("/events/http-api-v2-config-read.json"))
                    .use { mapper.readTree(it) }
                if (condition != null) (event.get("headers") as ObjectNode).put("if-none-match", condition)
                val output = ByteArrayOutputStream()
                mapper.writeValueAsBytes(event).inputStream().use {
                    handler.handleRequest(it, output, SyntheticLambdaContext())
                }
                return mapper.readTree(output.toByteArray())
            }
            fun header(response: JsonNode, name: String): String? = response.get("headers")?.properties()
                ?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.stringValue()

            val response = invoke()
            assertEquals(200, response.get("statusCode").intValue())
            val validator = checkNotNull(header(response, "ETag"))
            assertEquals("300", header(response, "Configuration-Refresh-After"))
            assertEquals("no-cache", header(response, "Cache-Control"))
            val body = mapper.readTree(response.get("body").stringValue())
            assertEquals("local-synthetic-v1", body.get("revision").stringValue())
            assertFalse(body.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())

            Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":60,"))
            val faster = invoke()
            assertEquals(200, faster.get("statusCode").intValue())
            assertEquals("60", header(faster, "Configuration-Refresh-After"))
            assertEquals(validator, header(faster, "ETag"))
            assertEquals(response.get("body").stringValue(), faster.get("body").stringValue())
            assertFalse(mapper.readTree(faster.get("body").stringValue()).has("pollAfterSeconds"))
            for (condition in listOf(validator, "W/$validator", "\"different\", W/$validator", "*")) {
                val conditional = invoke(condition)
                assertEquals(304, conditional.get("statusCode").intValue(), condition)
                assertEquals(validator, header(conditional, "ETag"), condition)
                assertEquals("no-cache", header(conditional, "Cache-Control"), condition)
                assertEquals("60", header(conditional, "Configuration-Refresh-After"), condition)
                val conditionalBody = conditional.get("body")
                assertTrue(conditionalBody == null || conditionalBody.isNull || conditionalBody.stringValue().isEmpty())
            }
            for (invalid in listOf(
                original.replaceFirst("{", "{\"pollAfterSeconds\":null,"),
                original.replaceFirst("{", "{\"pollAfterSeconds\":60,")
                    .replace("\"isAiTranslatorEnabled\": false", "\"isAiTranslatorEnabled\": null"),
            )) {
                Files.writeString(fixture, invalid)
                for (condition in listOf(validator, "*")) {
                    val rejected = invoke(condition)
                    assertEquals(503, rejected.get("statusCode").intValue())
                    assertEquals(null, header(rejected, "ETag"))
                    assertEquals(null, header(rejected, "Configuration-Refresh-After"))
                    assertEquals("POLICY_UNAVAILABLE", mapper.readTree(rejected.get("body").stringValue()).get("code").stringValue())
                }
            }
            Files.writeString(fixture, original.replaceFirst("{", "{\"pollAfterSeconds\":30,"))
            val recovered = invoke(validator)
            assertEquals(304, recovered.get("statusCode").intValue())
            assertEquals("30", header(recovered, "Configuration-Refresh-After"))
            assertEquals(validator, header(recovered, "ETag"))
        } finally {
            if (previousProfile == null) {
                System.clearProperty("spring.profiles.active")
            } else {
                System.setProperty("spring.profiles.active", previousProfile)
            }
            if (previousFile == null) {
                System.clearProperty("local.runtime-config-file")
            } else {
                System.setProperty("local.runtime-config-file", previousFile)
            }
        }
    }
}

/** Local invocation metadata only; never evidence of a deployed AWS request. */
private class SyntheticLambdaContext : Context {
    override fun getAwsRequestId() = "local-synthetic-request"
    override fun getLogGroupName() = "local-only"
    override fun getLogStreamName() = "local-only"
    override fun getFunctionName() = "local-configuration"
    override fun getFunctionVersion() = "local"
    override fun getInvokedFunctionArn() = "arn:aws:lambda:us-east-1:000000000000:function:local-only"
    override fun getIdentity(): CognitoIdentity? = null
    override fun getClientContext(): ClientContext? = null
    override fun getRemainingTimeInMillis() = 30_000
    override fun getMemoryLimitInMB() = 1024
    override fun getLogger(): LambdaLogger = object : LambdaLogger {
        override fun log(message: String) = System.err.print(message)
        override fun log(message: ByteArray) = System.err.write(message)
    }
}
