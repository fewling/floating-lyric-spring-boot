# Packaged local AI-disable rehearsal

This command exercises the separate synthetic operator CLI and the existing
HTTP entrypoint using **the JARs actually extracted from the Lambda ZIP**. It
does not use Gradle's test classpath or a copied implementation. Only Python's
standard library, JDK 25, local files/processes and `127.0.0.1` are used.

Build the ordinary Boot artifact and Lambda ZIP with the pinned JDK, then use
a fresh output directory:

```powershell
$env:JAVA_HOME = '<JDK-25-directory>'
.\gradlew.bat :services:core:bootJar :services:core:lambdaZip --offline --console=plain --no-daemon
python tools/restriction_rehearsal/verify.py `
  --java "$env:JAVA_HOME/bin/java.exe" `
  --zip services/core/build/distributions/core-local-lambda.zip `
  --output '<new-absolute-local-evidence-directory>'
```

The runner initializes **fresh synthetic storage only**, starts two sequential
loopback HTTP processes, checks enabled baseline/outage/independent disable/
recovery/conditional read/baseline rollback/restart/retry/rejection behavior,
and stops its own processes in `finally`. It retains command exits/stdout/stderr,
HTTP headers/bodies, runtime JAR digests and a receipt. Existing output directories
are rejected; no input archive, retained store or unrelated process is deleted.

The journal-write fault is exercised separately by the JVM regression suite,
using an explicitly injected I/O failure after the actual local state write.
This runner does not claim to reproduce IAM, a disk permission, a power loss,
S3 versioning, DynamoDB atomicity, remote provider work or Android behavior.

See [scope and retained gates](../../docs/local-ai-restriction-scope.md). Passing
this rehearsal does not complete #318, authorize paid work, or grant a clear.
