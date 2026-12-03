# Baseline-scoped local clear increment (#318)

AWS authentication remains deferred. This increment extends the synthetic local
restriction tracer, not owner IAM, cloud durability, paid admission or production
release authorization. It does not complete #318 or authorize paid work.

## Behavior

A `clear-for-baseline` refers to one earlier disable operation, not a model name,
clear-all, or a general state edit. It records its own operation ID, fixed local
actor, time, reason code, proof code, reviewed state SHA-256, and exact baseline
identity (artifact SHA-256, schema SHA-256, source commit). History is append-only;
the original disable and its receipt remain unchanged. Clearing one disable does
not cancel another disable of the same model or a later global disable.

The clear has an effect only when its own independent journal entry and its
referenced disable entry are verified, and the read uses exactly that validated
artifact identity. A missing original receipt keeps that disable restrictive.
Preparing a clear in
state before journal publication must not relax policy. Unknown, raw-fixture,
different or unreadable baselines cannot benefit. Projection still intersects
the baseline: a baseline-disabled model or global switch cannot become enabled.
This deliberately baseline-specific local relaxation is not a permanent clear
or a production clear contract. There is no TTL or automatic reset/migration.

`reconcile` validates supplied artifact pins, checks all current journal entries,
and returns the SHA-256 of the same bounded state bytes that were parsed under
the store lock. Any pending/unknown/malformed journal prevents reconciliation.
A new clear requires that reviewed state SHA and no pending operations, and its
referenced operation must be an earlier confirmed disable. A newer state causes
conflict before mutation. An identical retry compares the immutable stored
request, rather than its own changed state SHA, preserves original time and
receipt, and can finish only its own pending journal; any other pending operation
still prevents the clear. Restrictive disable remains available with an ordinary
pending journal, as before. No transaction across directories is claimed.

## Private formats and CLI

Use explicit typed disable/clear changes, never infer a global disable from a
clear's missing model target. Preserve format-1 global events, format-2 model
events, their exact bytes/receipts, and the format-1 identity marker. State format
3 is selected iff a clear exists; otherwise the existing canonical 1/2 rule
remains. Clear journal entries use format 3. Reject invalid versions, forward,
self, missing or clear-to-clear references, duplicate IDs and malformed pins.
Retain 1,024 events and the actual serialized 1 MiB precommit limit. Unsupported
older binaries fail closed on format 3; no journal rewrite or read-time upgrade.

New commands are `reconcile` and `clear-for-baseline`. Both require the existing
synthetic marker and absolute state/journal directories plus these exact flags:

- `--baseline-artifact` (absolute local file)
- `--baseline-artifact-sha256` (64 lowercase hexadecimal characters)
- `--baseline-schema-sha256` (64 lowercase hexadecimal characters)
- `--baseline-source-commit` (40 or 64 lowercase hexadecimal characters)

Clear additionally requires `--operation-id`, `--reason`, `--proof`,
`--disable-operation-id`, and `--expected-state-sha256`. Operation IDs and
reason/proof codes keep the existing bounded ASCII token rules. Exact option
sets are required, with no actor/time/enabling/quota/general edit flags.

Reconcile returns `RECONCILED_LOCAL`, the existing effective status fields,
`stateSha256`, and `baseline` with keys `artifactSha256`, `schemaSha256`,
`sourceCommit`. Clear uses the existing confirmed/unconfirmed operation envelope
and receipt, with `action: CLEAR_FOR_BASELINE`, `disableOperationId`, and
`baseline`, but no unconditional `restricted` or paid-permission claim.
Existing disable/status output stays unchanged. Exit codes remain 0 confirmed,
2 unconfirmed, 3 operation/precondition conflict, 4 unavailable, 64 invalid input.
All responses retain synthetic/no-cloud/no-paid scope markers and omit local
paths, model identities, proof/reason contents and raw state from diagnostics.

## Baseline trust and composition

The existing artifact reader validates exact bytes, supplied pins, strict
envelope/configuration shape, canonical Base64 and UTF-8. The clear CLI also
requires the expected source commit to match the envelope. Carry the private
identity through selection/restriction copies; expose no new public DTO field.
Only artifact selections have identity; raw/classpath fixtures have none.

The JVM reader does not inspect Git objects, authenticate a release, or enforce
a production allowlist. The packaged rehearsal must separately invoke the
existing OpenAPI offline artifact builder/verifier against real pinned Git and
schema objects. Supplied local pins and synthetic actors are not trusted owner
authorization. No active-pointer/cloud CAS or protected cloud retention is
claimed; an A reader cannot benefit from a clear for B.

## Verification seams

Continue the established real operator-process and loopback HTTP seams without
another approval pause, as authorized by the standing goal. Use vertical
behavioral RED/GREEN slices, not compiler failures as RED evidence. Exercise
stale reconciliation, exact retry/conflict, pending-clear inertness, independent
disable composition, malformed/old storage, baseline mismatch/unreadability,
and baseline-disabled policy. Preserve old receipt and storage bytes. Use an
injected failing journal writer for deterministic failure and a real CLI retry;
do not repeat OS ACL mutation probes.

Finish with fresh all-module offline JVM checks and a frozen actual Lambda ZIP
CLI/HTTP rehearsal. Retain raw commands, exits, fresh JUnit, source/input hashes,
actual output, independent reviews and a redacted hash-bound evidence packet.
Unchanged app/contract/SDK evidence is reused by exact binding, not rerun or
described as new. Keep PRs draft and issues open for final owner review and the
remaining real-cloud/release acceptance gates.
