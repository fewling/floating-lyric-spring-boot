# Local runtime-configuration tracer (#314)

This is a **local, synthetic read path**, not a deployed AWS environment. It does
not prove AWS cold-start latency, regional availability, billing, migration-hook
timing, production configuration parity, or a passed GATE-COST decision. No
infrastructure, provider calls, authentication rollout, or production data is
part of this tracer.

## Contract and boundaries

The authoritative contract is the existing
[OpenAPI repository](https://github.com/fewling/flutter-floating-lyric-openapi/commit/b99c02bcee046d634aa7808b9206df063a53209a).
`GET /v1/config` returns `RuntimeConfigResponseDTO`: schema version, revision,
existing `FeatureFlag`, and optional existing `ForceUpdateConfig`. An absent
update policy is omitted rather than an incomplete `ForceUpdateConfig` object.
Unavailable authoritative storage returns HTTP 503 with `POLICY_UNAVAILABLE` and
a generic message. The API contains no secrets.

The
[generated Dart client](https://github.com/fewling/flutter-floating-lyric-pkg-generated-openapi/commit/8ff4e63be499a1c1bba052d7bb0b7a5e6796e4a2)
was regenerated with the source-owned workflow and OpenAPI Generator 7.23.0.
Its call is `api.getRuntimeConfigApi().getRuntimeConfig()`. Its optional update
field is `ForceUpdateConfig?`; no alternate hand-written client DTO is needed.

The Spring controller depends only on `RuntimeConfigReadPort`. This deliberately
small storage seam currently has two compositions:

- Explicit `local-fixture` profile: read the bundled, clearly synthetic JSON.
- Every other profile, including the default: return safe unavailable; do not
  silently serve the fixture or connect to an unconfigured cloud store.

For local failure/recovery demonstrations only, `local-fixture` also accepts
`--local.runtime-config-file=<absolute-synthetic-json-path>`. The file is read
on every request. A missing, unreadable, or syntactically invalid file returns
the same safe 503; restoring it allows a subsequent read on the same server.
The file option has no effect without the explicit fixture profile. Do not
place secrets or production exports in the synthetic input file.

The fixture revision is `local-synthetic-v1`. Both AI flags are false, providers
are empty, and forced update is false. The displayed minimum version and
changelog are test data, not production update policy. Local lyrics/cache remain
application-owned and are not touched by this endpoint.

## Preserved and exercised versions

- Kotlin 2.3.21, Spring Boot 4.1.0, Java language/toolchain 25, Gradle 9.5.1:
  original repository choices, unchanged.
- AWS serverless Java container Spring Boot 4 adapter: **3.0.5**, explicitly
  pinned; the core module's resolved dependencies are in
  [gradle.lockfile](../services/core/gradle.lockfile).
- Actual verification JDK: Temurin **25.0.5.1+2-LTS**, Windows x64. Its
  [official archive](https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip)
  SHA-256 was verified as
  `849D380AB0A64D9098E7D3A2DE28BEB73841C3B255C8284F019CCD8748C5EB5B`.
  The installation was task-scoped; no host-wide JDK setting was changed.

### Why the explicit auto-configuration exclusion exists

The adapter transitively brings
`spring-cloud-function-serverless-web:5.0.4`. Its
[`ServerlessAutoConfiguration` source](https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-function-serverless-web/5.0.4/spring-cloud-function-serverless-web-5.0.4-sources.jar)
registers a no-op servlet server ahead of Tomcat, even in an ordinary HTTP
launch. Observed behavior before the fix: the event test passed, but a normal
HTTP application reported port zero without listening, and real HTTP tests
failed with `ConnectException`/`BindException`.

`CoreApplication` excludes only that competing auto-configuration. Normal HTTP
then uses Tomcat; the
[AWS adapter](https://repo.maven.apache.org/maven2/com/amazonaws/serverless/aws-serverless-java-container-springboot4/3.0.5/aws-serverless-java-container-springboot4-3.0.5-sources.jar)
supplies its own servlet factory for HTTP API v2 events. Both modes are exercised
together, without changing Spring/Kotlin/Java versions or replacing the adapter
with a mock.

## Run the loopback HTTP server

Use a JDK 25 installation. In PowerShell from the repository root:

```powershell
$env:JAVA_HOME = '<JDK-25-directory>'
$env:PATH = "$env:JAVA_HOME/bin;$env:PATH"
.\gradlew.bat :services:core:bootJar --console=plain
& "$env:JAVA_HOME/bin/java.exe" -jar services/core/build/libs/core-0.0.1-SNAPSHOT.jar --spring.profiles.active=local-fixture --server.address=127.0.0.1 --server.port=18087
```

In another shell:

```powershell
Invoke-RestMethod http://127.0.0.1:18087/v1/config
```

The runnable Boot JAR and Lambda ZIP are separate artifacts. Neither command
deploys anything. Omitting the fixture profile keeps the read unavailable.
Bind the development HTTP listener to loopback; Android forwarding and app
build configuration belong to the app integration, not this service.

To exercise last-good app behavior, copy
`services/core/src/main/resources/local/runtime-config.json` into an ignored
build directory and pass its absolute path with the file option above. Save a
changed synthetic revision/flag set to that file to produce a later read;
temporarily move the file aside for HTTP 503, then restore it for recovery.
This operator-only file seam adds no public write endpoint and does not model
production Git configuration or storage.

## Test the actual Lambda ZIP locally

```powershell
.\scripts\verify-local-lambda.ps1 -JavaHome '<JDK-25-directory>'
```

This script builds `:services:core:lambdaZip`, extracts the resulting
`services/core/build/distributions/core-local-lambda.zip` into a new build
directory, and invokes the real handler using only the artifact's `lib/*`
classpath. It checks both synthetic HTTP 200 and unconfigured HTTP 503 in
separate Java processes. The source-launcher helper supplies synthetic Lambda
context metadata; it does not emulate AWS infrastructure or contact AWS.

The ZIP has application/runtime JARs under `lib/`. The entry point is
`com.floating.lyrics.core.lambda.StreamLambdaHandler::handleRequest`.
Archive timestamps/order are normalized. The smoke checks that the pinned
adapter and handler class exist and that prototype auth/H2/signing resources
are absent. The ordinary auth service remains untouched and is not packaged.

The script writes the actual artifact hash and response receipts to
`services/core/build/local-lambda-smoke/receipt.json`. Build and receipt files
are ignored, not source-controlled. JVM source compilation and host load are
part of this local harness; elapsed times are **not** Lambda measurements.

## Verification scope

Verification tier: **local cross-repository integration and packaged-runtime
execution**. See [the recorded check results](verification/local-runtime-config.md).
The parent delivery separately owns the Android main/overlay flow and final
review. Passing these backend/client checks is not a claim that all of #314,
the AWS migration, or its live budget gate is complete.
