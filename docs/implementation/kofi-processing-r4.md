# R4: bounded Ko-fi processing and native Supporters evidence

Partial [#337](https://github.com/fewling/flutter-floating-lyric/issues/337) /
[#335](https://github.com/fewling/flutter-floating-lyric/issues/335) /
[#299](https://github.com/fewling/flutter-floating-lyric/issues/299) checkpoint.
**The migration goal is not complete.** AWS authentication remains deferred;
cost gate **NO_GO**. No merge, issue closure, hosted-CI-green, provider/cloud,
production or final-owner acceptance is claimed.

## Tested code and behavior

Spring code `2dacca3f80773a9cb917388a5d310e029e7978fc`; unchanged private contract `6aa7ea6c0a1db53fbd7714712fb33191ff8e9bd4`;
unchanged app source `36bd2d58121025701295dec6e3704c3b711873e3`. The evidence-only commit is not yet known.
[Local scope](../local-kofi-processing-scope.md) remains explicitly synthetic.

Accepted HTTP ingress still records an immutable receipt only. A separate real
`process-kofi-pending` invocation uses existing R2 one-page discovery/max1,
revalidates the full original key/digest and calls existing bounded R1 without
a manual event key. It preserves due/backoff, consumed slots, quarantine,
explicit replay and epoch/version fences; it adds no automatic trigger.
Actual APPLIED1/1, an observed scoped continuation, exact replay and an
APPLIED-filtered empty page retain the same receipt/public bytes.
Continuation is not a durable processed watermark; queryCount is not physical
SDK instrumentation. No private payload/mapping/payment metadata is published.

## Actual verification

- Final clean `local-suite-02`: **39 passed**, zero failures/errors/skips.
  Final ordinary backend check/package/launcher: **145 passed**. Both bind the
  same **365 stable inputs**;49 owned local DB launches stopped ordinarily and
  39 observed ports were refused. Zero new Kotlin warnings; two exact baseline
  AuthControllerTest deprecations and unchanged generated-Java notes remain.
- First genuine **CLI64 RED** and unchanged one-test GREEN remain distinct.
  Focused9 and earlier full39 on7de are historical, not final-code substitutes.
  Final2dacca removes only a redundant test-support null check; production bytes
  are unchanged. Later full tiers reverify it without overwriting pending flags.
- MVP production Spec/Standards reviews have zero findings. Rejected native v1
  guard diagnostics remain retained; v2 compatibility and capture-only controls
  passed separate static rechecks. The final independent closed-native audit is
  hash-bound with zero findings; it is not another runtime execution.

## Closed bounded native journey

The actual backend completed **14 commands** and root/reviewer inspected
**six fresh tree/PNG scenes**: baseline, processed, exact replay, warm offline,
cold offline and restored. One Native Processing337 row/December2026 survives
replay/offline/reconnect. The cold/restored PID remained4833. Exact existing APK
`f4f667c718c03ef19c61b31c1450b8b81fe059614f9321348d17199a2ecbf654`, kernel `e6b0d6349ee9c9bae3391eba27714384af9c5dd61207612368ec42fb9f048ee4`, lyrics and preferences were preserved without a
rebuild/install/data reset. Supporters Hive writes are expected.

The API stopped/restored at the same origin/dataset. Config truthfully stayed503;
handled outage errors are not omitted. Native request attribution is inferred
from isolated action windows and unmatched real access logs, not UA instrumentation.
API termination was deliberately non-graceful Windows termination; DB/AVD had
ordinary acknowledged exit0. Final owned process/port cleanup is independently
bound; there is no blanket all-processes-exit0 claim.

## Explicit unresolved boundary

Capture from device-local **2026-12-05 00:18:55.113** drained without a captured
framework firstError or package ANR. **An earlier background
MediaNotificationListener ANR (PID1439,00:14:50.928) is unresolved outside that
capture window.** First-trigger trace/logs, cause and fix are not established.
This is not a whole-boot ANR-clean or zero-exception-log claim.

Root collector/schema/parser diagnostics and literal bounded viewport/owned-stop
deviations remain separate evidence. Original PNGs are primary; compatibility
JPEGs are labelled previews, not replacement evidence or blank-screen proof.

[Machine packet](kofi-processing-r4.json) binds exact receipts/source hashes and
retained qualifications. Real provider delivery, deployed/authenticated processing
authority, alert delivery, handover/restore/watermark, cloud/cost and owner gates
remain open. No private form/token/email or APK bytes are embedded.
