# Local runtime-configuration verification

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
