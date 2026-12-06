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

/** Test-owned raw-admission wire gate only. Gates open only after the retained original producer is dead. */
internal class LocalAfdianRawAdmissionGateProxy(
    upstream: URI,
    private val inboxTable: String,
    private val catalogTable: String,
    private val namespace: String,
    private val evidence: Path,
) : AutoCloseable {
    data class Event(val sequence: Int, val kind: String, val monotonicNanos: Long, val utc: String)
    data class Snapshot(val observedRawAdmissions: Int, val forwardedRawAdmissions: Int, val committedRawAdmissions: Int,
        val withheldAcknowledgements: Int, val rawAdmissionDownstreamBytes: Int, val heldReadbacks: Int,
        val heldReadbackDownstreamBytes: Int, val verificationTransactions: Int, val unexpectedMutations: Int,
        val forwardedOrdinaryRequests: Int, val successfulOrdinaryResponses: Int, val gatesReleased: Boolean,
        val rawRequestBody: Path?, val rawUpstreamResponse: Path?, val events: List<Event>)
    private enum class State { ARMED, RAW_IN_FLIGHT, RAW_COMMITTED, RELEASED, CLOSED }
    private enum class Route { ORDINARY, RAW_ADMISSION, HOLD_READBACK }
    private data class Request(val number: Int, val header: ByteArray, val body: ByteArray, val target: String, val document: JsonNode) {
        val raw: ByteArray get() = header + body
    }
    private data class Response(val statusLine: String, val status: Int, val headers: Map<String, List<String>>,
        val body: ByteArray, val wire: ByteArray)
    private val owner = UUID.randomUUID().toString()
    private val eventSort = "event#afdian#" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(AfdianDurableHintOracle.targetEvent.toByteArray(UTF_8))
    private val closed = AtomicBoolean()
    private val problem = AtomicReference<String?>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val upstreamChannels = ConcurrentHashMap.newKeySet<SocketChannel>()
    private val committed = CountDownLatch(1)
    private val gatesReleased = CountDownLatch(1)
    private val inFlight = Phaser(1)
    private val stateLock = Any()
    private val eventLock = Any()
    private val events = mutableListOf<Event>()
    private val requestNumbers = AtomicInteger()
    private val workerNumbers = AtomicInteger()
    private var state = State.ARMED
    private var producer: AfdianProducerInterruptionProcess? = null
    private var observedRawAdmissions = 0
    private var forwardedRawAdmissions = 0
    private var committedRawAdmissions = 0
    private var withheldAcknowledgements = 0
    private var rawAdmissionDownstreamBytes = 0
    private var heldReadbacks = 0
    private var heldReadbackDownstreamBytes = 0
    private var verificationTransactions = 0
    private var unexpectedMutations = 0
    private var forwardedOrdinaryRequests = 0
    private var successfulOrdinaryResponses = 0
    private var rawRequestBody: Path? = null
    private var rawUpstreamResponse: Path? = null
    private val upstreamAddress: InetSocketAddress
    private val listener = ServerSocket()
    private val workers = ThreadPoolExecutor(2, 2, 0, MILLISECONDS, ArrayBlockingQueue<Runnable>(2), { task ->
        Thread(task, "afdian-raw-$owner-worker-${workerNumbers.incrementAndGet()}").apply { isDaemon = false }
    }, ThreadPoolExecutor.AbortPolicy())
    private val acceptor: Thread
    val endpoint: URI

    init {
        try {
            require(upstream.scheme == "http" && upstream.host == "127.0.0.1" && upstream.port in 1..65535 &&
                upstream.rawAuthority == "127.0.0.1:${upstream.port}" && upstream.rawPath in setOf("", "/") &&
                upstream.rawQuery == null && upstream.rawFragment == null && upstream.rawUserInfo == null)
            require(namespace == AfdianDurableHintOracle.namespace && inboxTable != catalogTable)
            require(evidence.isAbsolute && evidence == evidence.toRealPath() && Files.isDirectory(evidence, NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(evidence) && Files.list(evidence).use { it.findAny().isEmpty })
            val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            upstreamAddress = InetSocketAddress(address, upstream.port)
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(address, 0), 2)
            endpoint = URI("http://127.0.0.1:${listener.localPort}")
            record("proxy-ready", mapOf("endpoint" to endpoint.toString(), "upstream" to upstream.toString(),
                "ownerJvmPid" to ProcessHandle.current().pid(), "healthyUpstreamDeadlineMillis" to 2000,
                "headerCapBytes" to headerCap, "bodyCapBytes" to bodyCap,
                "gateReleaseAuthority" to "RETAINED_ORIGINAL_PROCESS_CONFIRMED_DEAD_ONLY"))
            acceptor = Thread({ acceptLoop() }, "afdian-raw-$owner-acceptor").apply { isDaemon = false; start() }
        } catch (error: Throwable) {
            runCatching { listener.close() }
            workers.shutdownNow()
            throw error
        }
    }

    fun bindProducer(value: AfdianProducerInterruptionProcess) = synchronized(stateLock) {
        check(producer == null && state == State.ARMED)
        producer = value
        record("original-producer-bound", mapOf("pid" to value.pid))
    }

    fun awaitCommitted() {
        check(committed.await(10, SECONDS)) { "Exact target raw admission did not commit within the owned10s observation window." }
        assertHealthy()
        synchronized(stateLock) {
            check(state == State.RAW_COMMITTED && committedRawAdmissions == 1 && withheldAcknowledgements == 1)
            record("parent-observed-raw-commit")
        }
    }

    fun releaseAfterConfirmedDeath() {
        val owned = checkNotNull(producer)
        val death = owned.confirmedDeathReceipt() // Rechecks the original Process and retained reader, never adopts its PID.
        synchronized(stateLock) {
            if (gatesReleased.count == 0L) return
            check(!death.get("processAlive").booleanValue() && !death.get("stdoutReaderAlive").booleanValue())
            if (committedRawAdmissions > 0) check(state == State.RAW_COMMITTED)
            record("original-producer-death-confirmed", mapOf("pid" to owned.pid,
                "terminationMode" to death.get("mode").stringValue(), "terminationReceipt" to fileRef(owned.artifacts.resolve("termination-receipt.json"))))
            state = State.RELEASED
            record("gates-released-after-death")
            gatesReleased.countDown()
        }
    }

    fun assertHealthy() {
        check(problem.get() == null) { "Raw-admission fixture failure is not producer-interruption evidence: ${problem.get()}; evidence=$evidence" }
    }

    fun awaitIdle() {
        val phase = inFlight.arrive()
        inFlight.awaitAdvanceInterruptibly(phase, 5, SECONDS)
        check(clients.isEmpty() && upstreamChannels.isEmpty())
    }

    fun snapshot(label: String): Snapshot {
        require(Regex("[a-z0-9-]{1,20}").matches(label))
        val value = synchronized(stateLock) {
            Snapshot(observedRawAdmissions, forwardedRawAdmissions, committedRawAdmissions, withheldAcknowledgements,
                rawAdmissionDownstreamBytes, heldReadbacks, heldReadbackDownstreamBytes, verificationTransactions,
                unexpectedMutations, forwardedOrdinaryRequests, successfulOrdinaryResponses, gatesReleased.count == 0L,
                rawRequestBody, rawUpstreamResponse, synchronized(eventLock) { events.toList() })
        }
        writeJson(evidence.resolve("$label-snapshot.json"), mapOf("owner" to owner, "endpoint" to endpoint.toString(),
            "problem" to problem.get(), "observedRawAdmissions" to value.observedRawAdmissions,
            "forwardedRawAdmissions" to value.forwardedRawAdmissions, "committedRawAdmissions" to value.committedRawAdmissions,
            "withheldAcknowledgements" to value.withheldAcknowledgements, "rawAdmissionDownstreamBytes" to value.rawAdmissionDownstreamBytes,
            "heldReadbacks" to value.heldReadbacks, "heldReadbackDownstreamBytes" to value.heldReadbackDownstreamBytes,
            "verificationTransactions" to value.verificationTransactions, "unexpectedMutations" to value.unexpectedMutations,
            "forwardedOrdinaryRequests" to value.forwardedOrdinaryRequests, "successfulOrdinaryResponses" to value.successfulOrdinaryResponses,
            "gatesReleased" to value.gatesReleased, "rawRequestBody" to value.rawRequestBody?.let(::fileRef),
            "rawUpstreamResponse" to value.rawUpstreamResponse?.let(::fileRef),
            "events" to value.events.map { mapOf("sequence" to it.sequence, "kind" to it.kind, "monotonicNanos" to it.monotonicNanos, "utc" to it.utc) }))
        return value
    }

    override fun close() {
        if (closed.get()) return
        // LIFO test scope closes the producer first. Failed-prerequisite cleanup is also an original-handle kill,
        // but its separate receipt can never satisfy the test's deliberate-interruption assertion.
        producer?.let { it.close(); releaseAfterConfirmedDeath() }
        check(committedRawAdmissions == 0 || gatesReleased.count == 0L) { "Never close a committed gate while its producer may still be alive." }
        if (!closed.compareAndSet(false, true)) return
        listener.close()
        clients.forEach { runCatching { it.close() } }
        upstreamChannels.forEach { runCatching { it.close() } }
        workers.shutdown()
        acceptor.join(5000)
        val terminated = workers.awaitTermination(5, SECONDS)
        clients.removeIf { it.isClosed }
        upstreamChannels.removeIf { !it.isOpen }
        inFlight.forceTermination()
        synchronized(stateLock) { state = State.CLOSED }
        record("proxy-closed", mapOf("listenerClosed" to listener.isClosed, "acceptorAlive" to acceptor.isAlive,
            "workersTerminated" to terminated, "ownedClients" to clients.size, "ownedUpstreams" to upstreamChannels.size))
        check(terminated && !acceptor.isAlive && clients.isEmpty() && upstreamChannels.isEmpty())
        assertHealthy()
    }

    private fun acceptLoop() {
        try {
            while (!closed.get()) {
                val socket = listener.accept()
                clients.add(socket)
                inFlight.register()
                try { workers.execute { handle(socket) } }
                catch (error: Exception) {
                    clients.remove(socket)
                    socket.close()
                    inFlight.arriveAndDeregister()
                    throw error
                }
            }
        } catch (error: Exception) { if (!closed.get()) fail("accept-${error.javaClass.simpleName}: ${error.message?.take(200)}") }
    }

    private fun handle(socket: Socket) {
        var held: Route? = null
        var downstreamBytes = 0
        try {
            val request = request(socket)
            when (val selected = route(request)) {
                Route.HOLD_READBACK -> {
                    held = selected
                    gatesReleased.await() // Only confirmed original-handle death can release either held socket.
                }
                else -> {
                    val response = upstream(request, selected)
                    check(response.status == 200) { "Unexpected real upstream${response.status}; not a durable raw-admission success." }
                    if (selected == Route.RAW_ADMISSION) {
                        held = selected
                        synchronized(stateLock) {
                            check(state == State.RAW_IN_FLIGHT)
                            committedRawAdmissions++
                            withheldAcknowledgements++
                            rawAdmissionDownstreamBytes = downstreamBytes
                            rawUpstreamResponse = evidence.resolve("${request.number}-upstream.bin")
                            state = State.RAW_COMMITTED
                            record("raw-upstream-complete", mapOf("request" to request.number, "status" to response.status,
                                "response" to fileRef(checkNotNull(rawUpstreamResponse))))
                            record("raw-ack-held", mapOf("request" to request.number, "downstreamApplicationBytes" to downstreamBytes))
                            committed.countDown()
                        }
                        gatesReleased.await()
                    } else {
                        val frame = downstream(response)
                        // Count the complete real upstream200 before its caller can issue the next request.
                        // Any subsequent downstream I/O failure still invalidates fixture health.
                        synchronized(stateLock) { successfulOrdinaryResponses++ }
                        socket.getOutputStream().write(frame)
                        downstreamBytes = Math.addExact(downstreamBytes, frame.size)
                        socket.getOutputStream().flush()
                        record("ordinary-response-relayed", mapOf("request" to request.number, "status" to response.status))
                    }
                }
            }
        } catch (error: Exception) { if (!closed.get()) fail("exchange-${error.javaClass.simpleName}: ${error.message?.take(200)}") }
        finally {
            runCatching { socket.close() }
            clients.remove(socket)
            try {
                if (held != null) {
                    synchronized(stateLock) {
                        if (held == Route.RAW_ADMISSION) rawAdmissionDownstreamBytes = downstreamBytes
                        else heldReadbackDownstreamBytes = Math.addExact(heldReadbackDownstreamBytes, downstreamBytes)
                    }
                    record(if (held == Route.RAW_ADMISSION) "held-raw-socket-closed" else "held-readback-socket-closed",
                        mapOf("downstreamApplicationBytes" to downstreamBytes))
                }
            } finally { inFlight.arriveAndDeregister() }
        }
    }

    private fun route(request: Request): Route = synchronized(stateLock) {
        fun scope(node: JsonNode, keyName: String) {
            check(text(node, "TableName") in setOf(inboxTable, catalogTable))
            check(attribute(node.get(keyName), "pk") == namespace)
            attribute(node.get(keyName), "sk")
        }
        when (request.target) {
            putTarget -> {
                observedRawAdmissions++
                check(state == State.ARMED && observedRawAdmissions == 1 && producer != null)
                check(text(request.document, "TableName") == inboxTable &&
                    text(request.document, "ConditionExpression") == "attribute_not_exists(pk) AND attribute_not_exists(sk)")
                val item = request.document.get("Item")
                check(item.properties().map { it.key }.toSet() == setOf("pk", "sk", "kind", "platform", "eventId", "rawPayload", "rawPayloadSha256", "receiptState"))
                check(attribute(item, "pk") == namespace && attribute(item, "sk") == eventSort &&
                    attribute(item, "kind") == "supporter-authenticated-hint-v1" && attribute(item, "receiptState") == "UNVERIFIED" &&
                    attribute(item, "platform") == "afdian" && attribute(item, "eventId") == AfdianDurableHintOracle.targetEvent &&
                    attribute(item, "rawPayloadSha256") == AfdianDurableHintOracle.targetDigest)
                val raw = Base64.getDecoder().decode(text(item.get("rawPayload"), "B"))
                check(raw.contentEquals(AfdianDurableHintOracle.targetCallback.toByteArray(UTF_8)) && sha256(raw) == AfdianDurableHintOracle.targetDigest)
                rawRequestBody = evidence.resolve("${request.number}-request-body.bin")
                state = State.RAW_IN_FLIGHT
                record("raw-admission-observed", mapOf("request" to request.number, "requestBody" to fileRef(checkNotNull(rawRequestBody))))
                Route.RAW_ADMISSION
            }
            getTarget -> {
                scope(request.document, "Key")
                val key = request.document.get("Key")
                check(request.document.get("ConsistentRead")?.booleanValue() == true)
                if (state in setOf(State.RAW_COMMITTED, State.RELEASED) && text(request.document, "TableName") == inboxTable && attribute(key, "sk") == eventSort) {
                    heldReadbacks++
                    check(heldReadbacks <= 1) { "SDK retries must remain disabled." }
                    record("exact-target-readback-held", mapOf("request" to request.number, "forwardedUpstream" to false,
                        "requestBody" to fileRef(evidence.resolve("${request.number}-request-body.bin"))))
                    Route.HOLD_READBACK
                } else {
                    check(state == State.ARMED) { "Unexpected read after committed raw admission." }
                    Route.ORDINARY
                }
            }
            transactionGetTarget -> {
                check(state == State.ARMED)
                val actions = request.document.get("TransactItems")
                check(actions?.isArray == true && actions.size() in 1..100)
                for (index in 0 until actions.size()) scope(actions.get(index).get("Get"), "Key")
                Route.ORDINARY
            }
            transactionTarget -> {
                val actions = request.document.get("TransactItems")
                if (actions?.isArray == true && (0 until actions.size()).any { index ->
                    actions.get(index).get("Put")?.get("Item")?.get("kind")?.get("S")?.stringValue()?.startsWith("supporter-verification-") == true
                }) verificationTransactions++
                unexpectedMutations++
                error("Verification/publication transactions must not reach the interrupted producer's raw-admission gate.")
            }
            else -> { unexpectedMutations++; error("Unexpected raw-admission child operation ${request.target}") }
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
        check(target in setOf(getTarget, putTarget, queryTarget, transactionGetTarget, transactionTarget))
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
                    if (route == Route.RAW_ADMISSION) forwardedRawAdmissions++ else forwardedOrdinaryRequests++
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
        record("fixture-failure", mapOf("reason" to reason, "qualification" to "NOT_A_PRODUCT_DURABILITY_RESULT"))
        committed.countDown() // Wakes the parent to fail; never releases either downstream gate.
    }
    private fun record(kind: String, detail: Map<String, Any?> = emptyMap()) = synchronized(eventLock) {
        val event = Event(events.size + 1, kind, System.nanoTime(), Instant.now().toString())
        writeJson(evidence.resolve("event-${event.sequence.toString().padStart(3, '0')}.json"), detail +
            mapOf("sequence" to event.sequence, "kind" to kind, "owner" to owner, "monotonicNanos" to event.monotonicNanos, "utc" to event.utc))
        events.add(event)
    }
    private fun attribute(node: JsonNode?, name: String): String {
        val value = node?.get(name)
        check(value?.isObject == true && value.properties().map { it.key }.toSet() == setOf("S"))
        return text(value, "S")
    }
    private fun text(node: JsonNode?, name: String): String {
        val value = node?.get(name)
        check(value?.isString == true)
        return value.stringValue()
    }
    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(), "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun writeJson(path: Path, value: Any) = writeBytes(path, (json.writeValueAsString(value) + "\n").toByteArray(UTF_8))
    private fun writeBytes(path: Path, bytes: ByteArray) {
        FileChannel.open(path, CREATE_NEW, WRITE).use { file ->
            val data = ByteBuffer.wrap(bytes)
            while (data.hasRemaining()) file.write(data)
            file.force(true)
        }
    }
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private companion object {
        const val headerCap = 32 * 1024
        const val bodyCap = 64 * 1024
        const val maxRequests = 64
        const val getTarget = "DynamoDB_20120810.GetItem"
        const val putTarget = "DynamoDB_20120810.PutItem"
        const val queryTarget = "DynamoDB_20120810.Query"
        const val transactionGetTarget = "DynamoDB_20120810.TransactGetItems"
        const val transactionTarget = "DynamoDB_20120810.TransactWriteItems"
        val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    }
}
