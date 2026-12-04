package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import tools.jackson.databind.json.JsonMapper

/** First activation tracer: seeded local pointer is fixture setup, not an operator release proof. */
@Tag("local-dynamodb")
class RuntimeConfigActivationHttpTest {
    @Test
    fun `a verified artifact selected by the local active pointer is served through normal config HTTP`() {
        val artifactBytes = checkNotNull(javaClass.getResourceAsStream("/local-config-activation/artifact-a.json"))
            .use { it.readAllBytes() }
        assertEquals(artifactASha256, sha256(artifactBytes), "Use the exact independently verified artifact A resource.")
        val json = JsonMapper.builder().build()

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            val evidence = Files.createDirectory(database.artifacts.resolve("runtime-config-activation-first-tracer"))
            val servingDirectory = Files.createDirectory(evidence.resolve("immutable-artifacts")).toRealPath()
            val artifact = servingDirectory.resolve("$artifactASha256.json")
            Files.write(artifact, artifactBytes, CREATE_NEW)
            assertEquals(artifactASha256, sha256(Files.readAllBytes(artifact)))

            val key = mapOf("pk" to string(configNamespace), "sk" to string("active"))
            val pointer = key + mapOf(
                "kind" to string("runtime-config-active-v1"),
                "generation" to AttributeValue.builder().n("1").build(),
                "operationId" to string("seed-artifact-a"),
                "artifactSha256" to string(artifactASha256),
                "schemaSha256" to string(schemaSha256),
                "sourceCommit" to string(sourceCommitA),
                "schemaCommit" to string(schemaCommit),
            )
            LocalSupporterDynamoClient.connect(database.endpoint).use { sdk ->
                sdk.putItem(PutItemRequest.builder().tableName(catalogTable).item(pointer)
                    .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)").build())
                val observed = sdk.getItem(GetItemRequest.builder().tableName(catalogTable)
                    .key(key).consistentRead(true).build())
                // Preserve the complete actual SDK response representation, not a reconstructed/fake item.
                Files.writeString(evidence.resolve("pointer-get-item-sdk.txt"), observed.toString() + "\n", CREATE_NEW)
                assertEquals(200, observed.sdkHttpResponse().statusCode())
                assertEquals(pointer, observed.item(), "The exact disjoint active pointer must exist in the real database.")
                println("CONFIG_ACTIVATION_POINTER_CONFIRMED endpoint=${database.endpoint} table=$catalogTable " +
                    "evidence=${evidence.resolve("pointer-get-item-sdk.txt")}")
            }

            SpringApplicationBuilder(CoreApplication::class.java).run(
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=${database.endpoint}",
                "--local.supporters-store.inbox-table=$inboxTable",
                "--local.supporters-store.catalog-table=$catalogTable",
                "--local.supporters-store.namespace=$namespace",
                "--local.runtime-config-store.endpoint=${database.endpoint}",
                "--local.runtime-config-store.table=$catalogTable",
                "--local.runtime-config-store.namespace=$configNamespace",
                "--local.runtime-config-store.artifact-directory=$servingDirectory",
                "--local.runtime-config-store.schema-sha256=$schemaSha256",
            ).use { context ->
                context.getBean(SharedSupporterStore::class.java).initializeSynthetic(writerEpoch = 1)
                val supporters = publicPage(context)
                assertEquals(0, json.readTree(supporters.body()).get("items").size(),
                    "A configuration pointer must not enter the disjoint supporter projection.")
                val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
                val endpoint = URI("http://127.0.0.1:$port/v1/config")
                println("CONFIG_ACTIVATION_HTTP_READY endpoint=$endpoint supportersStatus=${supporters.statusCode()}")
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                    fun read(condition: String? = null): HttpResponse<ByteArray> {
                        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).GET()
                        if (condition != null) request.header("If-None-Match", condition)
                        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                    }
                    fun saveResponse(label: String, response: HttpResponse<ByteArray>) {
                        val body = evidence.resolve("$label-body.bin")
                        Files.write(body, response.body(), CREATE_NEW)
                        Files.writeString(evidence.resolve("$label.json"), json.writeValueAsString(mapOf(
                            "url" to endpoint.toString(), "status" to response.statusCode(),
                            "headers" to response.headers().map(), "actualBody" to body.toString(),
                            "actualBodySha256" to sha256(response.body()),
                        )) + "\n", CREATE_NEW)
                    }

                    val response = read()
                    saveResponse("config-http-first", response)
                    // Intended behavioral RED on the unchanged reader is actual HTTP503 here, after both checkpoints.
                    assertEquals(200, response.statusCode(), "An exact local active pointer must select artifact A.")
                    val policy = json.readTree(response.body())
                    assertEquals(1, policy.get("schemaVersion").intValue())
                    assertEquals("synthetic-release-a", policy.get("revision").stringValue())
                    assertFalse(policy.get("featureFlag").get("isAiTranslatorEnabled").booleanValue())
                    assertFalse(policy.get("featureFlag").get("isLyricChoreographyEnabled").booleanValue())
                    assertEquals(0, policy.get("featureFlag").get("aiTranslatorProviders").size())
                    assertFalse(policy.has("source"))
                    assertFalse(policy.has("schema"))
                    assertFalse(policy.has("configurationBase64"))
                    assertFalse(policy.has("pollAfterSeconds"))
                    assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElseThrow())
                    assertEquals("30", response.headers().firstValue("Configuration-Refresh-After").orElseThrow())
                    val validator = response.headers().firstValue("ETag").orElseThrow()
                    assertTrue(Regex("\"[0-9a-f]{64}\"").matches(validator))

                    val conditional = read(validator)
                    saveResponse("config-http-conditional", conditional)
                    assertEquals(304, conditional.statusCode())
                    assertEquals(0, conditional.body().size)
                    assertEquals(validator, conditional.headers().firstValue("ETag").orElseThrow())
                    assertEquals("30", conditional.headers().firstValue("Configuration-Refresh-After").orElseThrow())
                }
            }
        }
    }

    private fun string(value: String): AttributeValue = AttributeValue.builder().s(value).build()

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val configNamespace = "synthetic-config-activation-317#config#v1"
        const val artifactASha256 = "837e34eecdf29a70b64cd5eeda3a176f2ee7bdfa85dde1d9d84a320b9e9b063c"
        const val schemaSha256 = "17b4e7f8f397ecd97d76c166642b378b4eeed0a8793556b7f0522beb03b04075"
        const val sourceCommitA = "2ce3dc613e4fd18ee27cfda5eaf51dcf9bb5d290"
        const val schemaCommit = "6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4"
    }
}
