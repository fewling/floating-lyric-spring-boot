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

/** Test-owned wire fault only: the one real committed TX response is never sent to its caller. */
internal class LocalRuntimeConfigAckProxy(
    upstream: URI,
    private val table: String,
    private val namespace: String,
    private val operationId: String,
    private val evidence: Path,
) : AutoCloseable {
    data class Event(val sequence: Int, val kind: String, val monotonicNanos: Long, val utc: String)
    data class Snapshot(
        val observedTransactions: Int,
        val forwardedTransactions: Int,
        val completedTransactions: Int,
        val withheldAcknowledgements: Int,
        val transactionDownstreamBytes: Int,
        val admissionReads: Int,
        val successfulAdmissionResponses: Int,
        val blockedHistoryReads: Int,
        val blockedActiveReads: Int,
        val restoredReads: Int,
        val successfulRestoredResponses: Int,
        val transactionRequestBody: Path?,
        val transactionResponse: Path?,
        val events: List<Event>,
    )

    private enum class State { ARMED, TRANSACTION_IN_FLIGHT, ACK_HELD, READBACK_BLOCKED, RESTORED, CLOSED }
    private enum class Route { ADMISSION, TRANSACTION, BLOCK_HISTORY, BLOCK_ACTIVE, RESTORED }
    private data class Request(val number: Int, val header: ByteArray, val body: ByteArray,
                               val headers: Map<String, List<String>>, val target: String, val document: JsonNode) {
        val raw: ByteArray get() = header + body
    }
    private data class Response(val statusLine: String, val status: Int, val headers: Map<String, List<String>>,
                                val body: ByteArray, val wire: ByteArray)

    private val owner = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val problem = AtomicReference<String?>(null)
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
    private var observedTransactions = 0
    private var forwardedTransactions = 0
    private var completedTransactions = 0
    private var withheldAcknowledgements = 0
    private var transactionDownstreamBytes = 0
    private var admissionReads = 0
    private var successfulAdmissionResponses = 0
    private var blockedHistoryReads = 0
    private var blockedActiveReads = 0
    private var restoredReads = 0
    private var successfulRestoredResponses = 0
    private var transactionRequestBody: Path? = null
    private var transactionResponse: Path? = null
    private val upstreamAddress: InetSocketAddress
    private val listener = ServerSocket()
    private val workers = ThreadPoolExecutor(2, 2, 0, MILLISECONDS, ArrayBlockingQueue<Runnable>(2), { task ->
        Thread(task, "config-ack-$owner-worker-${workerNumbers.incrementAndGet()}").apply { isDaemon = false }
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
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        upstreamAddress = InetSocketAddress(address, upstream.port)
        listener.reuseAddress = false
        listener.bind(InetSocketAddress(address, 0), 2)
        endpoint = URI("http://127.0.0.1:${listener.localPort}")
        record("proxy-ready", mapOf("owner" to owner, "pid" to ProcessHandle.current().pid(),
            "endpoint" to endpoint.toString(), "upstream" to upstream.toString(),
            "healthyUpstreamDeadlineMillis" to 2000, "headerCapBytes" to headerCap, "bodyCapBytes" to bodyCap))
        acceptor = Thread({ acceptLoop() }, "config-ack-$owner-acceptor").apply { isDaemon = false; start() }
        } catch (failure: Throwable) {
            runCatching { listener.close() }
            workers.shutdownNow()
            throw failure
        }
    }

    fun firstOperatorFinished() {
        record("first-operator-finished")
        holdReleased.countDown()
    }

    fun restore() {
        check(heldClosed.await(5, SECONDS)) { "Owned held socket did not close." }
        assertHealthy()
        synchronized(stateLock) {
            check(state == State.READBACK_BLOCKED && blockedHistoryReads == 1 && blockedActiveReads == 0)
            check(observedTransactions == 1 && forwardedTransactions == 1 && completedTransactions == 1 && withheldAcknowledgements == 1)
            state = State.RESTORED
            record("forwarding-restored")
        }
    }

    fun assertHealthy() {
        check(problem.get() == null) { "Fault fixture failed, not a product uncertainty result: ${problem.get()}; evidence=$evidence" }
    }

    fun awaitIdle() {
        val phase = inFlight.arrive()
        inFlight.awaitAdvanceInterruptibly(phase, 5, SECONDS)
        check(clients.isEmpty() && upstreamChannels.isEmpty()) { "Owned proxy exchanges remain active." }
    }

    fun snapshot(label: String): Snapshot {
        require(Regex("[a-z0-9-]{1,24}").matches(label))
        val result = synchronized(stateLock) {
            Snapshot(observedTransactions, forwardedTransactions, completedTransactions, withheldAcknowledgements,
                transactionDownstreamBytes, admissionReads, successfulAdmissionResponses, blockedHistoryReads,
                blockedActiveReads, restoredReads, successfulRestoredResponses, transactionRequestBody,
                transactionResponse, synchronized(eventLock) { events.toList() })
        }
        writeJson(evidence.resolve("$label-snapshot.json"), mapOf(
            "owner" to owner, "endpoint" to endpoint.toString(), "problem" to problem.get(),
            "observedTransactions" to result.observedTransactions, "forwardedTransactions" to result.forwardedTransactions,
            "completedTransactions" to result.completedTransactions, "withheldAcknowledgements" to result.withheldAcknowledgements,
            "transactionDownstreamBytes" to result.transactionDownstreamBytes, "admissionReads" to result.admissionReads,
            "successfulAdmissionResponses" to result.successfulAdmissionResponses, "blockedHistoryReads" to result.blockedHistoryReads,
            "blockedActiveReads" to result.blockedActiveReads, "restoredReads" to result.restoredReads,
            "successfulRestoredResponses" to result.successfulRestoredResponses,
            "transactionRequestBody" to result.transactionRequestBody?.let(::fileRef),
            "transactionResponse" to result.transactionResponse?.let(::fileRef),
            "events" to result.events.map { mapOf("sequence" to it.sequence, "kind" to it.kind,
                "monotonicNanos" to it.monotonicNanos, "utc" to it.utc) },
        ))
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
        record("proxy-closed", mapOf("listenerClosed" to listener.isClosed, "acceptorAlive" to acceptor.isAlive,
            "workersTerminated" to terminated, "forcedWorkerInterrupt" to forcedInterrupt,
            "ownedClients" to clients.size, "ownedUpstreams" to upstreamChannels.size))
        check(!acceptor.isAlive && terminated && !forcedInterrupt && clients.isEmpty() && upstreamChannels.isEmpty()) {
            "Owned proxy listener/workers/sockets did not terminate."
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
                    clients.remove(socket); socket.close()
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
        try {
            val request = request(socket)
            val route = route(request)
            when (route) {
                Route.BLOCK_HISTORY, Route.BLOCK_ACTIVE -> {
                    holdReleased.countDown()
                    val body = "{\"__type\":\"LocalTestReadbackUnavailable\",\"message\":\"Synthetic proxy readback outage.\"}\n".toByteArray(UTF_8)
                    val frame = ("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/x-amz-json-1.0\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\nX-Local-Test-Fault: post-commit-readback-blocked\r\n\r\n").toByteArray(ISO_8859_1) + body
                    writeBytes(evidence.resolve("${request.number}-proxy-negative.bin"), frame)
                    socket.getOutputStream().write(frame); socket.getOutputStream().flush()
                    record("readback-negative-response-sent", mapOf("request" to request.number, "status" to 503,
                        "qualification" to "TEST_PROXY_FAILURE_NOT_A_DYNAMODB_SUCCESS", "bytes" to frame.size))
                }
                else -> {
                    val response = upstream(request, route)
                    if (route == Route.TRANSACTION && response.status == 200) {
                        held = true
                        synchronized(stateLock) {
                            check(state == State.TRANSACTION_IN_FLIGHT)
                            completedTransactions++
                            transactionResponse = evidence.resolve("${request.number}-upstream.bin")
                            record("transaction-upstream-complete", mapOf("request" to request.number,
                                "status" to response.status, "wireBytes" to response.wire.size,
                                "bodyBytes" to response.body.size, "response" to fileRef(checkNotNull(transactionResponse))))
                            withheldAcknowledgements++
                            state = State.ACK_HELD
                            record("transaction-ack-withheld", mapOf("request" to request.number,
                                "downstreamApplicationBytes" to transactionDownstreamBytes))
                        }
                        check(holdReleased.await(25, SECONDS)) { "No readback/operator-completion event released the held ACK socket." }
                    } else {
                        if (route == Route.TRANSACTION) fail("transaction-upstream-status-${response.status}")
                        val frame = downstream(response)
                        // These count complete real upstream responses, before a caller can issue its next request.
                        synchronized(stateLock) {
                            if (route == Route.ADMISSION && response.status == 200) successfulAdmissionResponses++
                            if (route == Route.RESTORED && response.status == 200) successfulRestoredResponses++
                        }
                        socket.getOutputStream().write(frame); socket.getOutputStream().flush()
                        synchronized(stateLock) {
                            if (route == Route.TRANSACTION) transactionDownstreamBytes += frame.size
                        }
                        record("actual-response-relayed", mapOf("request" to request.number, "status" to response.status,
                            "bodySha256" to sha256(response.body), "bodyBytes" to response.body.size))
                    }
                }
            }
        } catch (failure: Exception) {
            if (!closed.get()) fail("exchange-${failure.javaClass.simpleName}: ${failure.message?.take(256)}")
        } finally {
            runCatching { socket.close() }
            clients.remove(socket)
            try {
                if (held) { heldClosed.countDown(); record("held-transaction-socket-closed") }
            } finally { inFlight.arriveAndDeregister() }
        }
    }

    private fun route(request: Request): Route = synchronized(stateLock) {
        if (request.target == transactionTarget) {
            observedTransactions++
            check(observedTransactions == 1) { "Duplicate observed transaction, even if not forwarded." }
            check(state == State.ARMED && admissionReads == 2 && successfulAdmissionResponses == 2)
            val items = request.document.get("TransactItems")
            check(items?.isArray == true && items.size() == 2)
            val addressed = (0 until items.size()).map { index ->
                val put = items.get(index).get("Put")
                check(put?.isObject == true && text(put, "TableName") == table)
                val item = put.get("Item")
                check(text(item.get("pk"), "S") == namespace && text(item.get("operationId"), "S") == operationId)
                text(item.get("sk"), "S")
            }
            check(addressed.toSet() == setOf("active", "activation#$operationId"))
            transactionRequestBody = evidence.resolve("${request.number}-request-body.bin")
            state = State.TRANSACTION_IN_FLIGHT
            record("transaction-observed", mapOf("request" to request.number))
            return@synchronized Route.TRANSACTION
        }
        check(request.target == getTarget)
        check(text(request.document, "TableName") == table && request.document.get("ConsistentRead")?.booleanValue() == true)
        val key = request.document.get("Key")
        check(key?.isObject == true && key.properties().map { it.key }.toSet() == setOf("pk", "sk"))
        check(text(key.get("pk"), "S") == namespace)
        val sort = text(key.get("sk"), "S")
        check(sort in setOf("active", "activation#$operationId"))
        when (state) {
            State.ARMED -> {
                check(sort == if (admissionReads == 0) "activation#$operationId" else "active")
                admissionReads++
                check(admissionReads <= 2)
                record("admission-read-observed", mapOf("request" to request.number, "sortKey" to sort))
                Route.ADMISSION
            }
            State.ACK_HELD, State.READBACK_BLOCKED -> {
                state = State.READBACK_BLOCKED
                if (sort == "activation#$operationId") blockedHistoryReads++ else blockedActiveReads++
                record("readback-blocked", mapOf("request" to request.number, "sortKey" to sort,
                    "forwardedUpstream" to false))
                if (sort == "activation#$operationId") Route.BLOCK_HISTORY else Route.BLOCK_ACTIVE
            }
            State.RESTORED -> {
                check(sort == if (restoredReads == 0) "activation#$operationId" else "active")
                restoredReads++
                check(restoredReads <= 2)
                record("restored-read-observed", mapOf("request" to request.number, "sortKey" to sort))
                Route.RESTORED
            }
            else -> error("Reconciliation before captured transaction completion, or traffic after close.")
        }
    }

    private fun request(socket: Socket): Request {
        val number = requestNumbers.incrementAndGet()
        val deadline = System.nanoTime() + MILLISECONDS.toNanos(2000)
        val input = socket.getInputStream()
        fun next(): Int { socket.soTimeout = remainingMillis(deadline); return input.read() }
        val header = readHeader(::next)
        val lines = String(header, ISO_8859_1).split("\r\n")
        check(lines.first() == "POST / HTTP/1.1")
        val headers = headers(lines.drop(1).dropLast(2))
        check("transfer-encoding" !in headers && "expect" !in headers)
        val size = contentLength(headers)
        check(size <= bodyCap)
        val body = ByteArray(size)
        var offset = 0
        while (offset < body.size) {
            socket.soTimeout = remainingMillis(deadline)
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw EOFException("Incomplete fixture request body")
            offset += count
        }
        val target = checkNotNull(headers["x-amz-target"]?.singleOrNull())
        check(target in setOf(getTarget, transactionTarget))
        val document = json.readTree(UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString())
        check(document.isObject)
        writeBytes(evidence.resolve("$number-request-body.bin"), body)
        writeJson(evidence.resolve("$number-request.json"), mapOf("target" to target,
            "rawRequestSha256" to sha256(header + body), "body" to fileRef(evidence.resolve("$number-request-body.bin")),
            "headersWithoutAuthorization" to headers.filterKeys { it != "authorization" },
            "signedRequestForwarding" to "ORIGINAL_HEADER_AND_BODY_BYTES_NO_HOST_REWRITE"))
        return Request(number, header, body, headers, target, document)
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
                synchronized(stateLock) { if (route == Route.TRANSACTION) forwardedTransactions++ }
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
                        if (count == 0) { buffer.limit(0); await(SelectionKey.OP_READ) }
                        else buffer.flip()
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
                            val line = readLine(::next)
                            val rawSize = line.substringBefore(';')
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
            val value = next(); if (value < 0) throw EOFException("Incomplete fixture HTTP header")
            result.write(value); check(result.size() <= headerCap)
            suffix = (suffix shl 8) or value
            if (suffix == 0x0d0a0d0a) return result.toByteArray()
        }
    }

    private fun readLine(next: () -> Int): String {
        val result = ByteArrayOutputStream()
        while (true) {
            val value = next(); if (value < 0) throw EOFException("Incomplete chunk framing")
            if (value == 13) { check(next() == 10); return result.toString(ISO_8859_1) }
            check(value != 10); result.write(value); check(result.size() <= headerCap)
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
        check(remaining > 0) { "Owned proxy absolute I/O deadline expired." }
        return ((remaining + 999_999L) / 1_000_000L).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun fail(reason: String) {
        problem.compareAndSet(null, reason)
        record("fixture-failure", mapOf("reason" to reason, "qualification" to "NOT_A_PRODUCT_RESULT"))
        holdReleased.countDown()
    }

    private fun record(kind: String, detail: Map<String, Any?> = emptyMap()) = synchronized(eventLock) {
        val event = Event(events.size + 1, kind, System.nanoTime(), Instant.now().toString())
        writeJson(evidence.resolve("event-${event.sequence.toString().padStart(3, '0')}.json"),
            detail + mapOf("sequence" to event.sequence, "kind" to kind, "owner" to owner,
                "monotonicNanos" to event.monotonicNanos, "utc" to event.utc))
        events.add(event)
    }

    private fun text(node: JsonNode?, name: String): String {
        val value = node?.get(name); check(value?.isString == true); return value.stringValue()
    }
    private fun fileRef(path: Path): Map<String, Any> = mapOf("path" to path.toRealPath().toString(),
        "bytes" to Files.size(path), "sha256" to sha256(Files.readAllBytes(path)))
    private fun writeJson(path: Path, value: Any) = writeBytes(path, (json.writeValueAsString(value) + "\n").toByteArray(UTF_8))
    private fun writeBytes(path: Path, bytes: ByteArray) {
        FileChannel.open(path, CREATE_NEW, WRITE).use { file ->
            val data = ByteBuffer.wrap(bytes); while (data.hasRemaining()) file.write(data); file.force(true)
        }
    }
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val headerCap = 32 * 1024
        const val bodyCap = 64 * 1024
        const val getTarget = "DynamoDB_20120810.GetItem"
        const val transactionTarget = "DynamoDB_20120810.TransactWriteItems"
        val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    }
}
