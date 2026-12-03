# Synthetic model-specific restriction (#318 increment)

The [baseline-scoped clear extension](local-baseline-clear.md) supersedes the
clear/reconciliation exclusions below only for the synthetic local path.
Production authorization, durability and paid-work gates remain unmet.

This extends the [local global-disable tracer](local-ai-restriction.md), not its
production authorization. AWS authentication is deferred. No owner-IAM signing,
clear, quota editing, cloud journal, paid dispatch or native UI is implemented.
The [scope](local-model-restriction-scope.md) governs this reversible local increment.

## Independently disable one exact target

The separate JVM CLI accepts an additional command after the existing explicit
fresh-storage initialization:

```text
java -cp <extracted>/lib/* com.floating.lyrics.core.restriction.LocalAiRestrictionCli disable-model --synthetic-local-only --state-directory <state-dir> --journal-directory <journal-dir> --operation-id synthetic-model-disable-001 --reason synthetic-incident --provider cloud_function --family gemini --model-id synthetic-shared
```

Use JDK 25 and absolute directories as in the global tracer. This command does
not start Spring, read a baseline, or require normal configuration delivery.
The identity is the exact triple of provider route, family and ID—not display
name, display group, ID alone, or an ambiguous concatenated key. Repeated copies
of the triple in different groups are all restricted. Colliding IDs with another
provider/family or different case remain untouched. No normalization or trimming
is applied. A currently absent target remains recorded for later reappearance.

Providers are `ai_logic` and `cloud_function`; families are `gpt`, `gemini` and
`deepseek`. IDs must be nonempty, well-formed Unicode without ISO control
characters, within 512 UTF-16 code units and 1,024 UTF-8 bytes. Spaces and other
punctuation are literal identity characters, not wildcards or commands. These
are bounded local-operator constraints, **not public catalog-schema changes**.
Unrelated public catalog IDs outside those bounds must still render normally;
the reader does not construct operator targets from every baseline entry.
Only synthetic identifiers belong here; this validation is not DLP or proof of
production alias/model-identity semantics.

### Unicode transport on the observed Windows launcher

The actual JDK probe found native Cp1252 argument loss: CJK code points became
question marks in argv and persisted UTF-8 state, not merely console rendering.
`file.encoding`/`native.encoding` overrides and a UTF-8 argument file did not
establish exact transport. Do not pass non-ASCII IDs literally on that launcher.

Use `--model-id-base64 <canonical-padded-Base64-of-exact-UTF8-ID>` instead of
`--model-id`. The options are mutually exclusive. Decoding reports invalid UTF-8,
applies the same target bounds, and rejects malformed/noncanonical Base64 before
touching storage. It does not trim, normalize, replace characters, or repair the
literal transport. The decoded value—not its encoded spelling—is the audited
target and idempotency identity. ASCII literals and exact punctuation/space
semantics remain supported. Base64 is encoding, not encryption or DLP.

## Status, retry and effective projection

Status adds `globalAiRestricted` and `modelRestrictionCount` (distinct target
triples). The existing `restricted` value means any restriction, not necessarily
a global restriction and never paid-work permission. Confirmed/pending operation
counts include both actions. CLI JSON does not echo target IDs, reason codes,
paths or internal errors; the private audit retains the target and reason.

Global and model operations share an operation-ID namespace. The same action,
target and reason retry retains its audit time and exact journal receipt. Reusing
an ID for a different reason, target or global/model action conflicts without
mutating history. A write that cannot publish/read back the independent event
remains unconfirmed; pending model targets still restrict. The staged, verified,
exclusive hard-link publication and fail-closed crash-leftover behavior remain.
An append must fit the same state-byte limit used by readers before replacing
the snapshot; rejecting a full local store does not erase existing restrictions.

The local-fixture HTTP reader intersects validated policy with both types:

- Global restrictions force translation and optional choreography off.
- Model restrictions only force `isEnabled: false` on all exact matching
  translators. They do not change global/choreography/provider switches, other
  models, catalog order, optional fields, revision, polling metadata or baseline
  bytes. Baseline-disabled values never become enabled.
- ETags hash the exact effective response. Missing/corrupt policy or restriction
  storage still returns safe 503 before cached/wildcard conditional success.

## Private format compatibility

An existing format-1 state is read without migration or writes. Original global
events and their format-1 independent journal bytes stay unchanged. A first model
event atomically changes state to format 2. Global audit events still use their
original shape; model audit events use `DISABLE_MODEL` and a required exact
`target: {provider, family, id}`. Model journal envelopes are format 2; global
journal envelopes stay format 1 even in a mixed state. The retained format-1
journal marker identifies the store, not the current permission/schema version.

State version and event shape must agree; unsupported/unknown fields, versions,
targets and stale snapshots cannot become unrestricted. Old global-only binaries
reject new state rather than ignore model restrictions. This is fail-closed
compatibility, **not old-binary availability or disaster recovery**. A coherent
rollback of both stores or loss/restore of an unconfirmed event remains outside
this local tracer's detection. No clear, TTL, routine reset or automatic replay
is added.

## Verification and boundaries

Generated compatibility resources under `src/test/resources/restriction/v1/`
come from the actual old compiled `1096420` CLI, not a newly invented legacy
format. Tests copy them before writing and compare immutable records/receipts.
The [packaged model rehearsal](../tools/model_restriction_rehearsal/README.md)
uses the actual new ZIP; an optional explicit old ZIP proves its real binary can
read format 1 and rejects mixed format 2 without mutation.

The API request-time guard already compares the triple, but the Flutter selector
and preference reconciliation still match ID alone. This increment changes no
Flutter flow and establishes no selector/Firebase-compatibility collision safety
or physical Android acceptance. IAM, production model/alias identity, protected
versioned cloud journal/access/retention, baseline-bound clear/reconciliation,
restore/replay, reservation/dispatch, provider/invoice/native acceptance,
GATE-COST GO and final owner review remain unmet. Neither #299 nor #318 is closed.
