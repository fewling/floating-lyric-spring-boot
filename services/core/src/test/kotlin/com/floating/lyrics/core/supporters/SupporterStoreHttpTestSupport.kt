package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.dynamodb.model.TableStatus
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Fixed real-store test plumbing only; each scenario owns its fixture/context lifecycle. */
internal object SupporterStoreHttpTestSupport {
    const val inboxTable = "synthetic-supporters-inbox"
    const val catalogTable = "synthetic-supporters-catalog"
    const val namespace = "synthetic#supporters#v1"
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

    fun createTables(endpoint: URI) {
        LocalSupporterDynamoClient.connect(endpoint).use { setup ->
            createTable(setup, inboxTable)
            createTable(setup, catalogTable)
            assertEquals(setOf(inboxTable, catalogTable), setup.listTables().tableNames().toSet(),
                "The setup must reach the actual owned local database, not a mocked SDK.")
        }
    }

    fun startApplication(endpoint: URI): ConfigurableApplicationContext =
        SpringApplicationBuilder(CoreApplication::class.java).run(
            "--server.port=0", "--server.address=127.0.0.1",
            "--spring.profiles.active=local-supporter-store",
            "--local.supporters-store.endpoint=$endpoint",
            "--local.supporters-store.inbox-table=$inboxTable",
            "--local.supporters-store.catalog-table=$catalogTable",
            "--local.supporters-store.namespace=$namespace",
        )

    fun publicPage(context: ConfigurableApplicationContext): HttpResponse<String> {
        val port = checkNotNull((context as ServletWebServerApplicationContext).webServer).port
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/supporters?limit=100"))
            .timeout(Duration.ofSeconds(5)).header("Cache-Control", "no-cache").GET().build()
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
            client.send(request, HttpResponse.BodyHandlers.ofString()).also { response ->
                assertEquals(200, response.statusCode())
                val body = json.readTree(response.body())
                assertEquals(1, body.get("schemaVersion").intValue())
                assertTrue(body.get("nextCursor").isNull)
                assertTrue(Regex("[0-9a-f]{64}").matches(body.get("revision").stringValue()))
                assertTrue(Regex("\"[0-9a-f]{64}\"").matches(response.headers().firstValue("ETag").orElseThrow()))
            }
        }
    }

    private fun createTable(client: DynamoDbClient, table: String) {
        client.createTable(CreateTableRequest.builder().tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
            .attributeDefinitions(
                AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build(),
            ).keySchema(
                KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build(),
            ).build())
        assertEquals(TableStatus.ACTIVE, client.describeTable { it.tableName(table) }.table().tableStatus())
    }
}
