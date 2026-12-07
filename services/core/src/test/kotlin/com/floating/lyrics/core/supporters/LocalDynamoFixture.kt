package com.floating.lyrics.core.supporters

import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Real persisted loopback DynamoDB Local, not mocked SDK responses or AWS parity.
 * Consumers must use @Tag("local-dynamodb") and the root-serialized test task.
 * Data/logs are retained beneath the explicitly supplied artifact root.
 */
class LocalDynamoFixture private constructor(val port: Int) : AutoCloseable {
    val endpoint: URI = URI("http://127.0.0.1:$port")
    private val distribution = directoryProperty("local.dynamodb.distribution")
    private val classes = directoryProperty("local.dynamodb.launcher.classes")
    private val javaPath = javaExecutable()
    val artifacts: Path = Files.createTempDirectory(directoryProperty("local.dynamodb.artifacts"), "local-dynamodb-").toRealPath()
    val database: Path get() = artifacts.resolve("dataset/db")
    private val owner = UUID.randomUUID().toString()
    private val testCase = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
        frames.limit(64).filter { frame ->
            frame.className.startsWith("com.floating.lyrics.core.") &&
                frame.declaringClass.declaredMethods.any { method ->
                    method.name == frame.methodName && method.isAnnotationPresent(Test::class.java)
                }
        }.findFirst().map { frame -> mapOf("class" to frame.className, "method" to frame.methodName) }.orElse(null)
    }
    private var attempt = 0
    private var active: Child? = null
    private var cleanStop = false
    private var closed = false

    private data class Child(
        val process: Process,
        val reader: Thread,
        val ready: CompletableFuture<JsonNode>,
        val stopped: AtomicBoolean,
        val log: Path,
    )

    @Synchronized
    fun restart() {
        check(!closed) { "Fixture is closed" }
        stop()
        check(cleanStop) { "Only this fixture's ordinarily stopped dataset may restart" }
        launch(resume = true)
    }

    @Synchronized
    fun stop() {
        val child = active ?: return
        cleanStop = false
        var forced = false
        try {
            child.process.outputStream.bufferedWriter(UTF_8).use { writer ->
                writer.write("stop\n")
                writer.flush()
            }
            if (!child.process.waitFor(20, SECONDS)) {
                forced = true
                forceOwnedChild(child)
                error("Owned DynamoDB Local did not acknowledge ordinary stop; log: ${child.log}")
            }
            child.reader.join(3000)
            check(!child.reader.isAlive) { "Child output reader did not finish; log: ${child.log}" }
            check(child.process.exitValue() == 0 && child.stopped.get()) {
                "DynamoDB Local stop was not ordinary exit 0 plus acknowledgement; log: ${child.log}"
            }
            check(ProcessHandle.of(child.process.pid()).map { !it.isAlive }.orElse(true)) { "Owned child PID remains alive" }
            requireSocketAbsent()
            check(Files.isRegularFile(artifacts.resolve("dataset/clean-stop.manifest"))) { "Clean-stop ownership marker missing" }
            cleanStop = true
        } finally {
            try {
                if (child.process.isAlive) {
                    forced = true
                    forceOwnedChild(child)
                }
            } finally {
                try { writeReceipt(child, forced) } finally { active = null }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        try { stop() } finally { closed = true }
    }

    private fun launch(resume: Boolean) {
        check(!closed && active == null) { "Fixture is closed or already running" }
        require(port in 1024..65535) { "Explicit local port outside supported range" }
        check(Files.isRegularFile(classes.resolve("LoopbackDynamoDBLocal.class"))) { "Source-owned launcher has not been compiled" }
        if (resume) check(cleanStop) { "Unconfirmed dataset may not restart" }
        cleanStop = false
        attempt++
        val log = artifacts.resolve("launch-${attempt.toString().padStart(3, '0')}.log")
        val temporary = Files.createDirectory(artifacts.resolve("jvm-tmp-$attempt"))
        // Windows Path rejects '*'; expand the pinned library set explicitly.
        val libraries = Files.list(distribution.resolve("DynamoDBLocal_lib")).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                .sorted().map { it.toString() }.toList()
        }
        val classpath = (listOf(classes.toString(), distribution.resolve("DynamoDBLocal.jar").toString()) + libraries)
            .joinToString(File.pathSeparator)
        val command = listOf(javaPath.toString(), "-Djava.library.path=${distribution.resolve("DynamoDBLocal_lib")}",
            "-Djava.io.tmpdir=$temporary", "-classpath", classpath, "LoopbackDynamoDBLocal",
            distribution.toString(), artifacts.toString(), owner, port.toString(), if (resume) "resume" else "create")
        val builder = ProcessBuilder(command).directory(artifacts.toFile()).redirectErrorStream(true)
        // Preserve only OS executable-loader paths, never AWS/JVM-option/profile
        // environment inheritance. Do not enumerate, log or inspect credentials.
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"] ?: environment["SYSTEMROOT"]
        environment.clear()
        if (systemRoot != null) {
            environment["SystemRoot"] = systemRoot
            environment["WINDIR"] = systemRoot
        }
        environment["TEMP"] = temporary.toString()
        environment["TMP"] = temporary.toString()
        environment["TMPDIR"] = temporary.toString()
        environment["DDB_LOCAL_TELEMETRY"] = "0"
        val process = builder.start()
        val ready = CompletableFuture<JsonNode>()
        val stopped = AtomicBoolean()
        val reader = Thread({
            try {
                Files.newBufferedWriter(log, UTF_8, CREATE_NEW).use { output ->
                    process.inputStream.bufferedReader(UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            output.write(line)
                            output.newLine()
                            output.flush()
                            if (line.startsWith("LOOPBACK_READY ")) ready.complete(mapper.readTree(line.removePrefix("LOOPBACK_READY ")))
                            if (line == "LOOPBACK_STOPPED") stopped.set(true)
                        }
                    }
                }
                if (!ready.isDone) ready.completeExceptionally(IllegalStateException("Child exited before readiness; log: $log"))
            } catch (failure: Exception) {
                ready.completeExceptionally(failure)
            }
        }, "owned-dynamodb-output-$attempt").apply { isDaemon = true }
        val child = Child(process, reader, ready, stopped, log)
        active = child
        reader.start()
        try {
            val signal = ready.get(45, SECONDS)
            check(signal.get("pid")?.longValue() == process.pid() && process.isAlive) { "Readiness PID mismatch" }
            check(signal.get("host")?.stringValue() == "127.0.0.1" && signal.get("port")?.intValue() == port) { "Readiness address mismatch" }
            check(signal.get("version")?.stringValue() == "3.3.2" && signal.get("persisted")?.booleanValue() == true) { "Readiness mode/version mismatch" }
            check(signal.get("archiveSha256")?.stringValue() == ARCHIVE_SHA && signal.get("jarSha256")?.stringValue() == JAR_SHA) { "Readiness pin mismatch" }
            check(Path.of(signal.get("dbPath").stringValue()).toRealPath() == database.toRealPath()) { "Readiness dataset mismatch" }
        } catch (failure: Exception) {
            try {
                val forced = forceOwnedChild(child)
                writeReceipt(child, forced)
            } catch (cleanupFailure: Exception) {
                failure.addSuppressed(cleanupFailure)
            } finally {
                active = null
                closed = true
            }
            throw failure
        }
    }

    private fun writeReceipt(child: Child, forced: Boolean) {
        val receipt = linkedMapOf<String, Any>(
            "pid" to child.process.pid(), "port" to port, "endpoint" to endpoint.toString(),
            "stdout" to child.log.toString(), "forcedStop" to forced, "cleanStopConfirmed" to cleanStop,
            "processAlive" to child.process.isAlive, "stopAcknowledgement" to child.stopped.get(),
            "dataset" to database.toString(), "archiveSha256" to ARCHIVE_SHA, "jarSha256" to JAR_SHA,
        )
        testCase?.let { receipt["testCase"] = it }
        if (!child.process.isAlive) receipt["exitCode"] = child.process.exitValue()
        Files.writeString(artifacts.resolve("launch-${attempt.toString().padStart(3, '0')}.json"), mapper.writeValueAsString(receipt) + "\n", CREATE_NEW)
    }

    private fun forceOwnedChild(child: Child): Boolean {
        val forced = child.process.isAlive
        if (forced) child.process.destroyForcibly()
        check(child.process.waitFor(5, SECONDS)) { "Exact owned child did not terminate: ${child.process.pid()}" }
        child.reader.join(3000)
        check(!child.process.isAlive) { "Exact owned child remains alive" }
        requireSocketAbsent()
        return forced
    }

    private fun requireSocketAbsent() {
        try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
        } catch (expected: ConnectException) {
            return
        }
        error("A listener still accepts connections on the owned loopback port $port")
    }

    companion object {
        private const val ARCHIVE_SHA = "667cde09f96f4785cede4d107d8066011e5eeceb5dd4566ea8c74c0d378fe919"
        private const val JAR_SHA = "67ed9662164dc9765ff3abca1c2f6f4edb5f6a92269812450215a679bdc71620"
        private val mapper = JsonMapper.builder().build()

        fun start(port: Int): LocalDynamoFixture = LocalDynamoFixture(port).apply { launch(resume = false) }

        /** Explicitly select a currently free loopback port; a later bind race fails, not falls back. */
        fun availablePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        private fun directoryProperty(name: String): Path {
            val value = System.getProperty(name) ?: error("Required local DynamoDB test property missing: $name")
            val path = Path.of(value)
            require(path.isAbsolute && Files.isDirectory(path) && !Files.isSymbolicLink(path)) { "Explicit existing real directory required: $name" }
            return path.toRealPath()
        }

        private fun javaExecutable(): Path {
            val supplied = System.getProperty("local.dynamodb.java")
            val defaultName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
            val path = if (supplied != null) Path.of(supplied) else Path.of(System.getProperty("java.home"), "bin", defaultName)
            require(path.isAbsolute && Files.isRegularFile(path)) { "Explicit/current-JDK Java executable unavailable" }
            return path.toRealPath()
        }
    }
}
