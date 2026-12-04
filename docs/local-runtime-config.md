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
on every request. A missing, unreadable, syntactically invalid, or wire-schema-incompatible file returns
the same safe 503; restoring it allows a subsequent read on the same server.
The file option has no effect without the explicit fixture profile. Do not
place secrets or production exports in the synthetic input file.

### Verified local immutable artifacts (#317 foundation)

The contract repository's source-owned
[offline artifact command](https://github.com/fewling/flutter-floating-lyric-openapi/tree/feat/aws-migration-299/tools/config_artifact)
builds from explicit pinned Git blobs and independently verifies formal schema,
Git provenance, and content digests. The draft
[format 1](https://github.com/fewling/flutter-floating-lyric-openapi/blob/feat/aws-migration-299/docs/configuration-artifact-v1.md)
keeps the exact source bytes in base64 outside the public policy projection.

Within `local-fixture` only, select that artifact using all three properties:

```text
--local.runtime-config-artifact=<absolute-synthetic-artifact-json-path>
--local.runtime-config-artifact-sha256=<externally-verified-artifact-sha256>
--local.runtime-config-schema-sha256=<externally-verified-exported-schema-sha256>
```

Do not combine artifact options with `local.runtime-config-file`. Any nonempty
artifact option, including whitespace, selects artifact mode; missing, invalid,
or conflicting options return safe 503 rather than silently using a fixture.
With no artifact options, existing bundled/raw fixture behavior is unchanged.
Other profiles remain unavailable even when artifact properties are supplied.

Every request opens the file once, reads at most 1 MiB plus one detection byte,
checks the expected complete-file digest, validates the strict envelope and
schema pin, then verifies the exact decoded source digest and the 512 KiB source
limit. UTF-8, duplicate keys, trailing JSON, canonical padded base64, exact numeric
schema/polling values, and the existing runtime wire guard are enforced before
the controller can return 200 or 304. No provenance or storage-only polling field
enters public JSON; the policy-only ETag remains separate from artifact identity.
Corrupt or missing storage returns safe 503 without success headers; repairing
the exact expected artifact permits a later successful read on the same server.

This JVM adapter does **not** run Git or a general JSON Schema validator. Full
formal schema/provenance verification belongs to the offline command; local
externally supplied digests are not a permissioned production release mechanism.
The expected selection is fixed for this adapter's lifetime. S3 publication,
atomic DynamoDB pointer activation, independently authorized rollback/emergency
controls, running Android acceptance, and production rollout remain unverified.

### Conditional reads (#317 transport foundation)

`GET /v1/config` returns a strong `ETag` derived from the exact UTF-8 JSON bytes
served, not only from `revision`. A flag change under the same operator-supplied
revision therefore changes the validator. `Cache-Control: no-cache` requires
revalidation rather than granting an HTTP freshness interval. This is not a
polling schedule or paid-work authorization.

The endpoint reads and validates the selected source on every conditional
request before any successful response. Missing storage and malformed or
incompatible wire values remain safe HTTP 503 with no validator, even when
`If-None-Match` is present. The dependency-free wire guard follows the existing
schema's required fields, types, optional non-null values, revision constraint,
and provider/family enums; unknown additional properties remain allowed. It is
not the future release-activation pipeline or immutable-storage gate.
The schema-version check compares the exact numeric value to one: `1`, `1.0`,
and `1e0` are equivalent integer values under
[JSON Schema's numeric semantics](https://json-schema.org/understanding-json-schema/reference/numeric#integer).
The fixture parser preserves decimal precision so a near-one fraction cannot
round into a supported version; strings, booleans, and other numeric values
remain invalid.

An unchanged strong or weak validator, a matching tag in a list, or the existence
wildcard `*` returns HTTP 304 without a body, retaining `ETag` and cache-control
headers. These are the conditional GET semantics from
[RFC 9110 section 13.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#name-if-none-match)
and [section 15.4.5](https://www.rfc-editor.org/rfc/rfc9110.html#name-304-not-modified).

The dependency lock resolves Spring Web/WebMVC **7.0.8** (not the current online
reference's 7.1 line). Its automatic `ResponseEntity` conditional GET handles
concrete strong/weak/list comparisons. Its
[`ServletWebRequest.matchRequestedETags`](https://github.com/spring-projects/spring-framework/blob/v7.0.8/spring-web/src/main/java/org/springframework/web/context/request/ServletWebRequest.java)
only treats the wildcard as existence for unsafe methods, so the controller
handles a standalone `*` explicitly after validating the source. No dependency
was upgraded to obtain conditional behavior.

This transport foundation does not complete #317. Git/S3/DynamoDB release
activation, independent rollback/emergency controls, bounded launch/resume/
pre-paid/foreground refresh, and the future AWS paid-admission boundary remain
separate work. Client disk snapshots are still display-only; receiving a
configuration response is not permission to spend.

### Bounded success-response scheduling (#317 / CFG-005)

The additive in-review `Configuration-Refresh-After` response header is separate
from the public policy JSON and from `Cache-Control: no-cache`. Successful 200
and bodyless 304 responses emit one decimal integer in the inclusive range
30–300 seconds; the local source defaults to 300. This is a scheduling hint,
not policy validity, HTTP freshness, or permission to spend.

Only the explicit local-fixture source reserves the optional storage-only root
field `pollAfterSeconds`. Absence means 300. A present null, boolean, string,
fraction, or out-of-range number makes authority unavailable and returns the
existing safe 503 without an ETag or success scheduling header. JSON-equivalent
integral forms such as `60.0` and `6e1` are accepted exactly; fractions and large
numbers are never truncated or rounded into range.

Each request opens and parses its source once into a private selection containing
public policy and separately validated delivery metadata. The root control field
is removed from a deep-copied public projection before wire validation,
serialization, exact-byte hashing, and publication. Changing only that field in
a private synthetic file on the same running server changes the scheduling
header without changing the public body or ETag. Strong, weak, list, and
standalone-wildcard conditional reads retain the scheduling header on 304.
Invalid policy or metadata is rejected before any conditional success.

For a local demonstration, copy the bundled synthetic fixture into a new ignored
build directory, add `"pollAfterSeconds": 60` at its root, and pass that file with
the existing `--local.runtime-config-file` option. Editing it between requests
does not require a restart. Do not modify a fixture used by another app/native
verification. This is not a startup-only property, public policy field, disk
client cadence, deployed AWS store, or release/activation mechanism. Other
profiles remain unavailable, even if the local-file option is set.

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

Add `-Offline` when the locked dependencies and Gradle distribution are already
cached and verification must avoid dependency-network requests.

This script builds `:services:core:lambdaZip`, extracts the resulting
`services/core/build/distributions/core-local-lambda.zip` into a new build
directory, and invokes the real handler using only the artifact's `lib/*`
classpath. It checks synthetic HTTP 200, matching weak-validator HTTP 304 with
an empty body and matching cache/default-cadence headers, a new private fixture
whose cadence-only change returns the same policy ETag with 304 and a 60-second
header, invalid metadata returning safe 503 without success headers, and
unconfigured HTTP 503. These packaged cases run in separate Java processes;
the HTTP and HTTP API v2 integration tests additionally exercise source changes
within one running server/handler. The source-launcher helper supplies synthetic Lambda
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

### Verify a Git-built artifact through one packaged handler

Prepare the contract repository's locked Python 3.14/uv tool environment first
(see its command README). Then use explicit full configuration/schema commits:

```powershell
.\scripts\verify-local-config-artifact.ps1 `
  -ContractRepository '<local-contract-repository>' `
  -ConfigCommit '<reviewed-full-configuration-Git-commit>' `
  -SchemaCommit '<reviewed-full-contract-Git-commit>' `
  -JavaHome '<JDK-25-directory>' -Offline
```

By default the configuration input is this repository's synthetic JSON fixture.
`-ConfigRepository` and `-ConfigPath` can select another explicitly synthetic
pinned Git blob; worktree edits are not release inputs. `-OutputDirectory` may
select a new durable directory; existing evidence directories are never reused.

The command builds and independently verifies the content-addressed artifact,
builds/extracts the real Lambda ZIP, then makes five reads through one handler in
one local JVM: valid 200, conditional 304, digest-mismatched serving-copy 503,
missing-copy 503, and repaired-copy 304. It compares the public policy and cadence
with the Git-built input and retains responses, native logs, digests and runtime
JAR inventory. Only a private serving copy is mutated; the immutable original is
not changed. It checks that the helper exited and the serving copy was restored.

The local expected selection stays fixed throughout this sequence. Separate
invocations with different valid artifacts are not a live active-pointer switch,
permissioned rollback, AWS invocation, or Android configuration refresh proof.

## Verification scope

Verification tier: **local cross-repository integration and packaged-runtime
execution**. See [the recorded check results](verification/local-runtime-config.md).
The parent delivery separately owns the Android main/overlay flow and final
review. Passing these backend/client checks is not a claim that all of #314,
the AWS migration, or its live budget gate is complete.
