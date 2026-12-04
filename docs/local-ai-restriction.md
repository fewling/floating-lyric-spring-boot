# Synthetic independent AI-disable control (#318 increment)

**Local rehearsal only.** There is no owner-IAM authentication, cloud journal,
public operator endpoint, paid-admission enforcement or production composition.
The [scope](local-ai-restriction-scope.md) lists the remaining acceptance gates.
These commands must not be used as production controls.

The [model-specific extension](local-model-restriction.md) adds local
`disable-model`, explicit global/model status and private mixed-format support.
The original global format and immutable journal receipts remain supported.

## Invoke independently

After extracting `core-local-lambda.zip`, use its `lib/*` classpath. Every
invocation requires the explicit synthetic opt-in and two absolute directories:

```text
java -cp <extracted>/lib/* com.floating.lyrics.core.restriction.LocalAiRestrictionCli initialize-synthetic --synthetic-local-only --state-directory <new-state-dir> --journal-directory <new-journal-dir>
java -cp <extracted>/lib/* com.floating.lyrics.core.restriction.LocalAiRestrictionCli disable-ai --synthetic-local-only --state-directory <state-dir> --journal-directory <journal-dir> --operation-id synthetic-disable-001 --reason synthetic-incident
java -cp <extracted>/lib/* com.floating.lyrics.core.restriction.LocalAiRestrictionCli status --synthetic-local-only --state-directory <state-dir> --journal-directory <journal-dir>
```

Initialization is a separate, fresh-storage-only action, never part of server
startup or a read. A normal configuration outage does not prevent invoking the
CLI. Only bounded synthetic identifiers/reason codes are accepted; never pass
credentials, private incident text, real identities or production exports.

There is deliberately no clear, enable, quota increase, arbitrary
state edit, caller-supplied trusted actor/time, deployment or AWS command. Rejecting
`clear` does not implement baseline-bound clear/reconciliation.

## Private local contract

The local format is not a promised AWS storage or HTTP contract. No public
OpenAPI DTO changes or client regeneration are needed: the public configuration
shape is unchanged, and no generated DTO is hand-edited.

Every CLI response is one JSON object with explicit scope markers:
`synthetic: true`, `cloudDurabilityProven: false`, `paidWorkAuthorized: false`,
and `authorization: NONE_LOCAL_REHEARSAL`. An unrestricted local status never
authorizes work. CLI JSON responses and public HTTP bodies do not return paths,
reason codes or exceptions. Private local test artifacts retain synthetic command
arguments and paths for reproducibility; the private audit retains its reason
code. Those artifacts are not redacted production audit exports.

Operation IDs are 1–64 ASCII letters/digits/dots/underscores/hyphens, beginning
with a letter or digit; reason codes use the same alphabet and 1–128 characters.
The local format permits at most 1,024 audit events, a 1 MiB state document and
a 4 KiB journal marker. Duplicate keys, trailing JSON, malformed UTF-8, unknown
fields and incompatible format/identity values fail closed. Lock contention is
unavailable, not an unrestricted result.

- Exit `0`: initialization/status or a `CONFIRMED_LOCAL` disable. A confirmed
  disable includes its operation ID, original recorded time and journal receipt.
- Exit `2`, `UNCONFIRMED`: the restrictive state was written but the independent
  journal receipt was not confirmed. Do not infer that the disable failed or retry
  with a new operation identity. Retry the original operation and reason.
- Exit `3`, `OPERATION_CONFLICT`: an existing operation identity was reused with
  a different request; stored history is unchanged.
- Exit `4`, `RESTRICTION_UNAVAILABLE`: storage cannot establish a valid status;
  it must not be interpreted as unrestricted.
- Exit `64`, `INVALID_COMMAND`: invalid, unsupported or non-synthetic invocation;
  no general edit capability is exposed.

For global-only format 1, the atomic `restriction-state.json` snapshot contains a synthetic store identity
and the complete disable audit events. Each event records the operation ID,
`DISABLE_AI` action, fixed synthetic actor, server-generated time and reason code.
The independent journal has its own store marker and immutable event records.
Receipt `sha256` binds the exact journal bytes; `versionId` is a local immutable
content identity, **not an S3 version ID**. There is no transaction across files.

The state/audit snapshot is committed before the journal append. Confirmation
requires reading back the matching immutable event. A retry preserves the original
event/time; journal failure cannot remove the restrictive state. Pending events
remain restrictive. Journal events are written and forced to a uniquely owned
staging file, verified, then published by exclusive hard-link creation before
the staging name is removed. A partial caught write never publishes a partial
final event, and an existing final entry is never replaced. The local filesystem
must support same-directory hard links; failure remains unconfirmed, with no
non-atomic fallback. An unknown staging entry left by a crash fails closed;
this is not automatic crash recovery or power-loss durability.

Unknown/corrupt/mismatched inputs and journal entries missing
from an older snapshot cannot establish an unrestricted policy. There is no TTL
or ordinary reset. Local atomic replacement/locking and file retention are not
cloud durability, protected audit access, backup, or disaster-replay acceptance.
An internally consistent rollback of both local stores, or loss of an
unconfirmed event followed by an older state restore, cannot be detected here.
Disaster restoration therefore remains unsupported; it must not be treated as
an ordinary restart or a reason to permit paid work.

## Observe effective policy

Only the explicit `local-fixture` profile can select the store, using both:

```text
--local.ai-restriction-state-directory=<absolute-state-dir>
--local.ai-restriction-journal-directory=<absolute-journal-dir>
```

Any nonempty supplied property, including whitespace, selects this path. Partial,
invalid or unreadable storage yields safe `503 POLICY_UNAVAILABLE`, even with a
cached validator or `If-None-Match: *`; it never silently falls back. With no store
properties, the existing fixture behavior is unchanged. Other profiles remain
unconfigured/unavailable and cannot select synthetic authority with these options.

For a validated baseline, an active restriction forces
`featureFlag.isAiTranslatorEnabled` false and, if present,
`featureFlag.isLyricChoreographyEnabled` false. Provider/model catalog data, unrelated
configuration, polling metadata and the stored baseline remain unchanged. The
baseline revision is not an effective-policy identity: the ETag binds the exact
effective response bytes and changes even when the baseline revision does not.

An unreadable normal baseline still yields 503; no complete configuration is
invented from a restriction. Independent CLI status remains separately invokable.
When the baseline becomes readable again, the restriction still applies.

## Verify

Run the affected JVM tests and the
[packaged CLI/HTTP rehearsal](../tools/restriction_rehearsal/README.md).
Neither is signed-IAM, protected/versioned AWS journal, baseline-bound clear,
production model/alias identity, transactional reservation/dispatch, paid-provider, physical
Android, invoice or production acceptance. Both #299 and #318 remain open.
