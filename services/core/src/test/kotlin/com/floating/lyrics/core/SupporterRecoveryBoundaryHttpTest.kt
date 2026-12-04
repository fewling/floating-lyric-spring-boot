package com.floating.lyrics.core

import com.floating.lyrics.core.supporters.DynamoSupporterRecoveryJournal
import com.floating.lyrics.core.supporters.DynamoSupporterStore
import com.floating.lyrics.core.supporters.LocalDynamoFixture
import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import com.floating.lyrics.core.supporters.SupporterDynamoSettings
import com.floating.lyrics.core.supporters.SupporterEventKey
import com.floating.lyrics.core.supporters.SupporterPlatform
import com.floating.lyrics.core.supporters.SupporterReceiptState
import com.floating.lyrics.core.supporters.SupporterRecoveryCoordinator
import com.floating.lyrics.core.supporters.SupportersUnavailableException
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.catalogTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.createTables
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.inboxTable
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.namespace
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.publicPage
import com.floating.lyrics.core.supporters.SupporterStoreHttpTestSupport.startApplication
import com.floating.lyrics.core.supporters.SyntheticMappedSupporterEvent
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactGetItemsResponse
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse
import software.amazon.awssdk.services.dynamodb.model.Update
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse
import tools.jackson.databind.json.JsonMapper

/** Real bounded Unicode identity and explicitly scoped synthetic metadata-corruption checks. */
@Tag("local-dynamodb")
class SupporterRecoveryBoundaryHttpTest {
    @Test
    fun `the maximal encoded Unicode event key recovers unchanged while the adjacent overbound key sends no request`() {
        // Original event#afdian# prefix is13 bytes. 758 source bytes encode to
        // 1011 unpadded Base64URL bytes, exactly filling the existing1024 bound.
        // This is an encoded-key boundary, not a new Unicode character limit.
        val id = "雪".repeat(252) + "é"
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, id)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray(Charsets.UTF_8))
        assertEquals(758, id.toByteArray(Charsets.UTF_8).size)
        assertEquals(1011, encoded.length)
        assertEquals(1024, ("event#afdian#$encoded").toByteArray(Charsets.UTF_8).size)
        assertEquals(1024, ("retry#afdian#$encoded").toByteArray(Charsets.UTF_8).size)
        val overbound = SupporterEventKey(SupporterPlatform.AFDIAN, id + "x")
        val overEncoded = Base64.getUrlEncoder().withoutPadding().encodeToString(overbound.eventId.toByteArray(Charsets.UTF_8))
        assertEquals(759, overbound.eventId.toByteArray(Charsets.UTF_8).size)
        assertEquals(1025, ("event#afdian#$overEncoded").toByteArray(Charsets.UTF_8).size)
        val raw = """{"synthetic":true,"privatePayment":"unicode-boundary-private"}""".toByteArray(Charsets.UTF_8)
        val recognition = """{"platform":"afdian","userId":"unicode-boundary-recognition","tier":"Synthetic Unicode key supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}"""
        val event = SyntheticMappedSupporterEvent(key, raw, recognition, expectedRecognitionVersion = 0)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val clock = Clock.fixed(Instant.parse("2026-12-04T08:00:00Z"), ZoneOffset.UTC)

        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val sdk = BoundaryCountingClient(LocalSupporterDynamoClient.connect(database.endpoint))
                DynamoSupporterStore(sdk, settings).use { events ->
                    events.initializeSynthetic(writerEpoch = 1)
                    val received = events.receive(event)
                    assertEquals(key, received.key)
                    assertEquals("bcbf94014dce0db3e16215eb8e05c1437c14cbb3ce4edb771ed531a0fad5f818", received.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.RECEIVED, received.state)
                    assertEquals(received, events.receipt(key))
                    assertEquals(0, json.readTree(publicPage(context).body()).get("items").size())
                    val journal = DynamoSupporterRecoveryJournal(sdk, settings)
                    val applied = SupporterRecoveryCoordinator(events, journal, clock).recover(key, expectedWriterEpoch = 1)
                    assertEquals("APPLIED", applied.state.name)
                    assertEquals(1L, applied.attemptCount)
                    assertEquals(key, applied.receipt.key, "Exact Unicode identity must not be normalized or repaired.")
                    assertEquals(received.rawPayloadSha256, applied.receipt.rawPayloadSha256)
                    assertEquals(1L, applied.receipt.recognitionVersion)
                    assertEquals(1L, applied.receipt.catalogVersion)
                    assertEquals(applied.receipt, events.receipt(key))
                    assertEquals(received, events.receive(event))
                    val published = publicPage(context)
                    val items = json.readTree(published.body()).get("items")
                    assertEquals(1, items.size())
                    assertEquals(json.readTree(recognition), items.get(0))
                    assertBoundaryPrivacy(published.body())
                    assertFalse(published.body().contains(id))
                    assertFalse(published.body().contains(encoded))

                    // The adjacent invalid receive must fail at the original
                    // validator, before any SDK request or recovery persistence.
                    val callsBefore = sdk.requests.get()
                    assertThrows(SupportersUnavailableException::class.java) {
                        events.receive(SyntheticMappedSupporterEvent(overbound, raw, recognition, expectedRecognitionVersion = 0))
                    }
                    assertEquals(callsBefore, sdk.requests.get(), "Overbound input must not reach the real SDK at all.")
                    assertEquals(applied.receipt, events.receipt(key))
                    val duplicate = SupporterRecoveryCoordinator(events, journal, clock).recover(key, expectedWriterEpoch = 1)
                    assertEquals("APPLIED", duplicate.state.name)
                    assertEquals(1L, duplicate.attemptCount)
                    assertEquals(applied.receipt, duplicate.receipt)
                    val repeated = publicPage(context)
                    assertEquals(published.body(), repeated.body())
                    assertEquals(published.headers().firstValue("ETag"), repeated.headers().firstValue("ETag"))
                }
            }
        }
    }

    @Test
    fun `one unexpected private recovery-head attribute fails closed without writes repair publication or disclosure`() {
        val key = SupporterEventKey(SupporterPlatform.AFDIAN, "malformed-recovery-boundary-event-001")
        val event = SyntheticMappedSupporterEvent(key,
            """{"synthetic":true,"privatePayment":"malformed-boundary-private"}""".toByteArray(Charsets.UTF_8),
            """{"platform":"afdian","userId":"malformed-boundary-recognition","tier":"Synthetic metadata supporter","rank":30,"supporterSince":"2024-01-02T03:04:05.123456Z","lastSupportAt":"2026-11-20T08:09:10Z","active":false,"displayName":null,"avatarUrl":null}""",
            expectedRecognitionVersion = 0)
        val settings = SupporterDynamoSettings(inboxTable, catalogTable, namespace)
        val at = Instant.parse("2026-12-04T08:10:00Z")
        LocalDynamoFixture.start(LocalDynamoFixture.availablePort()).use { database ->
            createTables(database.endpoint)
            startApplication(database.endpoint).use { context ->
                val sdk = BoundaryCountingClient(LocalSupporterDynamoClient.connect(database.endpoint))
                DynamoSupporterStore(sdk, settings).use { events ->
                    events.initializeSynthetic(writerEpoch = 1)
                    val received = events.receive(event)
                    assertEquals("1853903c665dc1fc7a09c01523299a3faaff8abd4d067663e147ba0ccf60d9d6", received.rawPayloadSha256)
                    assertEquals(SupporterReceiptState.RECEIVED, received.state)
                    val journal = DynamoSupporterRecoveryJournal(sdk, settings)
                    val admitted = journal.admit(received, expectedWriterEpoch = 1, now = at)
                    assertTrue(admitted.owned)
                    assertEquals("RUNNING", admitted.snapshot.state.name)
                    assertEquals(1L, admitted.snapshot.attemptCount)
                    assertEquals(admitted.snapshot, journal.read(received), "Corruption starts from a real validated durable admission.")
                    val empty = publicPage(context)
                    assertEquals(0, json.readTree(empty.body()).get("items").size())

                    // Explicit test-only corruption: one attribute on this exact
                    // owned head, not the event/run/attempt or publication data.
                    val headKey = mapOf("pk" to attribute(namespace), "sk" to attribute("retry#afdian#" +
                        Base64.getUrlEncoder().withoutPadding().encodeToString(key.eventId.toByteArray(Charsets.UTF_8))))
                    val readHead = GetItemRequest.builder().tableName(inboxTable).key(headKey).consistentRead(true).build()
                    val before = sdk.getItem(readHead).item()
                    assertEquals("supporter-recovery-head-v1", before.getValue("kind").s())
                    assertFalse(before.containsKey(unexpectedAttribute))
                    sdk.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(
                        TransactWriteItem.builder().update(Update.builder().tableName(inboxTable).key(headKey)
                            .updateExpression("SET #unexpected = :private")
                            .conditionExpression("#kind = :kind AND #platform = :platform AND #event = :event AND #digest = :digest AND #state = :running AND #revision = :revision AND attribute_not_exists(#unexpected)")
                            .expressionAttributeNames(mapOf("#unexpected" to unexpectedAttribute, "#kind" to "kind",
                                "#platform" to "platform", "#event" to "eventId", "#digest" to "rawPayloadSha256",
                                "#state" to "state", "#revision" to "revision"))
                            .expressionAttributeValues(mapOf(":private" to attribute(privateSentinel),
                                ":kind" to attribute("supporter-recovery-head-v1"), ":platform" to attribute("afdian"),
                                ":event" to attribute(key.eventId), ":digest" to attribute(received.rawPayloadSha256),
                                ":running" to attribute("RUNNING"), ":revision" to AttributeValue.builder()
                                    .n(admitted.snapshot.revision.toString()).build())).build()).build(),
                    ).build())
                    val corrupt = sdk.getItem(readHead).item()
                    assertEquals(before.size + 1, corrupt.size)
                    assertTrue(corrupt.filterKeys { it != unexpectedAttribute } == before,
                        "Only the labelled unexpected attribute may have changed.")
                    assertEquals(privateSentinel, corrupt.getValue(unexpectedAttribute).s())

                    val coordinator = SupporterRecoveryCoordinator(events, journal, Clock.fixed(at, ZoneOffset.UTC))
                    val writesBefore = sdk.writes.get()
                    val inspectFailure = assertThrows(SupportersUnavailableException::class.java) { coordinator.inspect(key) }
                    val recoverFailure = assertThrows(SupportersUnavailableException::class.java) {
                        coordinator.recover(key, expectedWriterEpoch = 1)
                    }
                    for (failure in listOf(inspectFailure, recoverFailure)) {
                        assertFalse((failure.message.orEmpty() + failure.toString()).contains(privateSentinel),
                            "Rejected metadata must not be echoed in the operator-facing exception.")
                    }
                    assertEquals(writesBefore, sdk.writes.get(), "Inspect/recover must not repair or mutate malformed metadata.")
                    assertTrue(corrupt == sdk.getItem(readHead).item(), "Malformed head must remain unchanged, not silently repaired.")
                    assertEquals(received, events.receipt(key))
                    assertNull(events.receipt(key)?.recognitionVersion)
                    assertNull(events.receipt(key)?.catalogVersion)
                    val rejected = publicPage(context)
                    assertEquals(empty.body(), rejected.body())
                    assertEquals(empty.headers().firstValue("ETag"), rejected.headers().firstValue("ETag"))
                    assertBoundaryPrivacy(rejected.body())
                    assertEquals(received, events.receive(event), "The untouched original declaration still replays exactly.")
                }
            }
        }
    }

    /** Real SDK returns only; counts make invalid input and read-only rejection observable. */
    private class BoundaryCountingClient(private val delegate: DynamoDbClient) : DynamoDbClient by delegate {
        val requests = AtomicInteger()
        val writes = AtomicInteger()
        override fun putItem(request: PutItemRequest): PutItemResponse {
            requests.incrementAndGet(); writes.incrementAndGet(); return delegate.putItem(request)
        }
        override fun getItem(request: GetItemRequest): GetItemResponse {
            requests.incrementAndGet(); return delegate.getItem(request)
        }
        override fun updateItem(request: UpdateItemRequest): UpdateItemResponse {
            requests.incrementAndGet(); writes.incrementAndGet(); return delegate.updateItem(request)
        }
        override fun transactGetItems(request: TransactGetItemsRequest): TransactGetItemsResponse {
            requests.incrementAndGet(); return delegate.transactGetItems(request)
        }
        override fun transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse {
            requests.incrementAndGet(); writes.incrementAndGet(); return delegate.transactWriteItems(request)
        }
        override fun close() = delegate.close()
    }

    private fun assertBoundaryPrivacy(text: String) {
        for (private in listOf("unicode-boundary-private", "malformed-boundary-private", privateSentinel, unexpectedAttribute,
            "malformed-recovery-boundary-event-001", "privatePayment", "rawPayload", "mappingDeclaration",
            "recognitionVersion", "catalogVersion", "writerEpoch", "\"attemptCount\"", "\"attemptId\"", "\"runId\"")) {
            assertFalse(text.contains(private), "Public response leaked private event/recovery metadata.")
        }
    }

    companion object {
        private const val unexpectedAttribute = "syntheticUnexpectedPrivate"
        private const val privateSentinel = "SYNTHETIC-PRIVATE-METADATA-DO-NOT-ECHO"
        private val json = JsonMapper.builder().build()
        private fun attribute(value: String): AttributeValue = AttributeValue.builder().s(value).build()
    }
}
