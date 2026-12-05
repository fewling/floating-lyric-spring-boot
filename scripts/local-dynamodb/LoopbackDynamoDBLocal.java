import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipFile;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonFactoryBuilder;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.TSFBuilder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import software.amazon.dynamodb.services.local.main.CommandLineInput;
import software.amazon.dynamodb.services.local.main.ServerRunner;
import software.amazon.dynamodb.services.local.monitoring.Telemetry;
import software.amazon.dynamodb.services.local.monitoring.TelemetryUtil;
import software.amazon.dynamodb.services.local.server.DynamoDBProxyServer;
import software.amazon.dynamodb.services.local.shared.access.sqlite.SQLiteLibraryLoader;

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
        requireCodeLocation(SQLiteLibraryLoader.class, distribution.resolve("DynamoDBLocal.jar"));
        requireCodeLocation(Server.class, distribution.resolve("DynamoDBLocal_lib/jetty-server-12.1.14.jar"));
        Path jsonCore = distribution.resolve("DynamoDBLocal_lib/jackson-core-2.22.3.jar");
        for (Class<?> type : new Class<?>[]{JsonFactory.class, JsonFactoryBuilder.class,
                JsonParser.class, JsonToken.class, StreamReadFeature.class, TSFBuilder.class}) requireCodeLocation(type, jsonCore);
        try (OwnedDataset dataset = OwnedDataset.open(ownedRoot, args[2], args[4].equals("resume"))) {
            // Native extraction/loading belongs to the existing startup readiness
            // wait, not the first bounded SDK mutation. This is not DB/queue warmup.
            SQLiteLibraryLoader.initialize();
            System.out.println("LOOPBACK_SQLITE_NATIVE_READY");
            System.out.flush();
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
            requireReadPath(port); // One read-only real request, before the unchanged READY protocol.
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

    /** One direct JDK socket and one HTTP request write: no hidden HTTP-client retries. */
    private static void requireReadPath(int port) throws Exception {
        String started = Instant.now().toString();
        long began = System.nanoTime();
        int[] responseStatus = {-1};
        byte[] captured = null;
        boolean requestWritten = false, validated = false;
        int[] parsed = null;
        String failureType = null, phase = "SIGNING";
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            byte[] payload = "{\"Limit\":1}".getBytes(StandardCharsets.UTF_8);
            String authority = HOST + ":" + port;
            String timestamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC).format(Instant.now());
            String headers = "POST / HTTP/1.1\r\nHost: " + authority
                    + "\r\nContent-Type: application/x-amz-json-1.0\r\nX-Amz-Date: " + timestamp
                    + "\r\nX-Amz-Target: DynamoDB_20120810.ListTables\r\nAuthorization: "
                    + readinessAuthorization(timestamp, authority, payload)
                    + "\r\nAccept-Encoding: identity\r\nConnection: close\r\nContent-Length: " + payload.length + "\r\n\r\n";
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            request.write(headers.getBytes(StandardCharsets.US_ASCII));
            request.write(payload);
            phase = "CONNECT";
            socket.connect(new InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 1000);
            socket.setSoTimeout(10000);
            phase = "REQUEST_WRITE";
            socket.getOutputStream().write(request.toByteArray());
            socket.getOutputStream().flush();
            requestWritten = true;
            phase = "RESPONSE_READ";
            long readDeadline = System.nanoTime() + 10_000_000_000L;
            captured = readReadinessResponse(socket, readDeadline, responseStatus);
            phase = "HTTP_STATUS";
            require(responseStatus[0] == 200, "Readiness requires an actual HTTP200");
            phase = "LIST_TABLES_JSON";
            parsed = parseReadinessTables(captured);
            require(System.nanoTime() < readDeadline, "Readiness read/validation budget expired");
            validated = true;
        } catch (Exception failure) {
            validated = false; // A socket-close failure must not emit a successful readiness marker.
            failureType = failure.getClass().getName();
            // Never echo HTTP/Jackson exceptions that could include response bytes or request headers.
            throw new IllegalStateException("Owned read-path readiness failed; inspect hashed LOOPBACK_READ_PATH_FAILED metadata");
        } finally {
            String metadata = "{\"pid\":" + ProcessHandle.current().pid() + ",\"host\":\"" + HOST + "\",\"port\":" + port
                    + ",\"operation\":\"ListTables\",\"requestLimit\":1,\"configuredRequests\":1,\"applicationRetries\":0"
                    + ",\"requestWriteCompleted\":" + requestWritten
                    + ",\"proxy\":\"NONE\",\"connectTimeoutMillis\":1000,\"readTimeoutMillis\":10000,\"bodyLimitBytes\":65536"
                    + ",\"headerAndFramingLimitBytes\":32768,\"startedUtc\":" + quote(started)
                    + ",\"endedUtc\":" + quote(Instant.now().toString()) + ",\"elapsedNanos\":" + (System.nanoTime() - began)
                    + ",\"httpStatus\":" + (responseStatus[0] < 0 ? "null" : Integer.toString(responseStatus[0]))
                    + ",\"capturedResponseBytes\":" + (captured == null ? "null" : Integer.toString(captured.length))
                    + ",\"capturedResponseSha256\":" + (captured == null ? "null" : quote(sha256(captured)))
                    + ",\"bodyComplete\":" + (captured != null) + ",\"validListTablesResponse\":" + validated
                    + ",\"tableCount\":" + (parsed == null ? "null" : Integer.toString(parsed[0]))
                    + ",\"hasMore\":" + (parsed == null ? "null" : Boolean.toString(parsed[1] != 0))
                    + ",\"phase\":" + quote(phase) + ",\"errorType\":" + (failureType == null ? "null" : quote(failureType)) + "}";
            System.out.println((validated ? "LOOPBACK_READ_PATH_READY " : "LOOPBACK_READ_PATH_FAILED ") + metadata);
            System.out.flush();
        }
    }

    private static int readinessByte(Socket socket, InputStream input, long deadline) throws Exception {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new SocketTimeoutException("Owned readiness read budget expired");
        socket.setSoTimeout((int) Math.min(10000L, Math.max(1L, (left + 999999L) / 1000000L)));
        return input.read();
    }

    private static String readinessLine(Socket socket, InputStream input, long deadline, int[] overhead) throws Exception {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int value = readinessByte(socket, input, deadline);
            require(value >= 0 && ++overhead[0] <= 32768, "Incomplete or excessive HTTP readiness framing");
            if (value == '\r') {
                require(readinessByte(socket, input, deadline) == '\n' && ++overhead[0] <= 32768, "HTTP readiness CRLF required");
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            require(value != '\n' && value != 127 && (value == '\t' || value >= 32), "Invalid HTTP readiness header byte");
            line.write(value);
        }
    }

    private static byte[] readReadinessResponse(Socket socket, long deadline, int[] responseStatus) throws Exception {
        InputStream input = socket.getInputStream();
        int[] overhead = {0};
        String status = readinessLine(socket, input, deadline, overhead);
        require(status.startsWith("HTTP/1.1 ") || status.startsWith("HTTP/1.0 "), "HTTP readiness status line required");
        String[] parts = status.split(" ", 3);
        require(parts.length >= 2 && parts[1].matches("[0-9]{3}"), "HTTP readiness status code required");
        responseStatus[0] = Integer.parseInt(parts[1]);
        Map<String, String> headers = new HashMap<>();
        String line;
        while (!(line = readinessLine(socket, input, deadline, overhead)).isEmpty()) {
            int colon = line.indexOf(':');
            require(colon > 0 && line.substring(0, colon).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"), "Invalid HTTP readiness field name");
            String key = line.substring(0, colon).toLowerCase(Locale.ROOT), value = line.substring(colon + 1).strip();
            if (Set.of("content-length", "transfer-encoding", "content-encoding").contains(key))
                require(headers.putIfAbsent(key, value) == null, "Duplicate HTTP readiness framing field");
        }
        require(!headers.containsKey("content-encoding") || headers.get("content-encoding").equalsIgnoreCase("identity"), "Encoded readiness body not supported");
        require(!(headers.containsKey("content-length") && headers.containsKey("transfer-encoding")), "Conflicting HTTP readiness framing");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (headers.containsKey("transfer-encoding")) {
            require(headers.get("transfer-encoding").equalsIgnoreCase("chunked"), "Only chunked HTTP readiness transfer supported");
            while (true) {
                String chunk = readinessLine(socket, input, deadline, overhead).split(";", 2)[0];
                require(chunk.matches("[0-9A-Fa-f]{1,8}"), "Invalid readiness chunk size");
                long size = Long.parseLong(chunk, 16);
                require(size <= 65536 - body.size(), "Readiness body exceeds64KiB");
                if (size == 0) {
                    while (!(line = readinessLine(socket, input, deadline, overhead)).isEmpty()) {
                        int colon = line.indexOf(':');
                        require(colon > 0 && line.substring(0, colon).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"), "Invalid readiness trailer");
                        String key = line.substring(0, colon).toLowerCase(Locale.ROOT);
                        require(!Set.of("content-length", "transfer-encoding", "content-encoding").contains(key), "Readiness trailer cannot change framing");
                    }
                    break;
                }
                readinessBody(socket, input, deadline, body, (int) size);
                require(readinessByte(socket, input, deadline) == '\r' && readinessByte(socket, input, deadline) == '\n', "Chunk terminator required");
                overhead[0] += 2;
                require(overhead[0] <= 32768, "Excessive readiness chunk framing");
            }
        } else if (headers.containsKey("content-length")) {
            String length = headers.get("content-length");
            require(length.matches("0|[1-9][0-9]{0,4}"), "Bounded readiness Content-Length required");
            int size = Integer.parseInt(length);
            require(size <= 65536, "Readiness body exceeds64KiB");
            readinessBody(socket, input, deadline, body, size);
        } else {
            int value;
            while ((value = readinessByte(socket, input, deadline)) != -1) {
                require(body.size() < 65536, "Readiness EOF body exceeds64KiB");
                body.write(value);
            }
        }
        return body.toByteArray();
    }

    private static void readinessBody(Socket socket, InputStream input, long deadline, ByteArrayOutputStream body, int size) throws Exception {
        for (int count = 0; count < size; count++) {
            int value = readinessByte(socket, input, deadline);
            require(value >= 0, "Incomplete readiness body");
            body.write(value);
        }
    }

    /** Strict parsed ListTables schema for the one Limit1 request; never a regex JSON parser. */
    private static int[] parseReadinessTables(byte[] response) throws Exception {
        JsonFactory factory = new JsonFactoryBuilder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
        try (JsonParser parser = factory.createParser(response)) {
            require(parser.nextToken() == JsonToken.START_OBJECT, "ListTables object required");
            Set<String> fields = new HashSet<>();
            String table = null, last = null;
            int count = 0;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                require(parser.currentToken() == JsonToken.FIELD_NAME, "ListTables field required");
                String name = parser.getText();
                require(fields.add(name), "Duplicate ListTables field");
                JsonToken value = parser.nextToken();
                if (name.equals("TableNames")) {
                    require(value == JsonToken.START_ARRAY, "TableNames array required");
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        require(parser.currentToken() == JsonToken.VALUE_STRING, "TableNames string required");
                        table = parser.getText();
                        require(table.matches("[A-Za-z0-9_.-]{3,255}") && ++count <= 1, "Bounded Limit1 table name required");
                    }
                } else if (name.equals("LastEvaluatedTableName")) {
                    require(value == JsonToken.VALUE_STRING, "LastEvaluatedTableName string required");
                    last = parser.getText();
                    require(last.matches("[A-Za-z0-9_.-]{3,255}"), "Bounded pagination name required");
                } else throw new IllegalStateException("Unexpected ListTables response field");
            }
            require(fields.contains("TableNames") && parser.nextToken() == null, "Complete single ListTables response required");
            require(last == null || (count == 1 && last.equals(table)), "Inconsistent Limit1 pagination metadata");
            return new int[]{count, last == null ? 0 : 1};
        }
    }

    /** Fixed dummy-only SigV4: canonical POST /, no query, sorted headers, SHA256 payload. */
    private static String readinessAuthorization(String timestamp, String authority, byte[] payload) throws Exception {
        String day = timestamp.substring(0, 8);
        String signed = "content-type;host;x-amz-date;x-amz-target";
        String headers = "content-type:application/x-amz-json-1.0\n" + "host:" + authority + "\n"
                + "x-amz-date:" + timestamp + "\n" + "x-amz-target:DynamoDB_20120810.ListTables\n";
        String canonical = "POST\n/\n\n" + headers + "\n" + signed + "\n" + sha256(payload);
        String scope = day + "/us-east-1/dynamodb/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n" + sha256(canonical.getBytes(StandardCharsets.UTF_8));
        byte[] date = hmac("AWS4SYNTHETICLOCALONLY".getBytes(StandardCharsets.UTF_8), day);
        byte[] region = hmac(date, "us-east-1");
        byte[] service = hmac(region, "dynamodb");
        byte[] key = hmac(service, "aws4_request");
        return "AWS4-HMAC-SHA256 Credential=SYNTHETICLOCALONLY/" + scope + ", SignedHeaders=" + signed
                + ", Signature=" + HexFormat.of().formatHex(hmac(key, toSign));
    }

    private static byte[] hmac(byte[] key, String text) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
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
