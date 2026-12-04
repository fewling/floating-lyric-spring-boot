import com.amazonaws.services.lambda.runtime.ClientContext;
import com.amazonaws.services.lambda.runtime.CognitoIdentity;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.floating.lyrics.core.lambda.StreamLambdaHandler;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Five reads of one extracted Lambda runtime; no AWS invocation or activation. */
public class InvokeArtifactRecovery {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || Runtime.version().feature() != 25) {
            throw new IllegalArgumentException("Expected event, serving-copy, immutable artifact, receipt; requires JDK 25.");
        }
        Path serving = Path.of(args[1]);
        byte[] original = Files.readAllBytes(Path.of(args[2]));
        var stored = JSON.readTree(original);
        var expectedPolicy = (ObjectNode) JSON.readTree(Base64.getDecoder().decode(
                stored.path("configurationBase64").stringValue()));
        String expectedCadence = expectedPolicy.has("pollAfterSeconds")
                ? expectedPolicy.get("pollAfterSeconds").bigIntegerValue().toString() : "300";
        expectedPolicy.remove("pollAfterSeconds");
        Files.write(serving, original);
        var event = (ObjectNode) JSON.readTree(Files.readAllBytes(Path.of(args[0])));
        var results = JSON.createArrayNode();
        var handler = new StreamLambdaHandler();
        try {
            var initial = invoke(handler, event);
            require(initial.path("statusCode").intValue() == 200, "Valid artifact must return 200.");
            String validator = initial.path("headers").path("ETag").stringValue();
            require(validator != null && validator.matches("\"[0-9a-f]{64}\""), "Missing strong policy ETag.");
            var policy = JSON.readTree(body(initial));
            require(policy.equals((left, right) -> left.isNumber() && right.isNumber()
                    ? left.decimalValue().compareTo(right.decimalValue()) : (left.equals(right) ? 0 : 1), expectedPolicy),
                    "Packaged policy differs from the Git-built artifact's public policy.");
            require(policy.path("schemaVersion").intValue() == 1 && policy.path("featureFlag").isObject(),
                    "Expected the current public policy schema.");
            require(!policy.has("configurationBase64") && !policy.has("source") && !policy.has("schema")
                    && !policy.has("pollAfterSeconds"), "Storage provenance must not leak into public policy.");
            success(initial, validator, expectedCadence, false);
            results.add(record("valid", initial));

            ((ObjectNode) event.get("headers")).put("if-none-match", "W/" + validator);
            var unchanged = invoke(handler, event);
            success(unchanged, validator, expectedCadence, true);
            results.add(record("conditional", unchanged));

            // Mutate a serving copy only, never the content-addressed original.
            Files.write(serving, concat(original, new byte[] {'\n'}));
            var corrupt = invoke(handler, event);
            unavailable(corrupt);
            results.add(record("digest-mismatch", corrupt));

            Files.delete(serving);
            var missing = invoke(handler, event);
            unavailable(missing);
            results.add(record("missing", missing));

            Files.write(serving, original);
            var repaired = invoke(handler, event);
            success(repaired, validator, expectedCadence, true);
            results.add(record("repaired", repaired));

            var receipt = JSON.createObjectNode();
            receipt.put("scope", "One local extracted-ZIP JVM/handler; no AWS or activation proof");
            receipt.put("pid", ProcessHandle.current().pid());
            receipt.put("javaVersion", Runtime.version().toString());
            receipt.set("results", results);
            Files.writeString(Path.of(args[3]), receipt.toString() + "\n", StandardCharsets.UTF_8);
            System.out.println("Artifact recovery: 200/304/503/503/304 in one packaged handler process.");
        } finally {
            Files.write(serving, original);
        }
    }

    private static JsonNode invoke(StreamLambdaHandler handler, JsonNode event) throws Exception {
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(event.toString().getBytes(StandardCharsets.UTF_8)),
                output, new LocalContext());
        return JSON.readTree(output.toByteArray());
    }

    private static String body(JsonNode response) {
        String value = response.path("body").asString("");
        return response.path("isBase64Encoded").asBoolean(false)
                ? new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8) : value;
    }

    private static void success(JsonNode response, String validator, String expectedCadence, boolean conditional) {
        require(response.path("statusCode").intValue() == (conditional ? 304 : 200), "Unexpected success status.");
        require(validator.equals(response.path("headers").path("ETag").stringValue()), "Policy ETag changed.");
        require("no-cache".equals(response.path("headers").path("Cache-Control").stringValue()), "Missing no-cache.");
        String cadence = response.path("headers").path("Configuration-Refresh-After").stringValue();
        require(cadence != null && cadence.matches("[0-9]+")
                && Integer.parseInt(cadence) >= 30 && Integer.parseInt(cadence) <= 300, "Invalid polling hint.");
        require(expectedCadence.equals(cadence), "Polling hint differs from the Git-built artifact.");
        if (conditional) require(body(response).isEmpty(), "A 304 must not contain a body.");
    }

    private static void unavailable(JsonNode response) throws Exception {
        require(response.path("statusCode").intValue() == 503, "Unavailable artifact must return 503.");
        require(!response.path("headers").has("ETag")
                && !response.path("headers").has("Configuration-Refresh-After"), "Unavailable must not validate policy.");
        var error = JSON.readTree(body(response));
        require("POLICY_UNAVAILABLE".equals(error.path("code").stringValue())
                && "Runtime configuration is unavailable.".equals(error.path("message").stringValue()),
                "Expected safe unavailable error.");
    }

    private static ObjectNode record(String scenario, JsonNode response) {
        var value = JSON.createObjectNode();
        value.put("scenario", scenario);
        value.set("response", response);
        return value;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = java.util.Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static class LocalContext implements Context {
        public String getAwsRequestId() { return "local-artifact-recovery"; }
        public String getLogGroupName() { return "local-only"; }
        public String getLogStreamName() { return "local-only"; }
        public String getFunctionName() { return "local-configuration-artifact"; }
        public String getFunctionVersion() { return "local"; }
        public String getInvokedFunctionArn() { return "arn:aws:lambda:us-east-1:000000000000:function:local-only"; }
        public CognitoIdentity getIdentity() { return null; }
        public ClientContext getClientContext() { return null; }
        public int getRemainingTimeInMillis() { return 30_000; }
        public int getMemoryLimitInMB() { return 1024; }
        public LambdaLogger getLogger() {
            return new LambdaLogger() {
                public void log(String message) { System.err.print(message); }
                public void log(byte[] message) { System.err.write(message, 0, message.length); }
            };
        }
    }
}
