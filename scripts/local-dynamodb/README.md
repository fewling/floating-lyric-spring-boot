# Source-owned, pinned local DynamoDB test runtime

Local synthetic test tooling only. No AWS credentials, default credential chain,
provider secrets, real supporter data, telemetry, firewall or Docker changes are
needed. DynamoDB Local is a separate child JVM so its bundled SDK/Jackson/Jetty
libraries do not replace the application's locked runtime dependencies.

The original artifact-only launcher was exercised by root's `database-probe-01`:
local SQLite persistence, conditions/transactions, actual OS IPv4-loopback/PID,
ordinary exit 0 and listener absence. That result does **not** validate this
adapted source-owned fixture, core adapter integration or controlled restart.
Those require the separately tagged root-owned test task below.

## Version and actual listener boundary

`LoopbackDynamoDBLocal.java` requires the actual downloaded **3.3.2** distribution:

- Archive `publisher-dynamodb-local.zip`:
  `667cde09f96f4785cede4d107d8066011e5eeceb5dd4566ea8c74c0d378fe919`.
- Main `DynamoDBLocal.jar`:
  `67ed9662164dc9765ff3abca1c2f6f4edb5f6a92269812450215a679bdc71620`.

All extracted runtime files must match that archive exactly; added/changed
library files are rejected. Retain the verified publisher archive alongside the
extracted JAR and `DynamoDBLocal_lib` directory. Published binaries are not edited.
The private-field bridge and Jetty API require fresh review for another version.

The real CLI has no host switch. This helper calls the actual public
`ServerRunner.createServer(CommandLineInput)`, with persistent `-dbPath`,
`-sharedDb` and `-disableTelemetry`. It accesses only the verified private final
Jetty `server` field, sets the existing public connector host to `127.0.0.1`
**before** start and checks the actual bound `ServerSocketChannel` address/port.
It uses `safeStart`, which propagates bind errors; a loopback client URL alone
would not constrain the server. Runtime type/field/pin/host mismatch fails closed.
Telemetry must remain uninstantiated before and after start. This is local-only
test tooling, not a supported new CLI host flag or an outbound-network sandbox.

Before announcing `LOOPBACK_READY`, the launcher verifies the origin of the pinned
`SQLiteLibraryLoader` class and calls its public `initialize()` method. Native
extraction/loading therefore belongs to the existing 45-second fixture startup
wait, not the first SDK mutation's unchanged transport deadline. The separate
`LOOPBACK_SQLITE_NATIVE_READY` marker records that completed step. This does not
claim that every database/queue path is warmed or explain every slow response.

After `safeStart` and verification of the actual IPv4-loopback listener, but
before `LOOPBACK_READY`, the launcher makes **one** actual, read-only
`ListTables` request with `Limit: 1`. The fixed dummy-only SigV4 signature uses
region `us-east-1`; no AWS SDK client, default credentials, profile, proxy,
pagination follow-up, retry, table creation or data mutation is involved.
The direct JDK `Socket(Proxy.NO_PROXY)` sends one HTTP/1.1 request on one
connection. This avoids `HttpURLConnection`'s hidden header-write retry even
when its request uses fixed-length streaming mode.

The connection timeout is 1 second. Reading and parsing the response share one
10-second monotonic budget, with each socket read capped by its remaining time.
The response body is capped at 64 KiB and HTTP headers/chunk framing at 32 KiB.
The parser accepts bounded Content-Length, chunked or connection-close framing;
ambiguous, compressed, incomplete or oversized responses fail closed. An actual
HTTP 200 and a complete, strictly parsed ListTables JSON object are required.
Parsing uses the distribution's already-present `jackson-core-2.22.3.jar`, whose
bytes are archive-verified and whose public parser classes have explicit origin
checks. This adds no dependency to the launcher distribution or core runtime.

The `LOOPBACK_READ_PATH_READY` or `LOOPBACK_READ_PATH_FAILED` JSON log record
retains actual status, complete-body byte count and SHA-256 when available,
read/write completion, parsed table count/pagination, timings, phase and failure
class. It does not print request headers, signatures, credentials, raw response
bodies or table names. On failure no `LOOPBACK_READY` is emitted; the existing
owned-server `finally` path stops that server. A failed startup is still a failed
fixture run, not an ordinary-exit-0 receipt or a clean-resume marker.

Both native loading and this single read stay inside the **unchanged 45-second**
outer fixture startup wait. The production SDK's existing 1/3/4/5-second limits
are not widened. Readiness proves that this one actual DB read completed; it
does not guarantee subsequent DDL/transaction latency, warm every database or
queue path, explain previous SDK timeouts, or justify retrying failed tests.

## Compile and runtime task wiring (root owns build files)

The test fixture is
`services/core/src/test/kotlin/com/floating/lyrics/core/supporters/LocalDynamoFixture.kt`,
package `com.floating.lyrics.core.supporters`. It has no AWS SDK types. It uses
the existing Jackson/JVM test dependencies for readiness/receipt JSON.

Root must provide a `compileLocalDynamoLauncher` **JavaCompile** task:

1. Source only this directory's `LoopbackDynamoDBLocal.java`.
2. Java toolchain 25; UTF-8; `-proc:none`.
3. Compilation classpath is the pinned distribution's `DynamoDBLocal.jar` plus
   its `DynamoDBLocal_lib/*.jar`, not the core application's dependencies.
4. Output a dedicated classes directory, e.g. `services/core/build/local-dynamodb-classes`.

The separately registered `localSupportersStoreTest` task must depend on that
compiler task, use JUnit Platform tag `local-dynamodb`, serialize its forks/tests,
and pass these explicit system properties into its test JVM:

- `local.dynamodb.distribution`: existing absolute pinned distribution directory.
- `local.dynamodb.artifacts`: existing absolute task-owned scratch/artifact
  directory; root creates it, not a default system temp directory.
- `local.dynamodb.launcher.classes`: existing absolute compiler output directory.
- Optional `local.dynamodb.java`: explicit Java 25 executable. Otherwise the
  fixture uses its current test JVM's `java.home/bin/java[.exe]`.

Ordinary `:services:core:test` excludes `local-dynamodb`; missing prerequisites
must fail the explicitly selected local task, not silently skip a requested
integration check. Gradle does not automatically forward outer system properties:
root must wire them onto the selected `Test` task. Do not enable JUnit parallel
execution for these tests or overlap them with another root runtime lease.

Fixture lifecycle API (the calling test class must have `@Tag("local-dynamodb")`):

```kotlin
val database = LocalDynamoFixture.start(LocalDynamoFixture.availablePort())
val endpoint: URI = database.endpoint
database.stop()
database.restart()
database.close()
```

Actual core tests write through the production adapter before restart, reconstruct
the adapter afterwards and assert literal persisted receipt/projection/public HTTP
behavior. Observe a behavioral RED first; setup errors are not behavioral REDs.

## Ownership, restart and ordinary stop

`start(port)` accepts one explicit 1024–65535 port. `availablePort()` optionally
selects an available IPv4-loopback port before launch; a subsequent bind race
fails instead of choosing another endpoint. The fixture creates a fresh private
directory beneath the supplied artifacts root. It never deletes datasets/logs.

The child receives only distribution, that owned root, a fixture-generated UUID,
port and `create`/`resume`. There is no arbitrary database-path argument. Its
fixed `dataset/db` path, owner manifest, version/archive/JAR pins and exact root
must agree. An exclusive file lock prevents concurrent adoption. Create refuses
an existing dataset; resume requires matching ownership **and** a clean-stop
marker left after successful handler/server shutdown. Missing/foreign/partial
ownership, symlinks and unexpected dataset-root entries fail closed. Resume
consumes only its exact lifecycle marker, never deletes/replaces database data.

`stop()` retains the fixture for a later `restart()`; `close()` additionally
prevents further use. `restart()` ordinarily stops a running child first, then
reopens only the fixture's own previously acknowledged dataset with the same
owner/root/pins. A forced/failed startup or shutdown is not a clean restart path.
This manifest is a guard against accidental adoption, not a hostile-user security
boundary or a cloud durability guarantee.

Each child uses a retained stdin pipe and a whitelist-only environment containing
OS loader directory metadata, owned temp paths and telemetry-off metadata.
Inherited AWS/profile/JVM option variables are not passed or logged. Readiness
must match the exact child PID, IPv4 host/port, version/pins and real DB path.
Only then is `endpoint` available to the calling test's adapter/client.
The owned child explicitly emits Java stdout/stderr as UTF-8 before startup;
Windows' redirected default charset must not corrupt the readiness database path.
Caller-to-JVM argument transport remains a separate boundary: raw characters
outside the native argument charset were observed to be lost before this helper
ran. Do not repair an altered token or call that a database failure.

Stop sends `stop` plus newline and closes stdin; it waits for normal exit **0**,
`LOOPBACK_STOPPED`, reader completion, child PID absence, connection refusal at
the selected port and the clean ownership marker. Timeouts force only the exact
owned child and fail the test; they are recorded as forced, not normal shutdown.
Per-attempt stdout and JSON receipts remain in the owned artifact directory.
Root additionally performs its independent OS listener/PID readback when sealing
the runtime evidence. Fixtures/emulators do not prove deployed IAM, throughput,
conflict behavior, provider authenticity, billing, Android or production parity.
