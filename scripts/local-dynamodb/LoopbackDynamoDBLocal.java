import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipFile;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import software.amazon.dynamodb.services.local.main.CommandLineInput;
import software.amazon.dynamodb.services.local.main.ServerRunner;
import software.amazon.dynamodb.services.local.monitoring.Telemetry;
import software.amazon.dynamodb.services.local.monitoring.TelemetryUtil;
import software.amazon.dynamodb.services.local.server.DynamoDBProxyServer;

/** Test-only bridge for this exact distribution; never an AWS production launcher. */
public final class LoopbackDynamoDBLocal {
    private static final String HOST = "127.0.0.1";
    private static final String VERSION = "3.3.2";
    private static final String ARCHIVE_SHA = "667cde09f96f4785cede4d107d8066011e5eeceb5dd4566ea8c74c0d378fe919";
    private static final String JAR_SHA = "67ed9662164dc9765ff3abca1c2f6f4edb5f6a92269812450215a679bdc71620";

    public static void main(String[] args) throws Exception {
        // This owned child protocol and its Java diagnostics are UTF-8, even
        // when Windows' redirected standard streams otherwise default to Cp1252.
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));
        require(args.length == 5, "Expected distribution, owned root, owner UUID, port and create/resume");
        Path distribution = absoluteDirectory(args[0]);
        Path ownedRoot = absoluteDirectory(args[1]);
        require(UUID.fromString(args[2]).toString().equals(args[2]), "Owner must be an exact UUID");
        require(args[3].matches("[0-9]{4,5}"), "Explicit port required");
        int port = Integer.parseInt(args[3]);
        require(port >= 1024 && port <= 65535, "Port outside local tooling range");
        require(args[4].equals("create") || args[4].equals("resume"), "Unknown dataset mode");
        require(Runtime.version().feature() == 25, "Java 25 required");
        verifyDistribution(distribution);
        requireCodeLocation(DynamoDBProxyServer.class, distribution.resolve("DynamoDBLocal.jar"));
        requireCodeLocation(Server.class, distribution.resolve("DynamoDBLocal_lib/jetty-server-12.1.14.jar"));
        try (OwnedDataset dataset = OwnedDataset.open(ownedRoot, args[2], args[4].equals("resume"))) {
            serve(dataset, port);
            dataset.markCleanStop();
        }
        System.out.println("LOOPBACK_STOPPED");
        System.out.flush();
    }

    private static void serve(OwnedDataset dataset, int port) throws Exception {
        String[] options = {"-port", Integer.toString(port), "-dbPath", dataset.database.toString(), "-sharedDb", "-disableTelemetry"};
        CommandLineInput input = new CommandLineInput(options);
        require(input.init(), "DynamoDB Local rejected explicit options");
        require(VERSION.equals(input.getVersion()) && input.getPort() == port, "Version/port mismatch");
        require(!input.isInMemory() && input.getSharedDb(), "Persistent shared DB options mismatch");
        require(Path.of(input.getDbPath()).toRealPath().equals(dataset.database), "Database path mismatch");
        require(input.isDisableTelemetry() && !TelemetryUtil.isTelemetryEnabled(true), "Telemetry disable mismatch");
        DynamoDBProxyServer proxy = ServerRunner.createServer(input);
        AtomicBoolean stopped = new AtomicBoolean();
        Thread shutdown = new Thread(() -> {
            try { stop(proxy, stopped); }
            catch (Exception failure) { System.err.println("LOOPBACK_SHUTDOWN_FAILED " + failure.getClass().getName()); }
        }, "owned-local-dynamodb-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        Server server = null;
        ServerConnector connector = null;
        try {
            require(Telemetry.getTelemetry().isEmpty(), "Unexpected telemetry instance");
            // This pinned JAR has no public getter. Reflect only this verified
            // field; configure and inspect its existing connector with public APIs.
            var field = DynamoDBProxyServer.class.getDeclaredField("server");
            int modifiers = field.getModifiers();
            require(field.getType() == Server.class && Modifier.isPrivate(modifiers)
                    && Modifier.isFinal(modifiers) && !Modifier.isStatic(modifiers), "Private server shape mismatch");
            require(field.trySetAccessible(), "Private server access unavailable");
            Object value = field.get(proxy);
            require(value != null && value.getClass() == Server.class, "Unexpected server implementation");
            server = (Server) value;
            require(!server.isRunning() && !server.isStarting(), "Server already running");
            require(server.getConnectors().length == 1
                    && server.getConnectors()[0].getClass() == ServerConnector.class, "Unexpected connector shape");
            connector = (ServerConnector) server.getConnectors()[0];
            require(!connector.isOpen() && connector.getPort() == port, "Connector opened early or port changed");
            connector.setInheritChannel(false);
            connector.setHost(HOST);
            require(HOST.equals(connector.getHost()) && !connector.isInheritChannel(), "Loopback configuration rejected");
            server.setTempDirectory(dataset.temporary.toFile());
            server.setStopTimeout(5000);
            // safeStart propagates socket exceptions; proxy.start catches them.
            proxy.safeStart();
            require(server.isStarted() && connector.isOpen() && connector.getLocalPort() == port, "Startup failed");
            require(HOST.equals(connector.getHost()) && server.getConnectors().length == 1, "Host/connector changed");
            require(connector.getTransport() instanceof ServerSocketChannel, "Bound channel shape mismatch");
            var channel = (ServerSocketChannel) connector.getTransport();
            require(channel.getLocalAddress() instanceof InetSocketAddress, "Bound address unavailable");
            var address = (InetSocketAddress) channel.getLocalAddress();
            require(address.getAddress().isLoopbackAddress() && HOST.equals(address.getAddress().getHostAddress())
                    && address.getPort() == port, "Actual listener is not requested IPv4 loopback");
            require(Telemetry.getTelemetry().isEmpty(), "Telemetry appeared during startup");
            System.out.println("LOOPBACK_READY {\"pid\":" + ProcessHandle.current().pid()
                    + ",\"host\":\"" + HOST + "\",\"port\":" + port + ",\"version\":\"" + VERSION
                    + "\",\"persisted\":true,\"archiveSha256\":\"" + ARCHIVE_SHA + "\",\"jarSha256\":\"" + JAR_SHA
                    + "\",\"dbPath\":" + quote(dataset.database.toString()) + "}");
            System.out.flush();
            String command = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            require(command == null || command.equals("stop"), "Unknown stdin control command");
        } finally {
            try { stop(proxy, stopped); }
            finally {
                try { Runtime.getRuntime().removeShutdownHook(shutdown); }
                catch (IllegalStateException shutdownAlreadyRunning) { /* JVM owns the hook completion. */ }
            }
        }
        require(server != null && server.isStopped() && connector != null && !connector.isOpen(), "Shutdown unconfirmed");
    }

    /** A capability/manifest plus exclusive file lock prevents accidental adoption. */
    private static final class OwnedDataset implements AutoCloseable {
        final Path database;
        final Path temporary;
        final Path cleanStop;
        final byte[] ownership;
        final FileChannel channel;
        final FileLock lock;

        private OwnedDataset(Path dataset, byte[] ownership, FileChannel channel, FileLock lock) throws Exception {
            this.database = dataset.resolve("db").toRealPath();
            this.temporary = dataset.resolve("tmp").toRealPath();
            require(database.startsWith(dataset) && temporary.startsWith(dataset), "Dataset child escaped ownership");
            this.cleanStop = dataset.resolve("clean-stop.manifest");
            this.ownership = ownership;
            this.channel = channel;
            this.lock = lock;
        }

        static OwnedDataset open(Path root, String owner, boolean resume) throws Exception {
            Path dataset = root.resolve("dataset");
            byte[] expected = ("schema=1\nowner=" + owner + "\nversion=" + VERSION + "\narchive=" + ARCHIVE_SHA
                    + "\njar=" + JAR_SHA + "\nroot=" + Base64.getUrlEncoder().encodeToString(root.toString().getBytes(StandardCharsets.UTF_8))
                    + "\n").getBytes(StandardCharsets.UTF_8);
            if (!resume) {
                Files.createDirectory(dataset); // Existing datasets are never adopted by create.
                Files.createDirectory(dataset.resolve("db"));
                Files.createDirectory(dataset.resolve("tmp"));
                Files.write(dataset.resolve("owner.manifest"), expected, StandardOpenOption.CREATE_NEW);
                Files.createFile(dataset.resolve("owner.lock"));
            }
            require(Files.isDirectory(dataset) && !Files.isSymbolicLink(dataset)
                    && dataset.toRealPath().startsWith(root), "Invalid owned dataset");
            try (var children = Files.list(dataset)) {
                Set<String> allowed = Set.of("db", "tmp", "owner.manifest", "owner.lock", "clean-stop.manifest");
                for (Path child : children.toList()) {
                    require(allowed.contains(child.getFileName().toString()) && !Files.isSymbolicLink(child), "Unexpected dataset entry");
                }
            }
            require(exactManifest(dataset.resolve("owner.manifest"), expected), "Dataset ownership/pin mismatch");
            FileChannel channel = FileChannel.open(dataset.resolve("owner.lock"), StandardOpenOption.WRITE);
            FileLock lock = null;
            try {
                lock = channel.tryLock();
                require(lock != null, "Dataset already owned by an active process");
                OwnedDataset owned = new OwnedDataset(dataset.toRealPath(), expected, channel, lock);
                try (var entries = Files.walk(owned.database)) {
                    for (Path entry : entries.toList()) require(!Files.isSymbolicLink(entry), "Database contains symbolic link");
                }
                if (resume) {
                    require(exactManifest(owned.cleanStop, expected), "Only an acknowledged ordinary stop may resume");
                    Files.delete(owned.cleanStop); // Exact owned lifecycle marker only; never database deletion.
                }
                return owned;
            } catch (Exception failure) {
                if (lock != null) lock.release();
                channel.close();
                throw failure;
            }
        }

        void markCleanStop() throws Exception {
            require(lock.isValid(), "Dataset lock lost");
            Files.write(cleanStop, ownership, StandardOpenOption.CREATE_NEW);
        }

        @Override public void close() throws Exception {
            try { lock.release(); } finally { channel.close(); }
        }
    }

    private static void verifyDistribution(Path distribution) throws Exception {
        Path archive = distribution.resolve("publisher-dynamodb-local.zip");
        require(hash(archive).equals(ARCHIVE_SHA), "Publisher archive hash mismatch");
        require(hash(distribution.resolve("DynamoDBLocal.jar")).equals(JAR_SHA), "Main JAR hash mismatch");
        Set<String> expected = new HashSet<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !(name.equals("DynamoDBLocal.jar") || name.startsWith("DynamoDBLocal_lib/"))) continue;
                Path installed = distribution.resolve(name).normalize();
                require(installed.startsWith(distribution) && !Files.isSymbolicLink(installed), "Invalid runtime entry path");
                require(expected.add(name), "Duplicate archive runtime entry");
                try (InputStream input = zip.getInputStream(entry)) {
                    require(hash(input).equals(hash(installed)), "Extracted runtime hash mismatch: " + name);
                }
            }
        }
        Set<String> actual = new HashSet<>();
        actual.add("DynamoDBLocal.jar");
        try (var files = Files.walk(distribution.resolve("DynamoDBLocal_lib"))) {
            for (Path file : files.toList()) {
                require(!Files.isSymbolicLink(file), "Unexpected runtime symbolic link");
                if (Files.isRegularFile(file)) actual.add(distribution.relativize(file).toString().replace('\\', '/'));
            }
        }
        require(expected.equals(actual), "Runtime library file set mismatch");
    }

    private static Path absoluteDirectory(String value) throws Exception {
        Path path = Path.of(value);
        require(path.isAbsolute() && Files.isDirectory(path) && !Files.isSymbolicLink(path), "Explicit real directory required");
        return path.toRealPath();
    }

    private static boolean exactManifest(Path path, byte[] expected) throws Exception {
        return Files.isRegularFile(path) && Files.size(path) == expected.length
                && Arrays.equals(Files.readAllBytes(path), expected);
    }

    private static void requireCodeLocation(Class<?> type, Path expected) throws Exception {
        var source = type.getProtectionDomain().getCodeSource();
        require(source != null && Path.of(source.getLocation().toURI()).toRealPath().equals(expected.toRealPath()), "Unexpected runtime class origin");
    }

    private static String hash(Path file) throws Exception {
        try (InputStream input = Files.newInputStream(file)) { return hash(input); }
    }

    private static String hash(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        for (int read; (read = input.read(buffer)) != -1;) digest.update(buffer, 0, read);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void stop(DynamoDBProxyServer proxy, AtomicBoolean stopped) throws Exception {
        if (stopped.compareAndSet(false, true)) proxy.stop();
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}
