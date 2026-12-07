package com.floating.lyrics.core.supporters

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Phaser
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Test-only Afdian wire fault. No production client/journal hook, fabricated commit or response. */
internal class LocalAfdianHandoffAckProxy(
    upstream: URI,
    private val inboxTable: String,
    private val catalogTable: String,
    private val namespace: String,
    private val backoff: SupporterVerificationSnapshot,
    private val evidence: Path,
) : AutoCloseable {
    data class Event(val sequence: Int, val kind: String, val monotonicNanos: Long, val utc: String)
    data class Snapshot(
        val observedHandoffs: Int,
        val forwardedHandoffs: Int,
        val committedHandoffs: Int,
        val withheldAcknowledgements: Int,
        val handoffDownstreamBytes: Int,
        val blockedVerificationHeadReads: Int,
        val forwardedOrdinaryRequests: Int,
        val successfulOrdinaryResponses: Int,
        val catalogWriteActions: Int,
        val restoredRequests: Int,
        val successfulRestoredResponses: Int,
        val handoffRequestBody: Path?,
        val handoffUpstreamResponse: Path?,
        val blockedReadbackBody: Path?,
        val verifiedRunId: String?,
        val verifiedAttemptId: String?,
        val events: List<Event>,
    )

    private enum class State { ARMED, HANDOFF_IN_FLIGHT, ACK_HELD, READBACK_BLOCKED, RESTORED, CLOSED }
    private enum class Route { ORDINARY, HANDOFF, BLOCK_VERIFICATION_HEAD, RESTORED }
    private data class Request(val number: Int, val header: ByteArray, val body: ByteArray,
        val target: String, val document: JsonNode) {
        val raw: ByteArray get() = header + body
    }
    private data class Response(val statusLine: String, val status: Int, val headers: Map<String, List<String>>,
        val body: ByteArray, val wire: ByteArray)

    private val owner = UUID.randomUUID().toString()
    private val encodedEvent = Base64.getUrlEncoder().withoutPadding().encodeToString(backoff.key.eventId.toByteArray(UTF_8))
    private val eventSort = "event#afdian#$encodedEvent"
    private val headSort = "verify#afdian#$encodedEvent"
    private val closed = AtomicBoolean()
    private val firstWorkerFinished = AtomicBoolean()
    private val deferRestoredEvidenceForce = AtomicBoolean()
    private val deferredEvidence = ConcurrentHashMap.newKeySet<Path>()
    private val evidenceFlushes = mutableListOf<Map<String, Any>>()
    private val problem = AtomicReference<String?>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val upstreamChannels = ConcurrentHashMap.newKeySet<SocketChannel>()
    private val holdReleased = CountDownLatch(1)
    private val heldClosed = CountDownLatch(1)
    private val inFlight = Phaser(1)
    private val stateLock = Any()
    private val eventLock = Any()
    private val events = mutableListOf<Event>()
    private val requestNumbers = AtomicInteger()
    private val workerNumbers = AtomicInteger()
    private var state = State.ARMED
    private var observedHandoffs = 0
    private var forwardedHandoffs = 0
    private var committedHandoffs = 0
    private var withheldAcknowledgements = 0
    private var handoffDownstreamBytes = 0
    private var blockedVerificationHeadReads = 0
    private var forwardedOrdinaryRequests = 0
    private var successfulOrdinaryResponses = 0
    private var catalogWriteActions = 0
    private var restoredRequests = 0
    private var successfulRestoredResponses = 0
    private var handoffRequestBody: Path? = null
    private var handoffUpstreamResponse: Path? = null
    private var blockedReadbackBody: Path? = null
    private var verifiedRunId: String? = null
    private var verifiedAttemptId: String? = null
    private val upstreamAddress: InetSocketAddress
    private val listener = ServerSocket()
    private val workers = ThreadPoolExecutor(2, 2, 0, MILLISECONDS, ArrayBlockingQueue<Runnable>(2), { task ->
        Thread(task, "afdian-ack-$owner-worker-${workerNumbers.incrementAndGet()}").apply { isDaemon = false }
    }, ThreadPoolExecutor.AbortPolicy())
    private val acceptor: Thread
    val endpoint: URI

    init {
        try {
            require(upstream.scheme == "http" && upstream.host == "127.0.0.1" && upstream.port in 1..65535 &&
                upstream.rawAuthority == "127.0.0.1:${upstream.port}" && upstream.rawPath in setOf("", "/") &&
                upstream.rawQuery == null && upstream.rawFragment == null && upstream.rawUserInfo == null)
            require(evidence.isAbsolute && evidence == evidence.toRealPath() &&
                Files.isDirectory(evidence, NOFOLLOW_LINKS) && !Files.isSymbolicLink(evidence))
            require(Files.list(evidence).use { it.findAny().isEmpty })
            require(inboxTable != catalogTable && namespace == AfdianDurableHintOracle.namespace)
            require(backoff.key == SupporterEventKey(SupporterPlatform.AFDIAN, AfdianDurableHintOracle.targetEvent) &&
                backoff.rawPayloadSha256 == AfdianDurableHintOracle.targetDigest &&
                backoff.state == SupporterVerificationState.BACKOFF && backoff.attemptCount == 1L &&
                backoff.revision == 2L && backoff.attemptId != null)
            val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            upstreamAddress = InetSocketAddress(address, upstream.port)
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(address, 0), 2)
            endpoint = URI("http://127.0.0.1:${listener.localPort}")
            record("proxy-ready", mapOf("owner" to owner, "pid" to ProcessHandle.current().pid(),
                "endpoint" to endpoint.toString(), "upstream" to upstream.toString(), "eventId" to backoff.key.eventId,
                "rawPayloadSha256" to backoff.rawPayloadSha256, "verifiedRunId" to backoff.runId,
                "healthyUpstreamDeadlineMillis" to 2000, "headerCapBytes" to headerCap,
                "bodyCapBytes" to bodyCap, "maxRequests" to maxRequests,
                "downstreamByteAccounting" to "ALL_APPLICATION_WRITES_TO_EACH_RETAINED_DOWNSTREAM_SOCKET",
                "qualification" to "TEST_OWNED_LOCAL_WIRE_LOSS_NOT_PROCESS_OR_DATABASE_CRASH"))
            acceptor = Thread({ acceptLoop() }, "afdian-ack-$owner-acceptor").apply { isDaemon = false; start() }
        } catch (failure: Throwable) {
            runCatching { listener.close() }
            workers.shutdownNow()
            throw failure
        }
    }

    /** The caller invokes this only after the original normal helper returned and sealed its child receipt. */
    fun firstWorkerFinished() {
        assertHealthy()
        synchronized(stateLock) {
            check(state == State.READBACK_BLOCKED && blockedVerificationHeadReads == 1)
            check(firstWorkerFinished.compareAndSet(false, true))
            record("first-worker-finished")
        }
        // Unlike the config-specific proxy, observing readback does not release the held ACK.
        holdReleased.countDown()
    }

    fun restore() {
        check(firstWorkerFinished.get() && heldClosed.await(5, SECONDS)) { "Original child must finish before restoration." }
        assertHealthy()
        synchronized(stateLock) {
            check(state == State.READBACK_BLOCKED && blockedVerificationHeadReads == 1)
            check(observedHandoffs == 1 && forwardedHandoffs == 1 && committedHandoffs == 1 && withheldAcknowledgements == 1)
            check(handoffDownstreamBytes == 0 && catalogWriteActions == 0)
            state = State.RESTORED
            // Keep filesystem durability work out of healthy SDK/CLI transit, not out of the proof.
            deferRestoredEvidenceForce.set(true)
            record("forwarding-restored")
        }
    }

    fun assertHealthy() {
        check(problem.get() == null) { "Afdian ACK fixture failure is not product uncertainty: ${problem.get()}; evidence=$evidence" }
    }

    fun awaitIdle() {
        val phase = inFlight.arrive()
        inFlight.awaitAdvanceInterruptibly(phase, 5, SECONDS)
        check(clients.isEmpty() && upstreamChannels.isEmpty()) { "Owned Afdian proxy exchanges remain active." }
    }

    fun snapshot(label: String): Snapshot {
        require(Regex("[a-z0-9-]{1,24}").matches(label))
        val result = synchronized(stateLock) {
            Snapshot(observedHandoffs, forwardedHandoffs, committedHandoffs, withheldAcknowledgements,
                handoffDownstreamBytes, blockedVerificationHeadReads, forwardedOrdinaryRequests,
                successfulOrdinaryResponses, catalogWriteActions, restoredRequests, successfulRestoredResponses,
                handoffRequestBody, handoffUpstreamResponse, blockedReadbackBody, verifiedRunId, verifiedAttemptId,
                synchronized(eventLock) { events.toList() })
        }
        writeJson(evidence.resolve("$label-snapshot.json"), mapOf("owner" to owner,
            "endpoint" to endpoint.toString(), "problem" to problem.get(), "state" to synchronized(stateLock) { state.name },
            "observedHandoffs" to result.observedHandoffs, "forwardedHandoffs" to result.forwardedHandoffs,
            "committedHandoffs" to result.committedHandoffs, "withheldAcknowledgements" to result.withheldAcknowledgements,
            "handoffDownstreamBytes" to result.handoffDownstreamBytes, "blockedVerificationHeadReads" to result.blockedVerificationHeadReads,
            "forwardedOrdinaryRequests" to result.forwardedOrdinaryRequests, "successfulOrdinaryResponses" to result.successfulOrdinaryResponses,
            "catalogWriteActions" to result.catalogWriteActions, "restoredRequests" to result.restoredRequests,
            "successfulRestoredResponses" to result.successfulRestoredResponses,
            "handoffRequestBody" to result.handoffRequestBody?.let(::fileRef),
            "handoffUpstreamResponse" to result.handoffUpstreamResponse?.let(::fileRef),
            "blockedReadbackBody" to result.blockedReadbackBody?.let(::fileRef),
            "verifiedRunId" to result.verifiedRunId, "verifiedAttemptId" to result.verifiedAttemptId,
            "events" to result.events.map { mapOf("sequence" to it.sequence, "kind" to it.kind,
                "monotonicNanos" to it.monotonicNanos, "utc" to it.utc) }))
        forceDeferredEvidence()
        return result
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        holdReleased.countDown()
        listener.close()
        clients.forEach { runCatching { it.close() } }
        upstreamChannels.forEach { runCatching { it.close() } }
        workers.shutdown()
        acceptor.join(5000)
        var terminated = workers.awaitTermination(5, SECONDS)
        var forcedInterrupt = false
        if (!terminated) {
            forcedInterrupt = true
            workers.shutdownNow()
            terminated = workers.awaitTermination(5, SECONDS)
        }
        clients.removeIf { it.isClosed }
        upstreamChannels.removeIf { !it.isOpen }
        inFlight.forceTermination()
        synchronized(stateLock) { state = State.CLOSED }
        deferRestoredEvidenceForce.set(false)
        if (terminated && clients.isEmpty() && upstreamChannels.isEmpty()) forceDeferredEvidence()
        record("proxy-closed", mapOf("listenerClosed" to listener.isClosed, "acceptorAlive" to acceptor.isAlive,
            "workersTerminated" to terminated, "forcedWorkerInterrupt" to forcedInterrupt,
            "ownedClients" to clients.size, "ownedUpstreams" to upstreamChannels.size,
            "restoredEvidenceForcePolicy" to "PER_FILE_AT_IDLE_SNAPSHOT_AND_CLOSE_BARRIERS",
            "restoredEvidenceFlushes" to evidenceFlushes.toList(), "unforcedEvidenceFiles" to deferredEvidence.size))
        check(!acceptor.isAlive && terminated && !forcedInterrupt && clients.isEmpty() && upstreamChannels.isEmpty()) {
            "Owned Afdian proxy listener/workers/sockets did not terminate."
        }
    }

    private fun acceptLoop() {
        try {
            while (!closed.get()) {
                val socket = listener.accept()
                clients.add(socket)
                inFlight.register()
                try { workers.execute { handle(socket) } }
                catch (failure: Exception) {
                    clients.remove(socket)
                    socket.close()
                    inFlight.arriveAndDeregister()
                    throw failure
                }
            }
        } catch (failure: Exception) {
            if (!closed.get()) fail("accept-${failure.javaClass.simpleName}: ${failure.message?.take(256)}")
        }
    }

    private fun handle(socket: Socket) {
        var held = false
        var downstreamApplicationBytes = 0
        fun send(frame: ByteArray) {
            socket.getOutputStream().write(frame)
            downstreamApplicationBytes = Math.addExact(downstreamApplicationBytes, frame.size)
            socket.getOutputStream().flush()
        }
        try {
            val request = request(socket)
            val route = route(request)
            if (route == Route.BLOCK_VERIFICATION_HEAD) {
                val body = "{\"__type\":\"LocalTestReadbackUnavailable\",\"message\":\"Synthetic Afdian handoff readback outage.\"}\n".toByteArray(UTF_8)
                val frame = ("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/x-amz-json-1.0\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\nX-Local-Test-Fault: afdian-handoff-readback-blocked\r\n\r\n")
                    .toByteArray(ISO_8859_1) + body
                writeBytes(evidence.resolve("${request.number}-proxy-negative.bin"), frame)
                send(frame)
                record("readback-negative-response-sent", mapOf("request" to request.number, "status" to 503,
                    "bytes" to frame.size, "qualification" to "TEST_PROXY_FAILURE_NOT_DATABASE_OR_PROVIDER_RESPONSE"))
            } else {
                val response = upstream(request, route)
                check(response.status == 200) { "Unexpected actual upstream${response.status}; not the intended wire-loss result." }
                if (route == Route.HANDOFF) {
                    held = true
                    synchronized(stateLock) {
                        check(state == State.HANDOFF_IN_FLIGHT)
                        committedHandoffs++
                        handoffUpstreamResponse = evidence.resolve("${request.number}-upstream.bin")
                        record("handoff-upstream-complete", mapOf("request" to request.number, "status" to response.status,
                            "wireBytes" to response.wire.size, "bodyBytes" to response.body.size,
                            "response" to fileRef(checkNotNull(handoffUpstreamResponse))))
                        withheldAcknowledgements++
                        handoffDownstreamBytes = downstreamApplicationBytes
                        state = State.ACK_HELD
                        record("handoff-ack-withheld", mapOf("request" to request.number,
                            "downstreamApplicationBytes" to downstreamApplicationBytes))
                    }
                    // The unchanged SDK hits its real socket/call bound and then performs exact readback.
                    // Hold through that readback and the original child's natural exit, not merely until readback arrives.
                    check(holdReleased.await(25, SECONDS)) { "Original child completion did not release the held handoff socket." }
                } else {
                    val frame = downstream(response)
                    synchronized(stateLock) {
                        successfulOrdinaryResponses++
                        if (route == Route.RESTORED) successfulRestoredResponses++
                    }
                    send(frame)
                    record("actual-response-relayed", mapOf("request" to request.number, "status" to response.status,
                        "bodyBytes" to response.body.size, "bodySha256" to sha256(response.body)))
                }
            }
        } catch (failure: Exception) {
            if (!closed.get()) fail("exchange-${failure.javaClass.simpleName}: ${failure.message?.take(256)}")
        } finally {
            runCatching { socket.close() }
            clients.remove(socket)
            try {
                if (held) {
                    synchronized(stateLock) { handoffDownstreamBytes = downstreamApplicationBytes }
                    record("held-handoff-socket-closed", mapOf("downstreamApplicationBytes" to downstreamApplicationBytes))
                    heldClosed.countDown()
                }
            } finally { inFlight.arriveAndDeregister() }
        }
    }

    private fun route(request: Request): Route = synchronized(stateLock) {
        validateOrdinaryScope(request)
        if (request.target == transactionTarget && isHandoffCandidate(request.document)) {
            observedHandoffs++
            check(observedHandoffs == 1 && state == State.ARMED) { "Repeated or late exact mapping handoff is not an allowed proxy retry." }
            validateExactHandoff(request.document)
            handoffRequestBody = evidence.resolve("${request.number}-request-body.bin")
            state = State.HANDOFF_IN_FLIGHT
            record("handoff-observed", mapOf("request" to request.number, "puts" to 4,
                "mappedReceiptState" to "RECEIVED", "verificationState" to "VERIFIED", "attemptCount" to 2,
                "catalogWrite" to false, "requestBody" to fileRef(checkNotNull(handoffRequestBody))))
            return@synchronized Route.HANDOFF
        }
        if (request.target == getTarget && text(request.document, "TableName") == inboxTable &&
            stringAttribute(request.document.get("Key"), "sk") == headSort &&
            state in setOf(State.ACK_HELD, State.READBACK_BLOCKED)) {
            check(!firstWorkerFinished.get() && request.document.get("ConsistentRead")?.booleanValue() == true)
            blockedVerificationHeadReads++
            check(blockedVerificationHeadReads == 1) { "Unexpected duplicate verification readback; SDK retries must remain disabled." }
            state = State.READBACK_BLOCKED
            blockedReadbackBody = evidence.resolve("${request.number}-request-body.bin")
            record("verification-head-readback-blocked", mapOf("request" to request.number,
                "table" to inboxTable, "namespace" to namespace, "sortKey" to headSort,
                "forwardedUpstream" to false, "requestBody" to fileRef(checkNotNull(blockedReadbackBody))))
            return@synchronized Route.BLOCK_VERIFICATION_HEAD
        }
        check(state in setOf(State.ARMED, State.RESTORED)) { "Unexpected traffic after the exact committed handoff: ${request.target}" }
        if (state == State.RESTORED) {
            restoredRequests++
            Route.RESTORED
        } else Route.ORDINARY
    }

    private fun isHandoffCandidate(document: JsonNode): Boolean {
        val actions = document.get("TransactItems")
        check(actions?.isArray == true)
        val puts = (0 until actions.size()).mapNotNull { actions.get(it).get("Put")?.get("Item") }
        return puts.any { it.get("eventId")?.get("S")?.stringValue() == backoff.key.eventId &&
            it.get("kind")?.get("S")?.stringValue() == "supporter-event-v1" } &&
            puts.any { it.get("kind")?.get("S")?.stringValue() == "supporter-verification-head-v1" &&
                it.get("state")?.get("S")?.stringValue() == "VERIFIED" }
    }

    private fun validateExactHandoff(document: JsonNode) {
        val actions = document.get("TransactItems")
        check(actions.isArray && actions.size() == 4)
        val puts = (0 until actions.size()).map { index ->
            val action = actions.get(index)
            check(action.properties().map { it.key }.toSet() == setOf("Put"))
            val put = action.get("Put")
            check(text(put, "TableName") == inboxTable && text(put, "ConditionExpression").isNotBlank())
            check(put.get("ExpressionAttributeNames")?.isObject == true && put.get("ExpressionAttributeValues")?.isObject == true)
            put.get("Item").also { item ->
                check(item.isObject && stringAttribute(item, "pk") == namespace &&
                    stringAttribute(item, "platform") == "afdian" && stringAttribute(item, "eventId") == backoff.key.eventId &&
                    stringAttribute(item, "rawPayloadSha256") == backoff.rawPayloadSha256)
                check(!item.has("recognitionVersion") && !item.has("catalogVersion") && !item.has("expectedWriterEpoch"))
            }
        }
        val byKind = puts.associateBy { stringAttribute(it, "kind") }
        check(byKind.size == 4 && byKind.keys == setOf("supporter-event-v1", "supporter-verification-head-v1",
            "supporter-verification-run-v1", "supporter-verification-attempt-v1"))
        val mapped = byKind.getValue("supporter-event-v1")
        check(stringAttribute(mapped, "sk") == eventSort && stringAttribute(mapped, "receiptState") == "RECEIVED")
        check(mapped.properties().map { it.key }.toSet() == setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload",
            "rawPayloadSha256", "mappingDeclaration", "mappingSha256", "expectedRecognitionVersion", "receiptState"))
        check(text(mapped.get("expectedRecognitionVersion"), "N") == "0")
        val raw = Base64.getDecoder().decode(text(mapped.get("rawPayload"), "B"))
        check(raw.contentEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)) && sha256(raw) == backoff.rawPayloadSha256)
        val mapping = Base64.getDecoder().decode(text(mapped.get("mappingDeclaration"), "B"))
        check(sha256(mapping) == stringAttribute(mapped, "mappingSha256"))
        val head = byKind.getValue("supporter-verification-head-v1")
        val runId = stringAttribute(head, "runId")
        val attemptId = stringAttribute(head, "attemptId")
        check(runId == backoff.runId && uuid.matches(attemptId) && attemptId != backoff.attemptId)
        val expectedSorts = mapOf("supporter-verification-head-v1" to headSort,
            "supporter-verification-run-v1" to "verify-run#$runId",
            "supporter-verification-attempt-v1" to "verify-attempt#$attemptId")
        fun common(item: JsonNode): Map<String, JsonNode> = item.properties()
            .filter { it.key !in setOf("kind", "sk") }.associate { it.key to it.value }
        for ((kind, sort) in expectedSorts) {
            val row = byKind.getValue(kind)
            check(stringAttribute(row, "sk") == sort && common(row) == common(head))
            check(stringAttribute(row, "state") == "VERIFIED" && text(row.get("attemptCount"), "N") == "2" &&
                text(row.get("revision"), "N") == "4" && stringAttribute(row, "previousAttemptId") == backoff.attemptId)
            check(Regex("[0-9a-f]{64}").matches(stringAttribute(row, "mappingDeclarationSha256")))
            check(!row.has("backoffAtEpochMillis") && !row.has("nextAttemptAtEpochMillis") && !row.has("reasonCode"))
        }
        verifiedRunId = runId
        verifiedAttemptId = attemptId
    }

    /** Admit only the existing two-table, exact-namespace worker traffic. Bodies are never rewritten. */
    private fun validateOrdinaryScope(request: Request) {
        fun scope(action: JsonNode, keyField: String) {
            check(text(action, "TableName") in setOf(inboxTable, catalogTable))
            val key = action.get(keyField)
            check(key?.isObject == true && stringAttribute(key, "pk") == namespace)
            stringAttribute(key, "sk")
        }
        when (request.target) {
            getTarget -> scope(request.document, "Key")
            queryTarget -> {
                check(text(request.document, "TableName") == inboxTable && request.document.get("ConsistentRead")?.booleanValue() == true)
                val values = request.document.get("ExpressionAttributeValues")
                check(stringAttribute(values, ":namespace") == namespace && stringAttribute(values, ":prefix") == "event#afdian#")
                check(request.document.get("Limit")?.intValue() == 1)
                request.document.get("ExclusiveStartKey")?.let { check(stringAttribute(it, "pk") == namespace) }
            }
            transactionGetTarget -> {
                val actions = request.document.get("TransactItems")
                check(actions?.isArray == true && actions.size() in 1..100)
                for (index in 0 until actions.size()) {
                    val action = actions.get(index)
                    check(action.properties().map { it.key }.toSet() == setOf("Get"))
                    scope(action.get("Get"), "Key")
                }
            }
            transactionTarget -> {
                val actions = request.document.get("TransactItems")
                check(actions?.isArray == true && actions.size() in 1..100)
                for (index in 0 until actions.size()) {
                    val action = actions.get(index)
                    val kind = action.properties().map { it.key }.single()
                    check(kind in setOf("Put", "Update", "ConditionCheck"))
                    val value = action.get(kind)
                    scope(value, if (kind == "Put") "Item" else "Key")
                    if (kind != "ConditionCheck" && text(value, "TableName") == catalogTable) catalogWriteActions++
                }
                check(state == State.RESTORED || catalogWriteActions == 0) { "Verification must not write the catalog." }
            }
            else -> error("Unexpected worker operation ${request.target}")
        }
    }

    private fun request(socket: Socket): Request {
        val number = requestNumbers.incrementAndGet()
        check(number <= maxRequests) { "Owned proxy request allowance exceeded." }
        val deadline = System.nanoTime() + MILLISECONDS.toNanos(2000)
        val input = socket.getInputStream()
        fun next(): Int { socket.soTimeout = remainingMillis(deadline); return input.read() }
        val header = readHeader(::next)
        val lines = String(header, ISO_8859_1).split("\r\n")
        check(lines.first() == "POST / HTTP/1.1")
        val headers = headers(lines.drop(1).dropLast(2))
        check("transfer-encoding" !in headers && "expect" !in headers && headers["host"] == listOf(endpoint.rawAuthority))
        val body = ByteArray(contentLength(headers))
        var offset = 0
        while (offset < body.size) {
            socket.soTimeout = remainingMillis(deadline)
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw EOFException("Incomplete owned Afdian proxy request")
            offset += count
        }
        val target = checkNotNull(headers["x-amz-target"]?.singleOrNull())
        check(target in setOf(getTarget, queryTarget, transactionGetTarget, transactionTarget))
        val document = json.readTree(UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString())
        check(document.isObject)
        writeBytes(evidence.resolve("$number-request-body.bin"), body)
        writeJson(evidence.resolve("$number-request.json"), mapOf("target" to target,
            "rawRequestSha256" to sha256(header + body), "body" to fileRef(evidence.resolve("$number-request-body.bin")),
            "headersWithoutAuthorization" to headers.filterKeys { it != "authorization" },
            "signedRequestForwarding" to "ORIGINAL_HEADER_AND_BODY_BYTES_NO_HOST_REWRITE"))
        return Request(number, header, body, target, document)
    }

    private fun upstream(request: Request, route: Route): Response {
        val deadline = System.nanoTime() + MILLISECONDS.toNanos(2000)
        val channel = SocketChannel.open()
        upstreamChannels.add(channel)
        try {
            channel.configureBlocking(false)
            Selector.open().use { selector ->
                fun await(interest: Int) {
                    channel.register(selector, interest)
                    selector.select(remainingMillis(deadline).toLong())
                    selector.selectedKeys().clear()
                    remainingMillis(deadline)
                }
                if (!channel.connect(upstreamAddress)) while (!channel.finishConnect()) await(SelectionKey.OP_CONNECT)
                val output = ByteBuffer.wrap(request.raw)
                while (output.hasRemaining()) {
                    remainingMillis(deadline)
                    if (channel.write(output) == 0) await(SelectionKey.OP_WRITE)
                }
                synchronized(stateLock) {
                    if (route == Route.HANDOFF) forwardedHandoffs++ else forwardedOrdinaryRequests++
                }
                record("actual-request-forwarded", mapOf("request" to request.number, "target" to request.target,
                    "rawRequestSha256" to sha256(request.raw), "bytes" to output.position()))
                val buffer = ByteBuffer.allocate(8192).apply { limit(0) }
                val wire = ByteArrayOutputStream()
                fun next(): Int {
                    remainingMillis(deadline)
                    while (!buffer.hasRemaining()) {
                        buffer.clear()
                        val count = channel.read(buffer)
                        if (count < 0) return -1
                        if (count == 0) { buffer.limit(0); await(SelectionKey.OP_READ) } else buffer.flip()
                    }
                    return (buffer.get().toInt() and 255).also { wire.write(it) }
                }
                val header = readHeader(::next)
                val lines = String(header, ISO_8859_1).split("\r\n")
                val statusParts = lines.first().split(' ', limit = 3)
                check(statusParts.size >= 2 && statusParts[0] in setOf("HTTP/1.1", "HTTP/1.0") &&
                    Regex("[1-5][0-9]{2}").matches(statusParts[1]))
                val status = statusParts[1].toInt()
                check(status >= 200)
                val responseHeaders = headers(lines.drop(1).dropLast(2))
                val body = ByteArrayOutputStream()
                fun append(count: Int) {
                    check(count >= 0 && body.size() + count <= bodyCap)
                    repeat(count) { body.write(next().also { check(it >= 0) }) }
                }
                when {
                    "transfer-encoding" in responseHeaders -> {
                        check(responseHeaders.getValue("transfer-encoding").single().lowercase(Locale.ROOT) == "chunked" &&
                            "content-length" !in responseHeaders)
                        while (true) {
                            val rawSize = readLine(::next).substringBefore(';')
                            check(Regex("[0-9a-fA-F]{1,8}").matches(rawSize))
                            val chunk = rawSize.toLong(16)
                            check(chunk <= bodyCap)
                            if (chunk == 0L) {
                                var trailerBytes = 0
                                while (true) {
                                    val trailer = readLine(::next)
                                    trailerBytes += trailer.length + 2
                                    check(trailerBytes <= headerCap)
                                    if (trailer.isEmpty()) break
                                }
                                break
                            }
                            append(chunk.toInt())
                            check(next() == 13 && next() == 10)
                        }
                    }
                    "content-length" in responseHeaders -> append(contentLength(responseHeaders))
                    status == 204 || status == 304 -> Unit
                    else -> {
                        check(responseHeaders["connection"]?.any { it.equals("close", ignoreCase = true) } == true)
                        while (true) { val value = next(); if (value < 0) break; check(body.size() < bodyCap); body.write(value) }
                    }
                }
                remainingMillis(deadline)
                val response = Response(lines.first(), status, responseHeaders, body.toByteArray(), wire.toByteArray())
                writeBytes(evidence.resolve("${request.number}-upstream.bin"), response.wire)
                writeJson(evidence.resolve("${request.number}-upstream.json"), mapOf("status" to status,
                    "wire" to fileRef(evidence.resolve("${request.number}-upstream.bin")),
                    "bodyBytes" to response.body.size, "bodySha256" to sha256(response.body),
                    "completedFraming" to true, "healthyDeadlineMillis" to 2000))
                remainingMillis(deadline)
                return response
            }
        } finally { try { channel.close() } finally { upstreamChannels.remove(channel) } }
    }

    private fun downstream(response: Response): ByteArray {
        val excluded = setOf("connection", "keep-alive", "proxy-connection", "transfer-encoding", "content-length", "trailer") +
            response.headers["connection"].orEmpty().flatMap { it.split(',').map(String::trim) }.map { it.lowercase(Locale.ROOT) }
        val header = buildString {
            append(response.statusLine).append("\r\n")
            response.headers.filterKeys { it !in excluded }.forEach { (name, values) ->
                values.forEach { append(name).append(": ").append(it).append("\r\n") }
            }
            append("Content-Length: ${response.body.size}\r\nConnection: close\r\n\r\n")
        }
        return header.toByteArray(ISO_8859_1) + response.body
    }

    private fun readHeader(next: () -> Int): ByteArray {
        val result = ByteArrayOutputStream()
        var suffix = 0
        while (true) {
            val value = next(); if (value < 0) throw EOFException("Incomplete owned Afdian proxy header")
            result.write(value)
            check(result.size() <= headerCap)
            suffix = (suffix shl 8) or value
            if (suffix == 0x0d0a0d0a) return result.toByteArray()
        }
    }

    private fun readLine(next: () -> Int): String {
        val result = ByteArrayOutputStream()
        while (true) {
            val value = next(); if (value < 0) throw EOFException("Incomplete upstream chunk framing")
            if (value == 13) { check(next() == 10); return result.toString(ISO_8859_1) }
            check(value != 10)
            result.write(value)
            check(result.size() <= headerCap)
        }
    }

    private fun headers(lines: List<String>): Map<String, List<String>> {
        val result = linkedMapOf<String, MutableList<String>>()
        for (line in lines) {
            val colon = line.indexOf(':')
            check(colon > 0 && !line.startsWith(' ') && !line.startsWith('\t'))
            val name = line.substring(0, colon).lowercase(Locale.ROOT)
            check(Regex("[a-z0-9!#$%&'*+.^_`|~-]+").matches(name))
            result.getOrPut(name) { mutableListOf() }.add(line.substring(colon + 1).trim())
        }
        return result
    }

    private fun contentLength(headers: Map<String, List<String>>): Int {
        val raw = checkNotNull(headers["content-length"]?.singleOrNull())
        check(Regex("(?:0|[1-9][0-9]{0,8})").matches(raw))
        return raw.toInt().also { check(it <= bodyCap) }
    }

    private fun remainingMillis(deadline: Long): Int {
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "Owned Afdian proxy absolute I/O deadline expired." }
        return ((remaining + 999_999L) / 1_000_000L).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun fail(reason: String) {
        problem.compareAndSet(null, reason)
        record("fixture-failure", mapOf("reason" to reason, "qualification" to "NOT_A_PRODUCT_RESULT"))
        holdReleased.countDown()
    }

    private fun record(kind: String, detail: Map<String, Any?> = emptyMap()) = synchronized(eventLock) {
        val event = Event(events.size + 1, kind, System.nanoTime(), Instant.now().toString())
        writeJson(evidence.resolve("event-${event.sequence.toString().padStart(3, '0')}.json"), detail +
            mapOf("sequence" to event.sequence, "kind" to kind, "owner" to owner,
                "monotonicNanos" to event.monotonicNanos, "utc" to event.utc))
        events.add(event)
    }

    private fun stringAttribute(node: JsonNode?, name: String): String {
        val attribute = node?.get(name)
        check(attribute?.isObject == true && attribute.properties().map { it.key }.toSet() == setOf("S"))
        return text(attribute, "S")
    }
    private fun text(node: JsonNode?, name: String): String {
        val value = node?.get(name)
        check(value?.isString == true)
        return value.stringValue()
    }
    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(),
        "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun writeJson(path: Path, value: Any) = writeBytes(path, (json.writeValueAsString(value) + "\n").toByteArray(UTF_8))
    private fun writeBytes(path: Path, bytes: ByteArray) {
        val deferred = deferRestoredEvidenceForce.get()
        FileChannel.open(path, CREATE_NEW, WRITE).use { file ->
            val data = ByteBuffer.wrap(bytes)
            while (data.hasRemaining()) file.write(data)
            if (!deferred) file.force(true)
        }
        if (deferred) {
            check(deferredEvidence.add(path)) { "Restored evidence path was written twice." }
            check(deferredEvidence.size <= maxRequests * 8 + 32) { "Restored evidence exceeds the bounded fixture allowance." }
        }
    }

    /** Called only at idle proof/close barriers; pre-restoration fault evidence is forced immediately. */
    @Synchronized
    private fun forceDeferredEvidence() {
        val paths = deferredEvidence.toList()
        if (paths.isEmpty()) return
        check(clients.isEmpty() && upstreamChannels.isEmpty()) { "Cannot seal restored evidence during an active exchange." }
        val began = System.nanoTime()
        for (path in paths) {
            FileChannel.open(path, WRITE).use { it.force(true) }
            check(deferredEvidence.remove(path))
        }
        evidenceFlushes.add(mapOf("files" to paths.size, "forceDurationNanos" to System.nanoTime() - began))
    }
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val headerCap = 32 * 1024
        const val bodyCap = 64 * 1024
        const val maxRequests = 128
        const val getTarget = "DynamoDB_20120810.GetItem"
        const val queryTarget = "DynamoDB_20120810.Query"
        const val transactionGetTarget = "DynamoDB_20120810.TransactGetItems"
        const val transactionTarget = "DynamoDB_20120810.TransactWriteItems"
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    }
}
