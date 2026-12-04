# Synthetic local baseline-scoped clear

This extends the [model-only tracer](local-model-restriction.md), under the
[local scope](local-baseline-clear-scope.md). AWS authentication is deferred.
It does not implement owner-IAM authorization, protected cloud storage, paid
admission or production release approval. #318 remains open.

## Reconcile before clearing

Use only synthetic state and identifiers. Obtain the exact artifact and schema
digests from the offline artifact builder's independently verified receipt, not
from an unreviewed envelope. The JVM validates supplied pins and shape; it does
not inspect Git objects or authenticate the artifact's origin. The separate
offline verifier checks Git blobs and formal schema, not owner authorization.

Using the same extracted runtime classpath as the existing local disable CLI:

```powershell
$common = @('--synthetic-local-only',
  '--state-directory', 'D:/private/synthetic-state',
  '--journal-directory', 'D:/private/synthetic-journal')
$baseline = @('--baseline-artifact', 'D:/private/verified-artifact.json',
  '--baseline-artifact-sha256', $artifactSha256,
  '--baseline-schema-sha256', $schemaSha256,
  '--baseline-source-commit', $sourceCommit)

java -cp $classpath com.floating.lyrics.core.restriction.LocalAiRestrictionCli `
  reconcile @common @baseline
```

Reconciliation reads bounded state bytes once under the lock and checks the
independent journal. It returns `RECONCILED_LOCAL`, exact `stateSha256`, baseline
identity and contextual restriction counts. Missing/pending/unknown/corrupt
journal entries prevent reconciliation. It does not write a release or clear
anything. Keep the returned watermark for the next explicit operation.

```powershell
java -cp $classpath com.floating.lyrics.core.restriction.LocalAiRestrictionCli `
  clear-for-baseline @common @baseline `
  --operation-id synthetic-clear-001 --reason synthetic-reviewed `
  --proof synthetic-offline-git-verified `
  --disable-operation-id synthetic-disable-001 `
  --expected-state-sha256 $reviewedStateSha256
```

`--disable-operation-id` identifies one earlier confirmed disable operation,
not an arbitrary model ID. The reason and proof are bounded ASCII codes, not
free-form private evidence or authorization credentials. They are recorded with
the fixed synthetic actor and original operation time in private audit state.
Caller-supplied proof is a recorded claim, not independently authenticated proof.
Local diagnostics do not echo proof, reason, model identity or paths.

## Confirmation and replay

A new clear requires the exact reviewed watermark and no pending entries. Its
state preparation is recorded before independent journal publication, but that
preparation **cannot relax policy**. Only a verified clear receipt, a verified
original disable receipt and an exactly matching baseline can suppress that one
disable. A missing original receipt keeps the restriction active. Unsupported
storage or an unreadable baseline fails closed.

An identical retry preserves the original event time, history and receipt and
may complete its own pending journal. Changed action/reason/proof/target/pins or
watermark under the same operation ID conflicts. Another pending operation
prevents a clear/reconcile. A confirmed later disable remains active; retrying an
older clear cannot remove it. Ordinary disable still commits restriction first
and can report an unconfirmed journal, as before.

Clear acknowledgement is `CONFIRMED_LOCAL` (exit 0) or `UNCONFIRMED` (exit 2),
with `action: CLEAR_FOR_BASELINE`, operation/time, original disable operation,
baseline pins, and a receipt only on confirmation. It intentionally makes no
unconditional `restricted: false` claim. Reconcile again or read actual policy
to observe remaining restrictions. Conflicts exit 3, unavailable state/artifact
exits 4, invalid arguments exit 64. Existing disable/status output is unchanged.

## Baseline boundary and compatibility

Only exact artifact identity can benefit. Raw/classpath fixtures and a different
artifact cannot use the clear; ordinary `status` without context conservatively
reports original disables. A new/rolled-back artifact needs its own explicit
reconciliation/clear. Projection still narrows baseline policy: disabled models,
global switches and provider groups do not become enabled. Catalog metadata,
cadence, baseline bytes and the public API shape remain unchanged.

All old events and receipts remain immutable. Global events keep format 1,
model events format 2, and the identity marker format 1. A store containing a
clear uses state format 3 and clear journal format 3; otherwise canonical state
format 1/2 remains. Unsupported old binaries reject new state rather than ignore
it. Reads do not migrate, erase, repair or rewrite history. There is no TTL.

This tracer does not establish an atomic live Git-pointer CAS, coherent
two-store disaster restore, production baseline allowlist or reservation/
dispatch enforcement. It never grants paid permission. The pending local clear
protocol is not a DynamoDB/S3 transaction or cloud durability guarantee.

See [packaged rehearsal](../tools/baseline_clear_rehearsal/README.md) for the
credential-independent execution path and its exact evidence limits. PRs remain
draft for final owner review; real cloud and release acceptance remain unmet.
