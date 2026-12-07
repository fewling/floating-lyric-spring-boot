package com.floating.lyrics.core.supporters

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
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
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/** Owned numeric-loopback provider simulator. It never invokes the actual Afdian service. */
internal class AfdianDurableHintProviderFixture(
    private val directory: Path,
    private val targetFailure: TargetFailure = TargetFailure.HTTP_403,
    private val maxAcceptedRequests: Int = 8,
) : AutoCloseable {
    enum class TargetFailure { HTTP_403, INCOMPLETE_SPONSOR_PAGE, WITHHELD_SPONSOR_RESPONSE, COMPLETE_SPONSOR_PAGES }

    private data class Window(val id: Int, val label: String, val began: Instant,
        var exactOrderRequested: Boolean = false, var paidOrder: String? = null,
        var latestOrderPage: Boolean = false, var sponsorPage: Int = 0)
    private data class Observed(val window: Int, val target: String, val kind: String, val timestamp: Long, val status: Int?)
    private val listener = ServerSocket()
    private val closed = AtomicBoolean()
    private val restored = AtomicBoolean()
    private val activeSocket = AtomicReference<Socket?>()
    private val activeWindow = AtomicReference<Window?>()
    private val problem = AtomicReference<String?>()
    private val sequence = AtomicInteger()
    private val windows = AtomicInteger()
    private val incompletePages = AtomicInteger()
    private val failedSponsorPages = AtomicInteger()
    private val completeSponsorPages = AtomicInteger()
    private val withheldResponses = AtomicInteger()
    private val observed = CopyOnWriteArrayList<Observed>()
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    private var worker: Thread? = null
    val endpoint: URI

    init {
        check(maxAcceptedRequests in 8..10) { "Owned fixture request cap must be explicitly bounded to8..10." }
        check(signature(AfdianDurableHintOracle.signingVectorParams, AfdianDurableHintOracle.signingVectorTime) ==
            AfdianDurableHintOracle.signingVectorMd5) { "Independent signing-vector prerequisite failed." }
        try {
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 4)
            endpoint = URI("http://127.0.0.1:${listener.localPort}")
            write(directory.resolve("ready.json"), mapOf("endpoint" to endpoint.toString(), "host" to "127.0.0.1",
                "port" to listener.localPort, "ownerJvmPid" to ProcessHandle.current().pid(),
                "startedUtc" to Instant.now().toString(), "headerCapBytes" to 32768, "bodyCapBytes" to 65536,
                "exchangeBudgetMillis" to 5000, "socketReadBudgetMillis" to 2000, "maxAcceptedRequests" to maxAcceptedRequests,
                "qualification" to "SIMULATED_PROVIDER_CURRENT_TIME_SIGNATURES_NOT_LIVE_AFDIAN"))
            worker = Thread({ serve() }, "owned-afdian-durable-provider-${listener.localPort}")
                .apply { isDaemon = false; start() }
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
        try {
            return action().also { completed = true }
        } finally {
            val ended = Instant.now()
            check(activeWindow.compareAndSet(window, null))
            val actual = observed.filter { it.window == window.id }
            write(directory.resolve("invocation-${window.id.toString().padStart(3, '0')}.json"), mapOf(
                "label" to label, "startedUtc" to window.began.toString(), "endedUtc" to ended.toString(),
                "actionCompleted" to completed, "expectedRequests" to expectedRequests,
                "actualRequests" to actual.size, "requestTimestamps" to actual.map { it.timestamp },
                "requestTargets" to actual.map { it.target }, "requestKinds" to actual.map { it.kind },
                "statuses" to actual.map { it.status }, "clockOverride" to false))
            if (completed) {
                assertHealthy()
                check(expectedRequests == null || actual.size == expectedRequests) { "Unexpected provider contact count in owned invocation $label." }
                check(actual.all { it.timestamp in window.began.epochSecond..ended.epochSecond }) {
                    "Request signature time was outside the actual recorded invocation window."
                }
            }
        }
    }

    fun restore() {
        check(activeWindow.get() == null && restored.compareAndSet(false, true))
        write(directory.resolve("restored.json"), mapOf("observedUtc" to Instant.now().toString(),
            "qualification" to "OWNED_PROVIDER_RESPONSE_RESTORED_NO_JOURNAL_RESET_OR_PRODUCT_CLOCK_OVERRIDE"))
    }

    fun assertHealthy() {
        check(problem.get() == null) { "Provider fixture/framing failure is not the intended durability RED: ${problem.get()}" }
    }

    fun requestCount(): Int = observed.size

    fun incompletePageCount(): Int = incompletePages.get()

    fun failedSponsorPageCount(): Int = failedSponsorPages.get()

    fun completeSponsorPageCount(): Int = completeSponsorPages.get()

    fun withheldResponseCount(): Int = withheldResponses.get()

    private fun serve() {
        try {
            while (!closed.get()) {
                val socket = listener.accept()
                activeSocket.set(socket)
                val number = sequence.incrementAndGet()
                val capture = ByteArrayOutputStream()
                try {
                    socket.use {
                        check(number <= maxAcceptedRequests) { "Owned fixture accepted more than its bounded request allowance." }
                        val window = checkNotNull(activeWindow.get()) { "Unexpected provider contact outside an actual invocation." }
                        val deadline = System.nanoTime() + SECONDS.toNanos(5)
                        val input = socket.getInputStream()
                        fun next(): Int {
                            val remaining = deadline - System.nanoTime()
                            check(remaining > 0) { "Provider request exceeded its owned5s framing window." }
                            socket.soTimeout = minOf(2000L, maxOf(1L, MILLISECONDS.convert(remaining, NANOSECONDS))).toInt()
                            return input.read().also { byte ->
                                check(byte >= 0) { "Provider request ended before its declared frame." }
                                capture.write(byte)
                            }
                        }
                        var tail = 0
                        while (tail != 0x0d0a0d0a) {
                            check(capture.size() < 32768) { "Provider headers exceeded32KiB." }
                            tail = (tail shl 8) or next()
                        }
                        val head = capture.toByteArray()
                        val lines = String(head, ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
                        val request = checkNotNull(Regex("POST (/api/open/query-order|/api/open/query-sponsor) HTTP/1\\.[01]")
                            .matchEntire(lines.first())) { "Unexpected provider method/target." }
                        val target = request.groupValues[1]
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
                        check(timestamp in window.began.epochSecond..Instant.now().epochSecond) { "Provider timestamp is not from its actual invocation." }
                        val params = envelope.get("params").stringValue()
                        val event = when (params) {
                            "{\"out_trade_no\":\"${AfdianDurableHintOracle.baselineEvent}\"}" -> AfdianDurableHintOracle.baselineEvent
                            "{\"out_trade_no\":\"${AfdianDurableHintOracle.targetEvent}\"}" -> AfdianDurableHintOracle.targetEvent
                            else -> null
                        }
                        val exactOrderRequest = target == "/api/open/query-order" && event != null
                        val latestOrderRequest = target == "/api/open/query-order" && params == "{\"page\":1}"
                        val pagedTarget = target == "/api/open/query-sponsor" &&
                            window.paidOrder == AfdianDurableHintOracle.targetEvent && !restored.get() &&
                            targetFailure in setOf(TargetFailure.INCOMPLETE_SPONSOR_PAGE, TargetFailure.COMPLETE_SPONSOR_PAGES)
                        val sponsorPage = if (target == "/api/open/query-sponsor") window.sponsorPage + 1 else 0
                        val expectedParams = when {
                            exactOrderRequest -> {
                                check(!window.exactOrderRequested && window.paidOrder == null && !window.latestOrderPage && window.sponsorPage == 0) {
                                    "Exact hint verification must be the first and sole exact order request in this invocation."
                                }
                                params
                            }
                            latestOrderRequest -> {
                                check(window.paidOrder != null && !window.latestOrderPage && window.sponsorPage == 0) {
                                    "Latest paid-order page must follow successful exact hint verification exactly once."
                                }
                                "{\"page\":1}"
                            }
                            target == "/api/open/query-order" -> error("Order lookup used neither an exact admitted hint nor the exact first latest-order page.")
                            else -> {
                                check(window.paidOrder != null && window.latestOrderPage) {
                                    "Sponsor lookup preceded exact hint verification and latest paid-order selection in this invocation."
                                }
                                check(sponsorPage in 1..(if (pagedTarget) 2 else 1)) { "Unexpected sponsor page or page repetition." }
                                "{\"page\":$sponsorPage}"
                            }
                        }
                        val expected = "{\"user_id\":\"${AfdianDurableHintOracle.creator}\",\"params\":" +
                            json.writeValueAsString(expectedParams) + ",\"ts\":$timestamp,\"sign\":\"${signature(expectedParams, timestamp)}\"}"
                        check(body.contentEquals(expected.toByteArray(UTF_8))) { "Exact signed envelope/params differ from independent provider contract." }
                        if (exactOrderRequest) window.exactOrderRequested = true
                        if (sponsorPage > 0) window.sponsorPage = sponsorPage
                        val requestKind = when {
                            exactOrderRequest -> "EXACT_HINT_ORDER"
                            latestOrderRequest -> "LATEST_PAID_ORDER_PAGE"
                            else -> "SPONSOR_PAGE"
                        }
                        for (private in listOf(AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.verificationToken,
                            "PRIVATE_CALLBACK", "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN")) {
                            check(!String(wire, UTF_8).contains(private)) { "Provider request disclosed raw credentials/callback fields." }
                        }
                        val outage = targetFailure == TargetFailure.HTTP_403 && exactOrderRequest &&
                            event == AfdianDurableHintOracle.targetEvent && !restored.get()
                        val incompleteSponsorPage = targetFailure == TargetFailure.INCOMPLETE_SPONSOR_PAGE && pagedTarget && sponsorPage == 1
                        val unavailableSponsorPage = targetFailure == TargetFailure.INCOMPLETE_SPONSOR_PAGE && pagedTarget && sponsorPage == 2
                        val completeSponsorPage = targetFailure == TargetFailure.COMPLETE_SPONSOR_PAGES && pagedTarget
                        val withholdSponsorResponse = targetFailure == TargetFailure.WITHHELD_SPONSOR_RESPONSE &&
                            target == "/api/open/query-sponsor" && window.paidOrder == AfdianDurableHintOracle.targetEvent && !restored.get()
                        val status = when { outage -> 403; unavailableSponsorPage -> 503; else -> 200 }
                        val response = when {
                            outage -> "{\"ec\":403,\"em\":\"PRIVATE_PROVIDER_WAF_OUTAGE\"}"
                            unavailableSponsorPage -> "{\"ec\":503,\"em\":\"PRIVATE_PROVIDER_SECOND_PAGE_UNAVAILABLE\"}"
                            target == "/api/open/query-order" -> {
                                if (exactOrderRequest) window.paidOrder = checkNotNull(event)
                                else window.latestOrderPage = true
                                // The independent one-row order oracle is also the entire newest-first page for this regression fixture.
                                if (window.paidOrder == AfdianDurableHintOracle.baselineEvent) AfdianDurableHintOracle.baselineOrder else AfdianDurableHintOracle.targetOrder
                            }
                            window.paidOrder == AfdianDurableHintOracle.baselineEvent -> AfdianDurableHintOracle.baselineSponsor
                            incompleteSponsorPage -> incompleteSponsorResponse()
                            completeSponsorPage -> completeSponsorResponse(sponsorPage)
                            else -> AfdianDurableHintOracle.targetSponsor
                        }.toByteArray(UTF_8)
                        Files.write(directory.resolve("$number-request-wire.bin"), wire, CREATE_NEW)
                        write(directory.resolve("$number-request.json"), mapOf("invocationId" to window.id,
                            "target" to target, "requestKind" to requestKind, "params" to expectedParams, "headers" to headers, "timestamp" to timestamp,
                            "bodyBytes" to body.size, "bodySha256" to sha256(body), "receivedUtc" to Instant.now().toString()))
                        if (withholdSponsorResponse) {
                            // A null observed status means no HTTP response was sent, not a fabricated status code.
                            observed.add(Observed(window.id, target, requestKind, timestamp, null))
                            awaitClientEndWithoutResponse(socket, deadline, number, target)
                        } else {
                            val reason = when (status) { 200 -> "OK"; 403 -> "Forbidden"; 503 -> "Service Unavailable"; else -> error("Unexpected fixture status.") }
                            val frame = ("HTTP/1.1 $status $reason\r\n" +
                                "Content-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(ISO_8859_1) + response
                            Files.write(directory.resolve("$number-response-wire.bin"), frame, CREATE_NEW)
                            if (incompleteSponsorPage) {
                                val data = json.readTree(response).get("data")
                                write(directory.resolve("$number-partial-page.json"), mapOf("target" to target,
                                    "httpStatus" to status, "actualTotalPage" to data.get("total_page").intValue(),
                                    "actualTotalCount" to data.get("total_count").intValue(),
                                    "actualListSize" to data.get("list").size(), "responseBodySha256" to sha256(response),
                                    "synthetic" to true))
                            }
                            if (unavailableSponsorPage) {
                                write(directory.resolve("$number-unavailable-page.json"), mapOf("target" to target,
                                    "httpStatus" to status, "requestedPage" to sponsorPage,
                                    "responseBodySha256" to sha256(response), "synthetic" to true))
                            }
                            if (completeSponsorPage) {
                                val data = json.readTree(response).get("data")
                                write(directory.resolve("$number-complete-page.json"), mapOf("target" to target,
                                    "httpStatus" to status, "requestedPage" to sponsorPage,
                                    "actualTotalPage" to data.get("total_page").intValue(),
                                    "actualTotalCount" to data.get("total_count").intValue(),
                                    "actualListSize" to data.get("list").size(), "responseBodySha256" to sha256(response),
                                    "synthetic" to true))
                            }
                            observed.add(Observed(window.id, target, requestKind, timestamp, status))
                            socket.getOutputStream().write(frame)
                            socket.getOutputStream().flush()
                            write(directory.resolve("$number-response-sent.json"), mapOf("status" to status,
                                "wireBytes" to frame.size, "sentUtc" to Instant.now().toString()))
                            if (incompleteSponsorPage) incompletePages.incrementAndGet()
                            if (unavailableSponsorPage) failedSponsorPages.incrementAndGet()
                            if (completeSponsorPage) completeSponsorPages.incrementAndGet()
                        }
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            listener.close()
        } finally {
            try {
                activeSocket.get()?.close()
            } finally {
                worker?.join(3000)
                write(directory.resolve("stopped.json"), mapOf("endpoint" to endpoint.toString(),
                    "host" to "127.0.0.1", "port" to endpoint.port, "ownerJvmPid" to ProcessHandle.current().pid(),
                    "endedUtc" to Instant.now().toString(), "listenerClosed" to listener.isClosed,
                    "workerAlive" to (worker?.isAlive ?: false), "activeOwnedSocket" to (activeSocket.get() != null),
                    "acceptedConnections" to sequence.get(), "completedRequests" to observed.size,
                    "fixtureProblem" to problem.get()))
                check(listener.isClosed && worker?.isAlive != true && activeSocket.get() == null) {
                    "Owned provider fixture did not close normally."
                }
            }
        }
    }

    private fun awaitClientEndWithoutResponse(socket: Socket, deadline: Long, number: Int, target: String) {
        val startedNanos = System.nanoTime()
        val startedUtc = Instant.now()
        val input = socket.getInputStream()
        check(!socket.isClosed && socket.isConnected)
        while (true) {
            val remaining = deadline - System.nanoTime()
            check(remaining > 0) { "Silent fixture reached its own5s limit before observing the real client end." }
            socket.soTimeout = minOf(2000L, maxOf(1L, MILLISECONDS.convert(remaining, NANOSECONDS))).toInt()
            try {
                check(input.read() == -1) { "Unexpected trailing bytes after the exact signed sponsor request." }
                break
            } catch (_: SocketTimeoutException) {
                // Observation polling does not close the socket or release a response. The client owns its deadline.
                check(System.nanoTime() < deadline) { "Silent fixture exhausted its own bound without client EOF." }
            }
        }
        val endedNanos = System.nanoTime()
        check(endedNanos < deadline && !socket.isClosed) { "Client end was not observed while the fixture socket remained open." }
        write(directory.resolve("$number-response-withheld.json"), mapOf("target" to target, "httpStatus" to null,
            "responseBytesSent" to 0, "clientEndedBeforeFixtureDeadline" to true, "serverSocketOpenAtClientEnd" to true,
            "holdingStartedUtc" to startedUtc.toString(), "clientEndedUtc" to Instant.now().toString(),
            "heldNanos" to endedNanos - startedNanos, "fixtureExchangeBudgetMillis" to 5000,
            "synthetic" to true, "clockOverride" to false,
            "qualification" to "LOCAL_REAL_READ_STAGE_DEADLINE_NO_HTTP_RESPONSE_NOT_TOTAL_BUDGET_OR_LIVE_PROVIDER"))
        withheldResponses.incrementAndGet()
    }

    private fun incompleteSponsorResponse(): String = pagedSponsorResponse(AfdianDurableHintOracle.targetSponsor, true)

    private fun completeSponsorResponse(page: Int): String {
        check(page in 1..2)
        // The provider default is20 per page. Twenty nonmatching rows must precede the sole target on page2.
        return pagedSponsorResponse(if (page == 1) AfdianDurableHintOracle.baselineSponsor else AfdianDurableHintOracle.targetSponsor, page == 1)
    }

    private fun pagedSponsorResponse(literal: String, includeDecoys: Boolean): String {
        val root = json.readTree(literal)
        val data = root.get("data") as ObjectNode
        val rows = data.get("list") as ArrayNode
        check(data.get("total_page").intValue() == 1 && data.get("total_count").intValue() == 1 && rows.size() == 1) {
            "Independent single-sponsor oracle prerequisite changed."
        }
        if (includeDecoys) repeat(19) { index ->
            val row = (json.readTree(AfdianDurableHintOracle.baselineSponsor).get("data").get("list").get(0) as ObjectNode).deepCopy()
            (row.get("user") as ObjectNode).put("user_id", "synthetic-page-decoy-${(index + 1).toString().padStart(2, '0')}")
            rows.add(row)
        }
        data.put("total_page", 2).put("total_count", 21)
        return json.writeValueAsString(root)
    }

    private fun signature(params: String, timestamp: Long): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("MD5").digest((AfdianDurableHintOracle.apiToken + "params" + params +
            "ts" + timestamp + "user_id" + AfdianDurableHintOracle.creator).toByteArray(UTF_8)))
    private fun sha256(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun write(path: Path, value: Any) = Files.writeString(path, json.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
}
