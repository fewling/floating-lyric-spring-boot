package com.floating.lyrics.core.supporters

import com.floating.lyrics.core.CoreApplication
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Only a retained original Process owns termination. Numeric PID observations never become signal authority. */
internal class AfdianProducerInterruptionProcess private constructor(
    private val process: Process,
    private val reader: Thread,
    private val ready: CompletableFuture<JsonNode>,
    private val readerProblem: AtomicReference<Throwable?>,
    val artifacts: Path,
    private val started: Instant,
) : AutoCloseable {
    private var readiness: JsonNode? = null
    private var finished = false
    private var termination: JsonNode? = null
    val pid: Long get() = process.pid()
    val isAlive: Boolean get() = process.isAlive
    val endpoint: URI get() = URI(checkNotNull(readiness).get("endpoint").stringValue())

    fun awaitReady(): JsonNode {
        val value = ready.get(45, SECONDS)
        check(process.isAlive && value.get("pid").longValue() == process.pid()) { "Original Spring child/readiness PID mismatch." }
        check(value.get("contextActive").booleanValue())
        check(value.get("profile").stringValue() == "local-supporter-store")
        val address = URI(value.get("endpoint").stringValue())
        requireLoopback(address)
        check(address.port == value.get("port").intValue())
        check(value == producerJson.readTree(Files.readAllBytes(artifacts.resolve("q.json"))))
        check(readerProblem.get() == null)
        readiness = value
        writeProducer(artifacts.resolve("readiness-observed.json"), mapOf("pid" to process.pid(),
            "originalProcessAlive" to process.isAlive, "observedUtc" to Instant.now().toString(),
            "actualReadiness" to value, "readinessBudgetSeconds" to 45))
        return value
    }

    fun terminateDeliberately(): JsonNode {
        check(readiness != null && process.isAlive) { "Deliberate interruption requires the actual ready original producer to be alive." }
        return finish("DELIBERATE_OWNED_PRODUCER_INTERRUPTION")
    }

    fun stopNormally(): JsonNode {
        check(readiness != null && process.isAlive) { "Normal stop requires the actual ready original child to be alive." }
        return finish("NORMAL_STDIN_SHUTDOWN")
    }

    /** This is a read of this retained handle, not an interpretation of a caller-supplied PID/receipt. */
    fun confirmedDeathReceipt(): JsonNode {
        check(finished && !process.isAlive && !reader.isAlive) {
            "The retained original producer has not been confirmed dead with its reader finished."
        }
        return checkNotNull(termination)
    }

    override fun close() {
        if (!finished) finish("FAILED_PREREQUISITE_CLEANUP")
    }

    private fun finish(requestedMode: String): JsonNode {
        check(!finished)
        val wasAlive = process.isAlive
        var forced = false
        var stopSent = false
        var refused: Boolean? = null
        var actualMode = requestedMode
        var failure: Throwable? = null
        try {
            if (requestedMode == "NORMAL_STDIN_SHUTDOWN") {
                check(wasAlive)
                process.outputStream.write("STOP\n".toByteArray(UTF_8))
                process.outputStream.flush()
                stopSent = true
                process.outputStream.close()
                check(process.waitFor(20, SECONDS)) { "Owned Spring child exceeded its normal20s shutdown budget." }
                check(process.exitValue() == 0) { "Normal Spring child shutdown did not exit0." }
            } else {
                if (requestedMode == "DELIBERATE_OWNED_PRODUCER_INTERRUPTION") check(wasAlive)
                if (process.isAlive) { forced = true; process.destroyForcibly() }
                check(process.waitFor(5, SECONDS)) { "Exact owned Spring producer did not terminate within5s." }
                if (requestedMode == "DELIBERATE_OWNED_PRODUCER_INTERRUPTION") check(process.exitValue() != 0)
            }
        } catch (error: Throwable) {
            failure = error
            if (process.isAlive) {
                actualMode = if (requestedMode == "NORMAL_STDIN_SHUTDOWN") "FAILED_NORMAL_SHUTDOWN_CLEANUP" else "FAILED_TERMINATION_CLEANUP"
                forced = true
                process.destroyForcibly()
                if (!process.waitFor(5, SECONDS)) error.addSuppressed(IllegalStateException("Original child remains alive after cleanup."))
            }
        } finally {
            try {
                // Do not close stdin/unwind the child before deliberate termination has been requested and awaited.
                runCatching { process.outputStream.close() }
                reader.join(3000)
                check(!process.isAlive && !reader.isAlive) { "Original child/stdout reader remains alive." }
                readerProblem.get()?.let { throw IllegalStateException("Owned Spring stdout reader failed.", it) }
                for (name in listOf("o.log", "e.log")) {
                    val path = artifacts.resolve(name)
                    check(Files.isRegularFile(path) && Files.size(path) <= 262_144)
                    producerPrivacy(Files.readString(path, UTF_8))
                }
                readiness?.let {
                    var connectionRefused = false
                    try { Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), 3000) } }
                    catch (_: ConnectException) { connectionRefused = true }
                    refused = connectionRefused
                    check(connectionRefused) { "Original Spring HTTP port still accepts connections after termination." }
                }
                if (requestedMode == "NORMAL_STDIN_SHUTDOWN" && failure == null) {
                    val closed = producerJson.readTree(Files.readAllBytes(artifacts.resolve("s.json")))
                    check(closed.get("pid").longValue() == process.pid() && !closed.get("contextActive").booleanValue())
                }
            } catch (cleanup: Throwable) {
                val priorFailure = failure
                if (priorFailure == null) failure = cleanup else priorFailure.addSuppressed(cleanup)
            } finally {
                val receipt = producerJson.createObjectNode().put("pid", process.pid())
                    .put("startedUtc", started.toString()).put("endedUtc", Instant.now().toString())
                    .put("requestedMode", requestedMode).put("mode", actualMode).put("readyObserved", readiness != null)
                    .put("wasAliveAtTerminationRequest", wasAlive).put("forcedTerminationRequested", forced)
                    .put("stdinStopSent", stopSent).put("processAlive", process.isAlive).put("stdoutReaderAlive", reader.isAlive)
                    .put("readerFailed", readerProblem.get() != null).put("verificationTier", "ACTUAL_RETAINED_PROCESS_AND_HTTP_PORT_READBACK")
                    .put("httpPortObservationBudgetMillis", 3000)
                if (!process.isAlive) receipt.put("exitCode", process.exitValue())
                if (readiness != null) receipt.put("httpPort", endpoint.port)
                refused?.let { receipt.put("httpPortRefused", it) } ?: receipt.putNull("httpPortRefused")
                failure?.let { receipt.put("lifecycleFailureClass", it.javaClass.simpleName) }
                termination = receipt
                writeProducer(artifacts.resolve("termination-receipt.json"), receipt)
                finished = true
            }
        }
        failure?.let { throw it }
        return checkNotNull(termination)
    }

    companion object {
        fun start(directory: Path, label: String, endpoint: URI, provider: URI): AfdianProducerInterruptionProcess {
            require(Regex("[a-z0-9]{1,2}").matches(label))
            requireLoopback(endpoint)
            requireLoopback(provider)
            val run = Files.createDirectory(directory.resolve(label)).toRealPath()
            val scratch = Path.of(checkNotNull(System.getenv("TMPDIR")) { "Root must select its explicit owned scratch." })
            require(scratch.isAbsolute && Files.isDirectory(scratch) && !Files.isSymbolicLink(scratch))
            val temporary = Files.createTempDirectory(scratch, "afd-s-").toRealPath()
            val java = Path.of(System.getProperty("java.home"), "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
            require(java.isAbsolute && Files.isRegularFile(java))
            val classpath = checkNotNull(System.getProperty("local.supporter.cli.classpath")) {
                "Use root's existing actual test+main runtime classpath."
            }
            val arguments = listOf("-Djava.io.tmpdir=$temporary", "-cp", classpath,
                "com.floating.lyrics.core.supporters.AfdianProducerInterruptionSpringChild",
                "--synthetic-local-only", "--endpoint", endpoint.toString(), "--ready-file", run.resolve("q.json").toString())
            val argfile = run.resolve("a.txt")
            Files.writeString(argfile, arguments.joinToString("\n", postfix = "\n") { value ->
                "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            }, UTF_8, CREATE_NEW)
            val builder = ProcessBuilder(java.toString(), "@$argfile").directory(run.toFile())
                .redirectError(run.resolve("e.log").toFile())
            val environment = builder.environment()
            val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
            environment.clear()
            if (systemRoot != null) { environment["SystemRoot"] = systemRoot; environment["WINDIR"] = systemRoot }
            environment["TEMP"] = temporary.toString()
            environment["TMP"] = temporary.toString()
            environment["TMPDIR"] = temporary.toString()
            environment["AWS_EC2_METADATA_DISABLED"] = "true"
            environment["LOCAL_AFDIAN_PROVIDER_ENDPOINT"] = provider.toString()
            environment["LOCAL_AFDIAN_CREATOR_USER_ID"] = AfdianDurableHintOracle.creator
            environment["LOCAL_AFDIAN_API_TOKEN"] = AfdianDurableHintOracle.apiToken
            environment["LOCAL_AFDIAN_VERIFICATION_TOKEN"] = AfdianDurableHintOracle.verificationToken
            check(arguments.none { it.contains(AfdianDurableHintOracle.apiToken) || it.contains(AfdianDurableHintOracle.verificationToken) })
            writeProducer(run.resolve("process-command.json"), mapOf("argv" to builder.command(), "cwd" to run.toString(),
                "argumentFile" to argfile.toString(), "argumentFileSha256" to producerSha(Files.readAllBytes(argfile)),
                "stdout" to run.resolve("o.log").toString(), "stderr" to run.resolve("e.log").toString(),
                "purpose" to "REAL_CORE_APPLICATION_LOCAL_SYNTHETIC_OWNED_PROCESS_NO_BUSINESS_FAULT_SWITCH_OR_CLOCK_OVERRIDE"))
            writeProducer(run.resolve("environment-keys.json"), mapOf("keysOnly" to environment.keys.sorted(),
                "valuesRecorded" to false, "ambientFallback" to false))
            val started = Instant.now()
            val process = builder.start()
            val ready = CompletableFuture<JsonNode>()
            val problem = AtomicReference<Throwable?>()
            val reader = Thread({
                try {
                    var bytes = 0
                    Files.newBufferedWriter(run.resolve("o.log"), UTF_8, CREATE_NEW).use { output ->
                        process.inputStream.bufferedReader(UTF_8).useLines { lines -> lines.forEach { line ->
                            bytes = Math.addExact(bytes, line.toByteArray(UTF_8).size + 1)
                            check(bytes <= 262_144)
                            producerPrivacy(line)
                            output.write(line)
                            output.newLine()
                            output.flush()
                            if (line.startsWith(producerReadyPrefix)) check(ready.complete(producerJson.readTree(line.removePrefix(producerReadyPrefix))))
                        } }
                    }
                    if (!ready.isDone) ready.completeExceptionally(IllegalStateException("Owned Spring child exited before readiness; evidence=$run"))
                } catch (error: Throwable) {
                    problem.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }, "owned-afdian-spring-stdout-${process.pid()}").apply { isDaemon = false }
            val owned = AfdianProducerInterruptionProcess(process, reader, ready, problem, run, started)
            try { reader.start() }
            catch (error: Throwable) {
                try { owned.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
            return owned
        }
    }
}

/** Lifecycle/readiness/stdin only. All authenticated ingress, provider work and persistence use the real application. */
internal object AfdianProducerInterruptionSpringChild {
    @JvmStatic
    fun main(arguments: Array<String>) {
        require(arguments.size == 5 && arguments[0] == "--synthetic-local-only" &&
            arguments[1] == "--endpoint" && arguments[3] == "--ready-file")
        val endpoint = URI(arguments[2]).also(::requireLoopback)
        val readyFile = Path.of(arguments[4])
        require(readyFile.isAbsolute && Files.isDirectory(readyFile.parent) && !Files.exists(readyFile))
        val provider = URI(checkNotNull(System.getenv("LOCAL_AFDIAN_PROVIDER_ENDPOINT"))).also(::requireLoopback)
        val creator = checkNotNull(System.getenv("LOCAL_AFDIAN_CREATOR_USER_ID"))
        val apiToken = checkNotNull(System.getenv("LOCAL_AFDIAN_API_TOKEN"))
        val hook = checkNotNull(System.getenv("LOCAL_AFDIAN_VERIFICATION_TOKEN"))
        require(creator == AfdianDurableHintOracle.creator && apiToken == AfdianDurableHintOracle.apiToken &&
            hook == AfdianDurableHintOracle.verificationToken)
        try {
            val context = SpringApplicationBuilder(CoreApplication::class.java).properties(mapOf(
                "local.supporters-afdian.creator-user-id" to creator, "local.supporters-afdian.api-token" to apiToken,
                "local.supporters-afdian.verification-token" to hook)).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.profiles.active=local-supporter-store",
                "--local.supporters-store.endpoint=$endpoint", "--local.supporters-store.inbox-table=${SupporterStoreHttpTestSupport.inboxTable}",
                "--local.supporters-store.catalog-table=${SupporterStoreHttpTestSupport.catalogTable}",
                "--local.supporters-store.namespace=${AfdianDurableHintOracle.namespace}", "--local.supporters-kofi.enabled=false",
                "--local.supporters-afdian.enabled=true", "--local.supporters-afdian.provider-endpoint=$provider")
            try {
                val server = context as ServletWebServerApplicationContext
                val port = checkNotNull(server.webServer).port
                val ready = producerJson.createObjectNode().put("pid", ProcessHandle.current().pid()).put("port", port)
                    .put("endpoint", "http://127.0.0.1:$port").put("contextId", context.id).put("contextActive", context.isActive)
                    .put("profile", "local-supporter-store").put("observedUtc", Instant.now().toString())
                writeProducer(readyFile, ready)
                System.out.println(producerReadyPrefix + producerJson.writeValueAsString(ready))
                System.out.flush()
                check(System.`in`.bufferedReader(UTF_8).readLine() == "STOP") { "Owned Spring stdin lifecycle ended without STOP." }
            } finally {
                context.close()
                writeProducer(readyFile.resolveSibling("s.json"), mapOf("pid" to ProcessHandle.current().pid(),
                    "contextActive" to context.isActive, "endedUtc" to Instant.now().toString()))
                check(!context.isActive)
            }
        } catch (error: Throwable) {
            System.err.println("AFDIAN_SPRING_CHILD_FAILED ${error.javaClass.simpleName}")
            exitProcess(70)
        }
        exitProcess(0)
    }
}

private fun requireLoopback(value: URI) {
    require(value.scheme == "http" && value.host == "127.0.0.1" && value.port in 1..65535 &&
        value.rawAuthority == "127.0.0.1:${value.port}" && value.rawPath in setOf("", "/") &&
        value.rawUserInfo == null && value.rawQuery == null && value.rawFragment == null)
}
private fun producerPrivacy(value: String) {
    for (private in listOf(AfdianDurableHintOracle.apiToken, AfdianDurableHintOracle.verificationToken,
        "PRIVATE_", "CALLBACK_USER_MUST_NOT_WIN", "CALLBACK_NAME_MUST_NOT_WIN")) check(!value.contains(private)) {
        "Owned Spring logs must not disclose private provider/callback input."
    }
}
private val producerReadyPrefix = "AFDIAN_REAL_SPRING_READY "
private val producerJson = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
private fun producerSha(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
private fun writeProducer(path: Path, value: Any) = Files.writeString(path, producerJson.writeValueAsString(value) + "\n", UTF_8, CREATE_NEW)
