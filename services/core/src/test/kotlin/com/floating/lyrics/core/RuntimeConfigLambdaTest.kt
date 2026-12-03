package com.floating.lyrics.core

import com.amazonaws.services.lambda.runtime.ClientContext
import com.amazonaws.services.lambda.runtime.CognitoIdentity
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class RuntimeConfigLambdaTest {

    @Test
    fun `HTTP API v2 event reaches the real Spring configuration read`() {
        val previousProfile = System.getProperty("spring.profiles.active")
        try {
            System.setProperty("spring.profiles.active", "local-fixture")
            // AWS loads the public no-argument entry point by name too. No internal
            // collaborator or adapter is mocked in this local invocation.
            val handler = Class.forName("com.floating.lyrics.core.lambda.StreamLambdaHandler")
                .getConstructor().newInstance() as RequestStreamHandler
            val output = ByteArrayOutputStream()
            checkNotNull(javaClass.getResourceAsStream("/events/http-api-v2-config-read.json")).use {
                handler.handleRequest(it, output, SyntheticLambdaContext())
            }
            val mapper = JsonMapper.builder().build()
            val response = mapper.readTree(output.toByteArray())
            assertEquals(200, response.get("statusCode").intValue())
            val validator = response.get("headers").properties()
                .first { it.key.equals("ETag", ignoreCase = true) }.value.stringValue()
            val body = mapper.readTree(response.get("body").stringValue())
            assertEquals("local-synthetic-v1", body.get("revision").stringValue())
            assertFalse(body.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())

            val event = checkNotNull(javaClass.getResourceAsStream("/events/http-api-v2-config-read.json"))
                .use { mapper.readTree(it) }
            (event.get("headers") as ObjectNode).put("if-none-match", "W/$validator")
            val conditionalOutput = ByteArrayOutputStream()
            mapper.writeValueAsBytes(event).inputStream().use {
                handler.handleRequest(it, conditionalOutput, SyntheticLambdaContext())
            }
            val conditional = mapper.readTree(conditionalOutput.toByteArray())
            assertEquals(304, conditional.get("statusCode").intValue())
            assertEquals(validator, conditional.get("headers").properties()
                .first { it.key.equals("ETag", ignoreCase = true) }.value.stringValue())
            val conditionalBody = conditional.get("body")
            assertTrue(conditionalBody == null || conditionalBody.isNull || conditionalBody.stringValue().isEmpty())
        } finally {
            if (previousProfile == null) {
                System.clearProperty("spring.profiles.active")
            } else {
                System.setProperty("spring.profiles.active", previousProfile)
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
