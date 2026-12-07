package com.floating.lyrics.core.supporters

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.Locale
import tools.jackson.databind.JsonNode

/** Only already verified provider trees enter the mapper; callback user/name/status/money never do. */
internal data class LocalAfdianVerifiedSource(
    val order: JsonNode,
    val sponsor: JsonNode,
    val provenance: LocalAfdianSourceProvenance,
)

/** Exact paid hint, bounded newest-first order prefix, complete sponsors; one deadline, no retries. */
internal class LocalAfdianProvider(private val endpoint: URI, private val creator: String, private val apiToken: String) {
    init {
        require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" && endpoint.port in 1024..65535 &&
            endpoint.rawAuthority == "127.0.0.1:${endpoint.port}" && endpoint.rawPath in setOf("", "/") &&
            endpoint.rawQuery == null && endpoint.rawFragment == null && endpoint.rawUserInfo == null &&
            creator.length in 1..128 && creator.startsWith("synthetic-") && creator.all { it.isLetterOrDigit() && it.code < 128 || it in "_-" } &&
            apiToken.length in 16..128 && apiToken.startsWith("synthetic-only-") && apiToken.all { it.code in 0x21..0x7e }) {
            "Synthetic Afdian local configuration is invalid."
        }
    }

    fun verify(outTradeNo: String, at: Instant): LocalAfdianVerifiedSource = try {
        val deadline = System.nanoTime() + providerBudgetNanos
        val orderParams = SupporterCatalogFormat.mapper.createObjectNode().put("out_trade_no", outTradeNo)
        val orders = page(post("/api/open/query-order", orderParams, at.epochSecond, deadline))
        if (orders.size() != 1) unavailable()
        val order = orders.get(0) ?: unavailable()
        val orderUser = text(order.get("user_id")) ?: unavailable()
        if (text(order.get("out_trade_no")) != outTradeNo || number(order.get("status")) != 2.0) unavailable()
        val selected = latestPaidOrder(orderUser, at.epochSecond, deadline)
        val sponsor = sponsor(orderUser, at.epochSecond, deadline)
        val source = LocalAfdianVerifiedSource(selected.value, sponsor, LocalAfdianSourceProvenance(outTradeNo,
            text(selected.value.get("out_trade_no")) ?: unavailable(), selected.page))
        remaining(deadline)
        source
    } catch (safe: LocalAfdianRejected) {
        throw safe
    } catch (_: Exception) {
        unavailable()
    }

    private fun post(path: String, parameters: JsonNode, timestamp: Long, deadline: Long): JsonNode {
        remaining(deadline)
        val params = SupporterCatalogFormat.mapper.writeValueAsString(parameters)
        val signingText = apiToken + "params" + params + "ts" + timestamp + "user_id" + creator
        val sign = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(signingText.toByteArray(UTF_8)))
        val request = SupporterCatalogFormat.mapper.createObjectNode().put("user_id", creator).put("params", params)
            .put("ts", timestamp).put("sign", sign)
        val payload = SupporterCatalogFormat.encode(request)
        if (payload.size > bodyCap) unavailable()
        val frame = ("POST $path HTTP/1.1\r\nHost: ${endpoint.rawAuthority}\r\n" +
            "Content-Type: application/json\r\nUser-Agent: $userAgent\r\nAccept-Encoding: identity\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(ISO_8859_1) + payload
        val response = exchange(frame, deadline)
        remaining(deadline)
        val root = SupporterCatalogFormat.decodeJson(response, bodyCap)
        if (!root.isObject || number(root.get("ec")) != 200.0) unavailable()
        val data = root.get("data")
        if (data?.isObject != true) unavailable()
        remaining(deadline)
        return data
    }

    private fun page(data: JsonNode): JsonNode {
        val list = data.get("list")
        if (list?.isArray != true || SupporterCatalogFormat.exactLong(data.get("total_page")) != 1L ||
            SupporterCatalogFormat.exactLong(data.get("total_count")) != list.size().toLong()) unavailable()
        return list // The exact order lookup still requires a complete single result page.
    }

    private data class SelectedOrder(val value: JsonNode, val page: Int)

    /** Prefix position, not trade-number text or aggregate payment dates, supplies latest-order authority. */
    private fun latestPaidOrder(userId: String, timestamp: Long, deadline: Long): SelectedOrder {
        var totalPages = 0L
        var totalCount = 0L
        val identities = mutableSetOf<String>()
        for (pageNumber in 1..LocalAfdianSourceProvenance.maxOrderPages) {
            val params = SupporterCatalogFormat.mapper.createObjectNode().put("page", pageNumber)
            val data = post("/api/open/query-order", params, timestamp, deadline)
            val pages = SupporterCatalogFormat.exactLong(data.get("total_page"))
            val count = SupporterCatalogFormat.exactLong(data.get("total_count"))
            // Bound visited work, not the creator's lifetime order history. Division avoids overflow.
            val expectedPages = count / orderPageSize + if (count % orderPageSize == 0L) 0L else 1L
            if (count < 1L || pages != expectedPages) unavailable()
            if (pageNumber == 1) {
                totalPages = pages
                totalCount = count
            } else if (pages != totalPages || count != totalCount) unavailable()
            val list = data.get("list")
            val expectedSize = minOf(orderPageSize.toLong(), totalCount - (pageNumber - 1L) * orderPageSize)
            if (list?.isArray != true || list.size().toLong() != expectedSize) unavailable()
            var selected: JsonNode? = null
            for (candidate in list) {
                remaining(deadline)
                if (!candidate.isObject) unavailable()
                val identity = text(candidate.get("out_trade_no")) ?: unavailable()
                val owner = text(candidate.get("user_id")) ?: unavailable()
                val status = SupporterCatalogFormat.exactLong(candidate.get("status"))
                if (!identities.add(identity)) unavailable()
                if (selected == null && owner == userId && status == 2L) selected = candidate
            }
            remaining(deadline)
            if (selected != null) return SelectedOrder(selected, pageNumber)
            if (pageNumber.toLong() == totalPages) unavailable()
        }
        unavailable()
    }

    /** A match in an early page is not success until the complete bounded traversal validates. */
    private fun sponsor(userId: String, timestamp: Long, deadline: Long): JsonNode {
        var totalPages = 0L
        var totalCount = 0L
        val identities = mutableSetOf<String>()
        var match: JsonNode? = null
        for (pageNumber in 1..maxSponsorPages) {
            val params = SupporterCatalogFormat.mapper.createObjectNode().put("page", pageNumber)
            val data = post("/api/open/query-sponsor", params, timestamp, deadline)
            val pages = SupporterCatalogFormat.exactLong(data.get("total_page"))
            val count = SupporterCatalogFormat.exactLong(data.get("total_count"))
            if (pages !in 1L..maxSponsorPages.toLong() || count !in 1L..maxSponsorRecords.toLong() ||
                pages != (count + sponsorPageSize - 1) / sponsorPageSize) unavailable()
            if (pageNumber == 1) {
                totalPages = pages
                totalCount = count
            } else if (pages != totalPages || count != totalCount) unavailable()
            val list = data.get("list")
            val expectedSize = minOf(sponsorPageSize.toLong(), totalCount - (pageNumber - 1L) * sponsorPageSize)
            if (list?.isArray != true || list.size().toLong() != expectedSize) unavailable()
            for (candidate in list) {
                remaining(deadline)
                val user = candidate.get("user")
                if (!candidate.isObject || user?.isObject != true) unavailable()
                val identity = text(user.get("user_id")) ?: unavailable()
                if (!identities.add(identity)) unavailable()
                if (identity == userId) match = candidate
            }
            if (pageNumber.toLong() == totalPages) {
                if (identities.size.toLong() != totalCount) unavailable()
                remaining(deadline)
                return match ?: unavailable()
            }
        }
        unavailable()
    }

    private fun exchange(request: ByteArray, deadline: Long): ByteArray {
        remaining(deadline)
        SocketChannel.open().use { channel ->
            channel.configureBlocking(false)
            Selector.open().use { selector ->
                fun await(interest: Int, limit: Long) {
                    channel.register(selector, interest)
                    selector.select(remainingMillis(limit))
                    selector.selectedKeys().clear()
                    remaining(limit)
                }
                // Numeric address construction bypasses DNS. SocketChannel has no proxy selection or HTTP retry machinery.
                val address = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), endpoint.port)
                val connectDeadline = stageDeadline(deadline, connectBudgetNanos)
                if (!channel.connect(address)) while (!channel.finishConnect()) await(SelectionKey.OP_CONNECT, connectDeadline)
                remaining(connectDeadline)
                val output = ByteBuffer.wrap(request)
                while (output.hasRemaining()) {
                    remaining(deadline)
                    if (channel.write(output) == 0) await(SelectionKey.OP_WRITE, deadline)
                }
                remaining(deadline)
                val readDeadline = stageDeadline(deadline, readBudgetNanos)
                val buffer = ByteBuffer.allocate(4096).apply { limit(0) }
                fun next(): Int {
                    remaining(readDeadline)
                    while (!buffer.hasRemaining()) {
                        buffer.clear()
                        val count = channel.read(buffer)
                        if (count < 0) return -1
                        if (count == 0) { buffer.limit(0); await(SelectionKey.OP_READ, readDeadline) }
                        else buffer.flip()
                    }
                    return buffer.get().toInt() and 255
                }
                var overhead = 0
                fun framingByte(): Int {
                    if (++overhead > headerCap) unavailable()
                    return next().also { if (it < 0) unavailable() }
                }
                fun line(): String {
                    val bytes = ByteArrayOutputStream()
                    while (true) {
                        val value = framingByte()
                        if (value == 13) {
                            if (framingByte() != 10) unavailable()
                            return bytes.toString(ISO_8859_1)
                        }
                        if (value == 10 || value == 127 || value < 32 && value != 9) unavailable()
                        bytes.write(value)
                    }
                }
                val status = line().split(' ', limit = 3)
                if (status.size < 2 || status[0] !in setOf("HTTP/1.0", "HTTP/1.1") ||
                    !Regex("[1-5][0-9]{2}").matches(status[1]) || status[1].toInt() !in 200..299) unavailable()
                val headers = linkedMapOf<String, MutableList<String>>()
                fun header(value: String): Pair<String, String> {
                    val colon = value.indexOf(':')
                    if (colon <= 0 || !fieldName.matches(value.substring(0, colon))) unavailable()
                    return value.substring(0, colon).lowercase(Locale.ROOT) to value.substring(colon + 1).trim()
                }
                while (true) {
                    val value = line()
                    if (value.isEmpty()) break
                    val (name, content) = header(value)
                    headers.getOrPut(name) { mutableListOf() }.add(content)
                }
                fun single(name: String): String? {
                    val values = headers[name] ?: return null
                    if (values.size != 1) unavailable()
                    return values.single()
                }
                val encoding = single("content-encoding")
                if (encoding != null && !encoding.equals("identity", ignoreCase = true)) unavailable()
                val length = single("content-length")
                val transfer = single("transfer-encoding")
                if (length != null && transfer != null) unavailable()
                val body = ByteArrayOutputStream()
                fun append(count: Int) {
                    if (count < 0 || count > bodyCap - body.size()) unavailable()
                    repeat(count) { body.write(next().also { if (it < 0) unavailable() }) }
                }
                when {
                    transfer != null -> {
                        if (!transfer.equals("chunked", ignoreCase = true)) unavailable()
                        while (true) {
                            val sizeText = line().substringBefore(';')
                            if (!Regex("[0-9a-fA-F]{1,8}").matches(sizeText)) unavailable()
                            val count = sizeText.toLong(16)
                            if (count > bodyCap - body.size()) unavailable()
                            if (count == 0L) {
                                while (true) {
                                    val trailer = line()
                                    if (trailer.isEmpty()) break
                                    if (header(trailer).first in setOf("content-length", "transfer-encoding", "content-encoding")) unavailable()
                                }
                                break
                            }
                            append(count.toInt())
                            if (framingByte() != 13 || framingByte() != 10) unavailable()
                        }
                    }
                    length != null -> {
                        if (!Regex("0|[1-9][0-9]{0,4}").matches(length)) unavailable()
                        append(length.toInt())
                    }
                    else -> while (true) {
                        val value = next()
                        if (value < 0) break
                        if (body.size() >= bodyCap) unavailable()
                        body.write(value)
                    }
                }
                remaining(readDeadline)
                remaining(deadline)
                return body.toByteArray()
            }
        }
    }

    private fun stageDeadline(deadline: Long, cap: Long): Long = System.nanoTime() + minOf(remaining(deadline), cap)
    private fun remaining(deadline: Long): Long = (deadline - System.nanoTime()).also { if (it <= 0) unavailable() }
    private fun remainingMillis(deadline: Long): Long = (remaining(deadline) + 999_999L) / 1_000_000L
    private fun number(value: JsonNode?): Double? = if (value?.isNumber == true) value.doubleValue().takeIf { it.isFinite() } else null
    private fun text(value: JsonNode?): String? = if (value?.isString == true) value.stringValue().takeIf { it.isNotEmpty() } else null
    private fun unavailable(): Nothing = throw LocalAfdianRejected(LocalAfdianFailure.UNAVAILABLE)

    companion object {
        private const val orderPageSize = 50
        private const val sponsorPageSize = 20
        private const val maxSponsorPages = 4
        private const val maxSponsorRecords = sponsorPageSize * maxSponsorPages
        private const val providerBudgetNanos = 5_000_000_000L
        private const val connectBudgetNanos = 1_000_000_000L
        private const val readBudgetNanos = 2_000_000_000L
        private const val bodyCap = 65_536
        private const val headerCap = 32_768
        private val fieldName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private const val userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
