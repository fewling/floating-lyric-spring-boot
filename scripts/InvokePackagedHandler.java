import com.amazonaws.services.lambda.runtime.ClientContext;
import com.amazonaws.services.lambda.runtime.CognitoIdentity;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.floating.lyrics.core.lambda.StreamLambdaHandler;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringBootVersion;

/** Invokes the unpacked artifact locally; never contacts AWS. */
public class InvokePackagedHandler {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected event and response file paths.");
        }
        if (Runtime.version().feature() != 25) {
            throw new IllegalStateException("This compatibility check requires JDK 25.");
        }
        System.out.println("Local packaged invocation: Java " + Runtime.version()
                + ", Spring Boot " + SpringBootVersion.getVersion());
        var handler = new StreamLambdaHandler();
        try (InputStream input = Files.newInputStream(Path.of(args[0]));
                OutputStream output = Files.newOutputStream(Path.of(args[1]))) {
            handler.handleRequest(input, output, new LocalContext());
        }
    }

    private static class LocalContext implements Context {
        public String getAwsRequestId() { return "local-synthetic-request"; }
        public String getLogGroupName() { return "local-only"; }
        public String getLogStreamName() { return "local-only"; }
        public String getFunctionName() { return "local-configuration"; }
        public String getFunctionVersion() { return "local"; }
        public String getInvokedFunctionArn() {
            return "arn:aws:lambda:us-east-1:000000000000:function:local-only";
        }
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
