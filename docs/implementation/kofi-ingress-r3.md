# R3: local Ko-fi receipt and native Supporters evidence

Partial #337/#335/#299 checkpoint. **The migration goal is not complete.** AWS
authentication remains deferred; cost is **NO_GO**. No production/provider/cloud,
merge, issue closure, hosted CI-green or final-owner acceptance is claimed.

## Tested source and behavior

Spring `b02a699cc0f5fdd45cca4071856a5a1a0f80daa8`; private contract `6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4`; app source `36bd2d58121025701295dec6e3704c3b711873e3`.
The evidence-only commit is not yet known. [Scope](../local-kofi-ingress-scope.md)
and [operator guide](../local-kofi-ingress.md) define the private local-only route.
Its generated carrier comes from the separate private OpenAPI source, not the
Android public contract (carrier SHA256 `7996e129ff332afd74822e8b90bb00a181ea304374cff5bcfc6ddd77b801e52f`).

Strict bounded form/UTF8/JSON and token admission feed the shared immutable store;
exact decoded bytes determine the digest. Matching durable retries reuse the
original mapping. Privacy-gated names retain legacy trim semantics; date fallback
is sampled once at public-representable precision. An HTTP acknowledgement is
receipt-only: **existing explicit R1 recovery publishes separately**, never an
automatic ingress effect. Default/real provider callbacks are not enabled.

## Actual verification tiers

- Fresh offline JDK25 all-module ordinary `check`, core `bootJar`/`lambdaZip`
  and launcher build: **140 passed**, zero failures/errors/skips, **354 stable
  inputs**. Zero new Kotlin compiler warnings; the two exact baseline
  AuthControllerTest `asText` deprecations remain. Selected fresh artifacts bound.
- Full tagged real-Dynamo local batch: **35 tests, 1 failure**, 354 stable inputs;
  failure is the first inbox CreateTable header-read timeout, before replay or
  Ko-fi behavior. All 42 owned launches stopped ordinarily. Positive stopped
  inbox metadata does not establish acknowledgement/commit timing. Root cause
  remains unproven; no timeout widening or causal product fix is claimed.
- Same-source isolated replay retry: **1 passed** with 221 stable inputs after a
  separately retained TMPDIR-driver failure. This is **not a clean full batch**.
  Earlier affected batch remains **21/1**; its unchanged guard retry passed one
  case. Whitespace regression moved from **4 tests/3 failures** to **4/0**.
- Latest unchanged full tagged repeat: **PASSED, 35 tests,
  0 failures**, 354 stable inputs; ordinary cleanup
  independently confirmed. This later result does not rewrite failed01 or prove
  a cause/fix for that original timeout.
- Independent source Spec, final Standards closure and private-contract reviews
  have zero current findings. The final closed native protocol audit is separately
  required and hash-bound; static reviews are not additional runtime tests.
- Original private APK controller failed after six exit0 stages; its first audit
  wrapper also failed. The exact-original-APK v2 re-audit passed without rebuild.
  APK SHA256 `f4f667c718c03ef19c61b31c1450b8b81fe059614f9321348d17199a2ecbf654`, kernel `e6b0d6349ee9c9bae3391eba27714384af9c5dd61207612368ec42fb9f048ee4`. The local origin override is private,
  not a published app/public-contract change; APK bytes/private forms are not embedded.

## Actual closed native journey

The owned real backend completed **13 commands**. Real receipt admission left the
public page empty; separate explicit R1 recovery produced one privacy-safe Ko-fi
row. Replay/304, warm offline display, a cold process reading real Hive cache and
reconnect were exercised. Five saved native tree/PNG scenes show exactly one row.
The cold/reconnected PID remained **6810**; installed APK/kernel and original
lyrics/preferences were preserved. Final visual review reports no findings.

The UID capture drained without a captured first uncaught framework error or
package ANR in this interval. The owned AVD exited0; final process/port readback
passed, with unrelated processes/devices unoperated and PID reuse qualified.
API termination was deliberately non-graceful Windows termination; DynamoDB had
ordinary acknowledged exit0. Native `/v1/config` stayed truthfully **503**.
Old checkpoint pending flags remain untouched and are qualified by later records.
Derived compatibility JPEG previews are not primary capture or blank-screen proof.

## Boundaries

[Machine bindings](kofi-ingress-r3.json) identify actual receipts, exact source
hashes and retained failures; the local sealed index binds their supporting
artifacts. No reclassification of retained failures, real provider delivery, AWS/cost approval,
effective cloud permissions/durability, automatic scheduling, older-ANR fix,
rollout or overall child/parent completion follows from this bounded cohort.
