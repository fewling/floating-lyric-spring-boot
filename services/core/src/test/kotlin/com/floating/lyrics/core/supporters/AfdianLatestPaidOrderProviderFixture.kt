package com.floating.lyrics.core.supporters

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Four real signed verifications, maximum12 requests, to this original numeric-loopback listener only. */
internal class AfdianLatestPaidOrderProviderFixture(
    private val directory: Path,
    private val initialOrderPages: List<String> = listOf(AfdianLatestPaidOrderOracle.prefixB),
) : AutoCloseable {
    private data class Window(val id: Int, val label: String, val began: Instant,
        var hint: String? = null, var prefixPages: Int = 0, var sponsor: Boolean = false)
    private data class Observation(val window: Int, val target: String, val params: String, val timestamp: Long)
    private val listener = ServerSocket()
    private val closed = AtomicBoolean()
    private val advanced = AtomicBoolean()
    private val activeSocket = AtomicReference<Socket?>()
    private val activeWindow = AtomicReference<Window?>()
    private val problem = AtomicReference<String?>()
    private val sequence = AtomicInteger()
    private val windows = AtomicInteger()
    private val observed = CopyOnWriteArrayList<Observation>()
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    private var worker: Thread? = null
    val endpoint: URI

    init {
        require(initialOrderPages.size in 1..4)
        check(signature(AfdianLatestPaidOrderOracle.signingVectorParams, AfdianLatestPaidOrderOracle.signingVectorTime) ==
            AfdianLatestPaidOrderOracle.signingVectorMd5) { "Independent signing-vector prerequisite failed." }
        try {
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 4)
            endpoint = URI("http://127.0.0.1:${listener.localPort}")
            write(directory.resolve("ready.json"), mapOf("endpoint" to endpoint.toString(), "host" to "127.0.0.1",
                "port" to endpoint.port, "ownerJvmPid" to ProcessHandle.current().pid(), "startedUtc" to Instant.now().toString(),
                "headerCapBytes" to 32768, "bodyCapBytes" to 65536, "exchangeBudgetMillis" to 5000,
                "socketReadBudgetMillis" to 2000, "maxAcceptedRequests" to 12,
                "qualification" to "SIMULATED_PROVIDER_REAL_CURRENT_SIGNATURE_TIMES_NOT_LIVE_AFDIAN"))
            worker = Thread({ serve() }, "owned-afdian-latest-provider-${endpoint.port}").apply { isDaemon = false; start() }
        } catch (failure: Throwable) {
            listener.close()
            worker?.join(3000)
            throw failure
        }
    }

    fun <T> invocation(label: String, expectedRequests: Int? = null, action: () -> T): T {
        val window = Window(windows.incrementAndGet(), label, Instant.now())
        check(activeWindow.compareAndSet(null, window)) { "Provider invocation windows must not overlap." }
        var completed = false
        try { return action().also { completed = true } }
        finally {
            val ended = Instant.now()
            check(activeWindow.compareAndSet(window, null))
            val actual = observed.filter { it.window == window.id }
            write(directory.resolve("invocation-${window.id.toString().padStart(3, '0')}.json"), mapOf(
                "label" to label, "startedUtc" to window.began.toString(), "endedUtc" to ended.toString(),
                "actionCompleted" to completed, "expectedRequests" to expectedRequests, "actualRequests" to actual.size,
                "requestTimestamps" to actual.map { it.timestamp }, "targets" to actual.map { it.target },
                "params" to actual.map { it.params }, "businessClockOverride" to false))
            if (completed) {
                assertHealthy()
                check(expectedRequests == null || actual.size == expectedRequests) { "Unexpected owned provider count in $label." }
                check(actual.all { it.timestamp in window.began.epochSecond..ended.epochSecond }) {
                    "Actual signature time was outside its recorded invocation."
                }
            }
        }
    }

    fun advance() {
        check(activeWindow.get() == null && advanced.compareAndSet(false, true))
        write(directory.resolve("advanced.json"), mapOf("observedUtc" to Instant.now().toString(),
            "canonicalOrderId" to AfdianLatestPaidOrderOracle.canonicalC,
            "qualification" to "OWNED_PROVIDER_STATE_ADVANCED_NOT_JOURNAL_OR_CLOCK_EDIT"))
    }

    fun requestCount(): Int = observed.size
    fun prefixCount(): Int = observed.count { it.target == "/api/open/query-order" && it.params == "{\"page\":1}" }
    fun assertHealthy() { check(problem.get() == null) { "Fixture/framing failure is not the semantic RED: ${problem.get()}" } }

    private fun serve() {
        try {
            while (!closed.get()) {
                val socket = listener.accept()
                activeSocket.set(socket)
                val number = sequence.incrementAndGet()
                val capture = ByteArrayOutputStream()
                try {
                    socket.use {
                        check(number <= 12) { "Owned provider exceeded its fixed12-request allowance." }
                        val window = checkNotNull(activeWindow.get()) { "Unexpected provider contact outside an invocation." }
                        val deadline = System.nanoTime() + SECONDS.toNanos(5)
                        val input = socket.getInputStream()
                        fun next(): Int {
                            val remaining = deadline - System.nanoTime()
                            check(remaining > 0) { "Provider request exceeded its owned5s framing window." }
                            socket.soTimeout = minOf(2000L, maxOf(1L, MILLISECONDS.convert(remaining, NANOSECONDS))).toInt()
                            return input.read().also { check(it >= 0); capture.write(it) }
                        }
                        var tail = 0
                        while (tail != 0x0d0a0d0a) {
                            check(capture.size() < 32768)
                            tail = (tail shl 8) or next()
                        }
                        val head = capture.toByteArray()
                        val lines = String(head, ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
                        val target = checkNotNull(Regex("POST (/api/open/query-order|/api/open/query-sponsor) HTTP/1\\.[01]")
                            .matchEntire(lines.first())).groupValues[1]
                        val headers = lines.drop(1).map { line ->
                            val colon = line.indexOf(':')
                            check(colon > 0)
                            line.substring(0, colon).lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
                        }.groupBy({ it.first }, { it.second })
                        check(headers["transfer-encoding"] == null && headers["authorization"] == null && headers["proxy-authorization"] == null)
                        check(headers["host"] == listOf(endpoint.rawAuthority) && headers["content-type"] == listOf("application/json"))
                        check(headers["user-agent"] == listOf(AfdianDurableHintOracle.userAgent))
                        val lengthText = checkNotNull(headers["content-length"]?.singleOrNull())
                        check(Regex("0|[1-9][0-9]{0,4}").matches(lengthText))
                        val length = lengthText.toInt()
                        check(length in 1..65536)
                        repeat(length) { next() }
                        val wire = capture.toByteArray()
                        val body = wire.copyOfRange(head.size, wire.size)
                        val envelope = json.readTree(body)
                        val timestamp = envelope.get("ts").decimalValue().longValueExact()
                        check(timestamp in window.began.epochSecond..Instant.now().epochSecond)
                        val params = envelope.get("params").stringValue()
                        val response = response(window, target, params).toByteArray(UTF_8)
                        val expected = "{\"user_id\":\"${AfdianLatestPaidOrderOracle.creator}\",\"params\":" +
                            json.writeValueAsString(params) + ",\"ts\":$timestamp,\"sign\":\"${signature(params, timestamp)}\"}"
                        check(body.contentEquals(expected.toByteArray(UTF_8))) { "Exact signed params/envelope differ from independent vectors." }
                        for (private in listOf(AfdianLatestPaidOrderOracle.apiToken, AfdianLatestPaidOrderOracle.verificationToken,
                            "PRIVATE_", "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN")) {
                            check(!String(wire, UTF_8).contains(private)) { "Provider request disclosed private callback/credentials." }
                        }
                        Files.write(directory.resolve("$number-request-wire.bin"), wire, CREATE_NEW)
                        write(directory.resolve("$number-request.json"), mapOf("invocationId" to window.id, "target" to target,
                            "headers" to headers, "params" to params, "timestamp" to timestamp,
                            "bodyBytes" to body.size, "bodySha256" to sha256(body), "receivedUtc" to Instant.now().toString()))
                        val frame = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n").toByteArray(ISO_8859_1) + response
                        Files.write(directory.resolve("$number-response-wire.bin"), frame, CREATE_NEW)
                        observed.add(Observation(window.id, target, params, timestamp))
                        socket.getOutputStream().write(frame)
                        socket.getOutputStream().flush()
                        write(directory.resolve("$number-response-sent.json"), mapOf("status" to 200,
                            "wireBytes" to frame.size, "bodySha256" to sha256(response), "sentUtc" to Instant.now().toString()))
                    }
                } finally {
                    Files.write(directory.resolve("$number-observed-prefix.bin"), capture.toByteArray(), CREATE_NEW)
                    activeSocket.compareAndSet(socket, null)
                }
            }
        } catch (failure: Exception) {
            if (!closed.get()) problem.compareAndSet(null, failure.javaClass.simpleName + ": " + failure.message?.take(256))
        }
    }

    private fun response(window: Window, target: String, params: String): String {
        if (target == "/api/open/query-sponsor") {
            check(window.hint != null && !window.sponsor && params == "{\"page\":1}")
            // Unchanged production must receive a valid exact→sponsor pair before the semantic RED.
            window.sponsor = true
            return if (advanced.get()) AfdianLatestPaidOrderOracle.sponsorC else AfdianLatestPaidOrderOracle.sponsorB
        }
        val requestedPage = (1..4).singleOrNull { params == "{\"page\":$it}" }
        if (requestedPage != null) {
            val pages = if (advanced.get()) listOf(AfdianLatestPaidOrderOracle.prefixC) else initialOrderPages
            check(window.hint != null && !window.sponsor && requestedPage == window.prefixPages + 1 && requestedPage <= pages.size)
            window.prefixPages = requestedPage
            return pages[requestedPage - 1]
        }
        check(window.hint == null && window.prefixPages == 0 && !window.sponsor)
        val hint = AfdianLatestPaidOrderOracle.hints.singleOrNull { params == "{\"out_trade_no\":\"${it.event}\"}" }
            ?: error("Order lookup did not use an exact authenticated hint or default-size prefix page1.")
        if (hint in listOf(AfdianLatestPaidOrderOracle.a, AfdianLatestPaidOrderOracle.e)) check(!advanced.get())
        else check(advanced.get())
        window.hint = hint.event
        val order = when (hint) {
            AfdianLatestPaidOrderOracle.a -> AfdianLatestPaidOrderOracle.orderA
            AfdianLatestPaidOrderOracle.e -> AfdianLatestPaidOrderOracle.orderE
            AfdianLatestPaidOrderOracle.c -> AfdianLatestPaidOrderOracle.orderC
            AfdianLatestPaidOrderOracle.d -> AfdianLatestPaidOrderOracle.orderD
            else -> error("Unreachable synthetic hint.")
        }
        return "{\"ec\":200,\"data\":{\"list\":[$order],\"total_page\":1,\"total_count\":1},\"em\":\"PRIVATE_PROVIDER_MESSAGE\"}"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { listener.close() }
        finally {
            try { activeSocket.get()?.close() }
            finally {
                worker?.join(3000)
                write(directory.resolve("stopped.json"), mapOf("endpoint" to endpoint.toString(),
                    "ownerJvmPid" to ProcessHandle.current().pid(), "endedUtc" to Instant.now().toString(),
                    "listenerClosed" to listener.isClosed, "workerAlive" to (worker?.isAlive ?: false),
                    "activeOwnedSocket" to (activeSocket.get() != null), "acceptedConnections" to sequence.get(),
                    "completedRequests" to observed.size, "fixtureProblem" to problem.get()))
                check(listener.isClosed && worker?.isAlive != true && activeSocket.get() == null) { "Owned fixture did not close normally." }
            }
        }
    }

    private fun signature(params: String, timestamp: Long): String = HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
        .digest((AfdianLatestPaidOrderOracle.apiToken + "params" + params + "ts" + timestamp + "user_id" +
            AfdianLatestPaidOrderOracle.creator).toByteArray(UTF_8)))
    private fun sha256(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun write(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
}
