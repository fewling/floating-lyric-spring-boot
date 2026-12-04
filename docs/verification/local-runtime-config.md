# Local runtime-configuration verification

The original #314 results below remain historical. The #317 conditional-read
transport foundation is recorded in the final section; it does not complete the
independent configuration-delivery acceptance criteria.

Scope: #314 companion backend/OpenAPI/generated-client work only. All backing
configuration and HTTP API events below are explicitly synthetic. No AWS or
other paid endpoint was invoked.

## Baseline and red-green evidence

- Untouched backend baseline `0065cbdf18050e4975b67867694ecd1811eb4c6e`:
  `gradlew test --console=plain --no-daemon` returned **BUILD SUCCESSFUL**;
  JUnit XML contained **42 tests, 13 suites, 0 failures, 0 errors**.
- Real HTTP read regression: expected HTTP 200, observed HTTP 404 before the
  read controller existed. Minimal read implementation then passed.
- Safe unavailable regression: expected HTTP 503, observed HTTP 500 before the
  exception mapping existed. Safe error mapping then passed.
- Public Lambda entry-point regression: `ClassNotFoundException` before the
  handler existed. The real HTTP API v2 handler then returned HTTP 200.
- Putting the adapter on the normal HTTP classpath revealed the transitive
  no-op servlet server. Real HTTP requests failed even in an isolated HTTP
  test. Excluding the competing auto-configuration made all **4 core tests
  pass together, 0 failures, 0 errors** on Java 25/Spring Boot 4.1.0.
- Artifact regression: the local ZIP smoke failed with
  `task 'lambdaZip' not found in project ':services:core'` before packaging was
  implemented.
- Local file recovery regression: expected HTTP 503 for a missing explicitly
  selected synthetic file, observed HTTP 200 before the file seam existed.
  The regression then exercises restoring the file and reading its new
  synthetic revision through the same live HTTP server.
- Generated client: the new real HTTP transport test failed to compile before
  `getRuntimeConfigApi()` was generated. A source-level schema title correction
  removed an unwanted duplicate update-model type. The client then passed
  **46 tests**, and `dart analyze` returned **No issues found!**, exit zero.
  A fresh generation into an empty output directory independently passed both
  real transport tests and analysis, exit zero. Generator emitted code was
  normalized by source-owned automated steps, never manually patched.

## Actual running HTTP entry point

The executable `core-0.0.1-SNAPSHOT.jar`, using Java 25.0.5.1 and Spring Boot
4.1.0, listened on **127.0.0.1:18087**. A real loopback request returned:

```json
{
  "schemaVersion": 1,
  "revision": "local-synthetic-v1",
  "featureFlag": {
    "isAiTranslatorEnabled": false,
    "isLyricChoreographyEnabled": false,
    "aiTranslatorProviders": []
  },
  "forceUpdateConfig": {
    "minimumVersionAndroid": "6.0.0",
    "forceUpdate": false,
    "changelog": "Synthetic local configuration; no hosted services."
  }
}
```

This is a synthetic local service response, not a copied production
configuration. Android main/overlay evidence is recorded by the app owner.

The final executable JAR was also started with the local file-input option.
Actual same-process loopback responses were **200 -> 503 -> 200** while the
synthetic input file was moved aside and restored. It remained listening on
127.0.0.1:18087 for the separate Android integration.

## Final local results

Verification tier: **local cross-repository integration and packaged-runtime
execution**; no hosted-runtime or live-cost tier is claimed.

```text
gradlew test :services:core:lambdaZip --console=plain
BUILD SUCCESSFUL
JUnit XML: 46 tests, 15 suites, 0 failures, 0 errors
Core subset: 5 tests (context, 3 real HTTP cases, real HTTP API v2 handler)

gradlew :services:core:bootJar --console=plain
BUILD SUCCESSFUL

verify-local-lambda.ps1 -JavaHome <verified-JDK-25>
exit 0
Local packaged invocation: Java 25.0.5.1+2-LTS, Spring Boot 4.1.0
local-fixture: HTTP 200, local-synthetic-v1, AI off, empty providers
unconfigured: HTTP 503, POLICY_UNAVAILABLE, no fixture

Generated Dart client:
46 tests passed
dart analyze: No issues found! (exit 0)
Fresh source-driven generation: 2 transport tests passed; analysis exit 0
```

The final Lambda ZIP SHA-256 is:

```text
4D0F2816C42A91859332AE05A2829852326E4B937E29E1E3C37977E65D557268
```

`gradlew :services:core:jar --rerun :services:core:lambdaZip --rerun` also
returned **BUILD SUCCESSFUL** and the identical ZIP SHA-256. This checks
repeatable archive construction from unchanged compiled classes in the local
environment, not bit-for-bit reproducibility across arbitrary toolchains.

The core dependency graph was locked before the final JVM/package checks.
Unchanged auth/contracts checks were up-to-date from the passing original
baseline; all changed core behavior was executed again. The original auth
test source has two pre-existing `JsonNode.asText()` deprecation warnings;
there were no new Kotlin source warnings in the changed core code.

Durable reproduction instructions are in
[the local tracer guide](../local-runtime-config.md). On the implementing
workstation, raw baseline, RED, GREEN, final JVM/client logs, XML summaries,
and the actual loopback response receipt were retained under the task's
`evidence/` directory outside the Git worktrees. The packaged smoke creates a
new build directory per run and a machine-readable receipt under
`services/core/build/local-lambda-smoke/receipt.json`.

No paid gate, cloud deployment, Cognito hook, AI dispatch, production-parity,
or AWS timing assertion is inferred from these local results. The parent app
owner supplies Android/UI evidence and final review; neither companion branch
publication nor these checks closes #314.

## #317 conditional-read transport foundation

Verification tier: **local real-HTTP integration, all-module JVM build/checks,
and actual unpacked Lambda ZIP execution**. No AWS, provider, live cost, Android
lifecycle, bounded polling, or paid-admission result is claimed here.

Public regression seams: the live `/v1/config` HTTP endpoint and the public
no-argument Lambda handler. Tests do not mock the controller, storage port,
Spring HTTP machinery, or Lambda adapter.

Observed red-green sequence:

- A real 200 response failed the initial ETag expectation before conditional
  responses were added; the matching strong-validator 304/no-body test passed
  after the implementation.
- A parseable invalid current flag failed the expected-safe-503 regression;
  source validation then made it fail closed, followed by a legitimate restored
  source returning 304 with the original validator.
- The pinned Spring Web **7.0.8** automatic GET path returned 200 for the valid
  standalone wildcard, rather than the expected 304. Explicit post-validation
  wildcard handling made the protocol sequence pass without upgrading Spring.
- An out-of-range integer version produced 500 through the initial Jackson
  integer conversion. The safe wire guard returns 503 instead.
- A review regression exposed that `1.0` was incorrectly rejected. Exact numeric
  comparison and precision-preserving fixture parsing now accept `1.0` and
  `1e0`, while rejecting near-one fractions without rounding, unsupported
  versions, strings, and booleans.

The final HTTP suite also verifies weak and list comparison, no validator on
unavailable responses, malformed/empty/incompatible input rejection, source
repair, a changed effective flag producing a new validator despite an unchanged
revision, and rollback restoring the original body/validator. The incompatible
source matrix covers 20 named variants, including nested optional-null/type/enum
errors; a separate numeric sequence covers equivalent integer forms and
precision-sensitive fractions. These are local input-file changes, not the
future production activation pipeline.

Final execution returned:

```text
gradlew build --console=plain
BUILD SUCCESSFUL
JUnit XML: 51 tests, 15 suites, 0 failures, 0 errors, 0 skipped
Changed core: 10 tests (8 real HTTP cases, context, real HTTP API v2 handler)
Unchanged auth/contracts checks: UP-TO-DATE from passing baseline

verify-local-lambda.ps1 -JavaHome <verified-JDK-25>
exit 0
local-fixture: HTTP 200, ETag + Cache-Control:no-cache
local-fixture, matching weak validator: HTTP 304, empty body, matching headers
unconfigured: HTTP 503, POLICY_UNAVAILABLE, no fixture or ETag
```

No new changed-core Kotlin diagnostics were emitted. The JVM emitted its
existing bootstrap-classpath/class-data-sharing warning during tests; the
build/check exit was zero. `git diff --check` also returned zero.

The exercised Lambda ZIP SHA-256 was:

```text
27D5A956646C381A3962DE54970CA67087E13091069345BA2335FFCE916DCC7A
```

The explicitly synthetic fixture's returned strong ETag was:

```text
"35de7a7cdb23415c8db27c88b8c4c05182046113288b80492ed51aaf5b6ac6bd"
```

The raw step logs and a hash-bound receipt use the `etag-server-*` prefix in the
implementing workstation's task scratch area, for archival by the parent task.
The packaged script also writes the actual response receipt under
`services/core/build/local-lambda-smoke/receipt.json`. HTTP semantics, the pinned
Spring wildcard detail, and numeric-schema primary sources are linked in the
[conditional-read guide](../local-runtime-config.md#conditional-reads-317-transport-foundation).

These checks do not close #317 or the parent migration. Immutable release
activation, independent rollback/emergency restriction state, bounded lifecycle/
pre-paid/foreground refresh, AWS admission, and final review remain separate.
