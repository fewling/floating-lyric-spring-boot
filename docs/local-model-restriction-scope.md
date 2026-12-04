# Local model-restriction increment (#318)

Historical scope of the model-only checkpoint. Its clear/reconciliation
exclusions are superseded only for the synthetic local path by
[baseline-scoped clear](local-baseline-clear-scope.md); production exclusions
remain in force.

AWS authentication remains deferred. Extend the existing synthetic local
global-disable tracer with independently invokable **model-only disable** and
effective configuration projection. This increment does not implement IAM,
clear/reconciliation, cloud durability, paid admission or #318 completion.

## Local identity and behavior

Match the exact `(provider, family, id)` tuple already used by the app's API
request-time guard. Do not normalize, trim, case-fold, join ambiguous delimiters,
or use the outer display-group name. Restrict every matching duplicate in all
catalog groups; leave other tuples, global switches, choreography, metadata,
baseline bytes and polling cadence unchanged. An existing global restriction
still narrows both global AI switches. A baseline-disabled model never becomes
enabled. A target absent from one baseline stays recorded and applies if that
exact tuple reappears after a configuration change or rollback.

Decoded CLI model IDs are exact, nonempty, well-formed Unicode strings, bounded to
512 UTF-16 code units and 1,024 UTF-8 bytes, without ISO control characters.
Provider/family retain the existing wire enums. These are local operator bounds,
not new public OpenAPI schema constraints or a guarantee about future catalogs.
Only synthetic identifiers belong in this rehearsal; validation is not DLP.
The observed Windows/JDK native Cp1252 launcher can corrupt literal non-ASCII
arguments before the CLI sees them. Use explicit `--model-id-base64` for canonical
UTF-8 transport, mutually exclusive with literal `--model-id`; never normalize
or silently repair a corrupted identity. Malformed/noncanonical Base64 and invalid
UTF-8 fail before mutation. This is a local CLI transport, not a public DTO.

The new model operation uses the same operation-ID namespace, audit, state lock,
atomic restrictive state, staged/exclusive journal publication, exact receipt
readback and unconfirmed retry semantics as global disable. Reusing an operation
ID with a different action, reason or target conflicts without changing history.
No enabling, quota edit, clear, TTL, normal-config dependency or routine reset is
introduced. Status must distinguish global restriction from model-only targets;
the existing `restricted` field means any restriction, never permission to spend.

## Compatibility

Read existing format-1 global-only stores without rewriting their state or
immutable journal records. Existing global journal bytes and receipt identities
remain identical. A model write atomically selects format 2 for the state and
format 2 for model journal events; global events retain their original format-1
representation. The immutable format-1 journal marker remains a store-identity
record, not a permission/schema-upgrade signal. No silent data reset, automatic
read-time migration or old-receipt relabelling is allowed.

Older global-only binaries must fail closed on the new state rather than ignore
model restrictions. This is a private synthetic local format, not a cloud/public
protocol or backward-availability guarantee. Coherent restoration of both stores,
crash replay, protected audit retention and baseline-bound clear remain unmet.

## Verification seams

- Real CLI processes: model-only disable/status, stable retry, cross-action and
  cross-target conflicts, strict rejection, partial journal failure/recovery,
  concurrent mixed global/model writers, and generated legacy-format fixtures.
- Real loopback HTTP: exact tuple/duplicate matching, colliding IDs in other
  providers/families, absent/reappearing targets, baseline-disabled preservation,
  global coexistence, conditional ETags, outage/corruption/recovery and restart.
- Actual extracted ZIP: old format-1 fixtures and mixed model/global operations,
  immutable receipt bytes, full effective-policy comparisons and process cleanup.

The app selector and preference reconciliation still contain ID-only matching;
this increment changes no Flutter flow and does not establish collision-safe
selector/Firebase-compatibility behavior or physical Android acceptance. The API
guard's tuple match is a client availability check, not backend paid admission.
