# Local durable Afdian verification

This opt-in synthetic rehearsal retains authenticated lookup hints before provider
verification. It does not prove a live Afdian account, deployed reconciliation,
cloud durability, production migration, Android parity or cost compliance.
Do not use real credentials or send production callbacks to this local route.

## Processing responsibilities

- The existing local-supporter-store profile and explicit
  local.supporters-afdian.enabled=true composition remain loopback-only.
- Authentication and callback validation precede persistence. A new raw hint
  must fit both its event key and verification-journal key.
- Existing mapped receipts retain the original event/recovery key limits. If a
  longer verification key cannot fit, inspection reports a null journal and the
  bounded worker still uses existing R1 without provider verification. This is
  structural key impossibility, not an inference from a missing or failed read.
- The original inbox key stores immutable raw bytes and their SHA-256 as
  UNVERIFIED, without a fabricated mapped receipt or public versions.
- HTTP still returns empty 503 until a mapped receive is confirmed. Mapped exact
  replay returns empty 200 without sampling the clock or calling the provider.
  Neither response claims completed publication.
- Verification owns a separate typed journal in the existing inbox. An atomic
  handoff attaches the mapping and completes the unchanged verification claim.
  A stale owner cannot replace another claim's raw row.
- VERIFIED means mapped handoff, not publication. Existing recovery R1 and the
  positive writer-epoch fence remain the only path to APPLIED catalog state.
  No table, queue, background scheduler or independent catalog writer is added.

## Bounded local operator flow

All commands retain the existing --synthetic-local-only, explicit literal
loopback endpoint, table names and synthetic namespace arguments.

    discover-pending --platform afdian --max-evaluated-items 1

This performs one Query and includes original raw hints as well as mapped pending
events. Follow its actual continuation, including empty pages. A projected
candidate proves neither original ingress validation nor verification/publication.

    inspect-afdian-verification --platform afdian --event-id-base64 <exact-id>

This reads the original variant and verification journal without provider
credentials, provider I/O or clock sampling. An absent journal is null, not a
zero-attempt run. Verification metadata has no writer epoch or public versions.

    process-afdian-pending-synthetic --writer-epoch 1 --max-evaluated-items 1

This performs one discovery page and bounded verification/recovery decisions for
its candidates. It accepts an optional actual --cursor, not an event selection or
platform override. Explicit environment configuration is validated before client
construction:

- LOCAL_AFDIAN_PROVIDER_ENDPOINT: literal http://127.0.0.1:<port> fixture.
- LOCAL_AFDIAN_CREATOR_USER_ID: the selected synthetic creator.
- LOCAL_AFDIAN_API_TOKEN: the selected synthetic-only- fixture token.

There is no ambient-provider or AWS fallback. Credentials are not CLI arguments
or output fields. Preserve the original key/digest and inspect each candidate's
observed outcome; exit 0 alone does not mean APPLIED.

Provider verification performs one exact paid-order lookup, then at most four
newest-first default-50 order-prefix pages to select the first paid order for that
verified supporter, then at most four default-20 sponsor pages (80 sponsors).
The prefix bounds visited work (200 orders), not the creator's lifetime totals.
Newer unpaid or unrelated-user orders do not determine the mapping. All calls
share the unchanged five-second total provider budget and one-second
connect/two-second read deadlines. All advertised sponsor
pages must arrive with stable totals, exact page sizes and distinct valid sponsor
identities before even an early match can become a mapping. A failed page,
over-bound traversal or inconsistent data retains the raw hint and ordinary
verification backoff, not a partial mapped success. This bounded traversal does
not establish a provider snapshot or revision. Provider prefix position, never
trade-number text or aggregate payment timestamps, selects the latest paid order.

After verification ownership is confirmed, capture one detached, transactionally
read recognition baseline before provider work. An initialized catalog head is
required; missing/corrupt state is unavailable, not an assumed version0. A failed
baseline read leaves the owned run unfinished without provider I/O or a fabricated
backoff. Mapping fixes its expected version from this earlier baseline. Existing
R1 rejects a later stale version; neither replay nor publication may rebase it.
Regressing last-support time or changed first-support history is a conservative
declaration conflict, not an invented corrected history. Compare instants rather
than date text. Canonical order name/month supply names and duration; sponsor
identity/profile/plan/dates retain their existing authority.

The original hint and raw digest remain unchanged. Private `_afdianSource`
declaration metadata records the selection policy, hinted/canonical order IDs and
canonical prefix page. The complete declaration remains covered by its immutable
digest. Private inspection returns the validated metadata as `source` (null for
unverified/legacy records); it does not independently attest provider truth.
Neither the public wall nor its stored public snapshot includes that metadata.
An exact mapped replay returns before baseline/provider/time sampling.

## Retry and uncertainty semantics

Each acknowledged run permits at most three verification attempts, independently
of at most three existing publication attempts. Verification backoffs are five
seconds then thirty seconds. A RUNNING reservation lasts 300 seconds; expiry
permits a new fenced owner, not cancellation of an earlier operation.
Repeated pending HTTP callbacks cannot bypass these reservations or backoffs.

Exhaustion retains the raw hint and a privacy-safe LOCAL_JOURNAL_ONLY
quarantine notice. This is not external alert delivery. The typed journal's exact
revision/request-ID replay retains prior run history and declares a new pending
run without admitting work.

    replay-afdian-verification-synthetic --platform afdian --event-id-base64 <exact-id> --expected-verification-revision <inspected-revision> --replay-request-id <canonical-UUID>

This operator command requires the existing common synthetic-local options, but
accepts no writer epoch, provider configuration, cursor or time argument. Its
revision flag is verification-specific; publication replay-synthetic retains
--expected-recovery-revision. Argument validation finishes before client creation.
Replay itself performs no provider I/O, clock sampling or publication. The response
contains the actual current inspection and immutable four-field acknowledgement:
requestId, fromRevision, toRevision, newRunId. Exact duplicates do not reset a run;
a stale revision with a different request conflicts. The original acknowledgement
remains readable after later APPLIED publication, with the current observed state.
Legacy mapped keys that cannot fit the verification role have no possible
verification declaration and reject replay with conflict, while still supporting
inspection and normal existing-R1 publication.
Only the separately invoked bounded worker admits verification and existing R1.
The replay command does not claim external alert delivery or deployed repair.

Unknown writes are reconciled through exact consistent readback. An absent or
failed read is not proof of rollback, and ambiguous admission does not refund an
attempt. Verification completion and publication remain distinct transactions.

## Fresh immutable reconciliation observation

    reconcile-afdian-recognition-synthetic --platform afdian --event-id-base64 <original-id> --expected-raw-payload-sha256 <exact-lowercase-sha256> --expected-recovery-revision <inspected-revision> --reconciliation-request-id <canonical-UUID> --writer-epoch 1

Use the common explicit synthetic-local endpoint/table/namespace options. This
operation addresses an older mapped update publishing before a newer mapped
update: the newer original remains RECEIVED and PUBLICATION_CONFLICT-quarantined,
with its immutable raw bytes, declaration and both journals unchanged.

A new request requires that exact ordinary parent's raw digest, declaration and
quarantine revision/epoch. It captures an epoch-checked detached current baseline
before fresh provider verification of the original hint. Verified supporter
identity must equal the parent's identity, and the same history guards apply.
The proposal fixes a new expected version; it never rebases the parent.

One six-action transaction admits an absent observation while fencing the exact
parent declaration/plan, all three quarantine rows and the active writer epoch.
Its encoded items/conditions/keys have a separate conservative 524288-byte cap.
It does not add a table, queue, scheduler or catalog writer. The event ID is
`afdian-reconciliation:<UUID>`; this is not a reserved provider trade-ID prefix,
so an ordinary callback occupying that key conflicts rather than being adopted.

Canonical request bytes are the observation's private raw payload. A private
`_afdianReconciliation` mapping marker binds that request to the derived key and
original hint; only the marker selects this decoder, never an arbitrary callback
`kind`. Inspection exposes `reconciliation` and the existing `source`, while the
public wall remains unchanged in shape. Legacy ordinary payload bytes stay opaque.

After attempted intake, only exact typed observation readback acknowledges the
durable winning declaration. Missing/failed readback is UNCONFIRMED, not rollback.
The existing R1 then recovers that observation. Exact request replay uses the
persisted winner without a fresh baseline, provider credentials or provider I/O.
Changed same-UUID declarations conflict. The result contains an actual
`observation` receipt/R1 state, `thisInvocationIntakeAttempted` and
`absenceProvesRollback:false`; exit0 alone is not proof of APPLIED publication.
An initially observed APPLIED original instead returns ORIGINAL_ALREADY_APPLIED,
its actual `originalReceipt`, observation null, and intakeAttempted false. It does
not assert that another invocation could not have admitted an observation.

Provider failure before intake acknowledges no new observation in this invocation;
retain the SAME UUID to retry while the original quarantine remains durable.
No durable pre-provider observation-attempt budget or automatic reconciliation
schedule is established here. A future bounded job must reuse a stable identity
per parent revision or stop for intervention, not mint unlimited UUIDs.

## Remaining acceptance

Local canonical-order mapping supports sequential same-supporter renewal and
retains conflicts rather than overwriting newer publication. If an older mapped
observation publishes first, the explicit local operation can admit a fresh
provider-verified observation; its original declaration cannot be rebased. This
single sequence is not proof of full provider/scheduler convergence. Equal-time/cross-page provider consistency,
corrected historical first-payment data and reconciliation ownership remain gates.
Exhaustive fault/page-boundary cases, real provider/WAF, deployed bounded reconciliation, authenticated
handover/restore and Android-wall acceptance are separate gates. The user's
strict no-paid-services constraint overrides earlier HK$50 allowances; no paid
provider, cloud testing or deployment is authorized by this rehearsal. Final owner
review remains required. No issue closure follows from this local implementation.
