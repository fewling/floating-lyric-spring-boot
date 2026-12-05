# Synthetic local configuration publication and activation

This opt-in rehearsal changes a running configuration API without replacing its
Spring binary. It is not an independently permissioned production release path,
S3 implementation, AWS deployment, paid-work authorization or cost approval.
The existing supporter catalog table is a **local-only** carrier with a disjoint
configuration namespace; it does not select a production table design.

## Reader composition

Use the exact `local-supporter-store` profile and its existing explicit supporter
settings. Configuration additionally requires all five nonblank settings:

- `local.runtime-config-store.endpoint`: literal IPv4 HTTP loopback, on the same
  port as the selected supporter store.
- `local.runtime-config-store.table`: the explicit existing table selected by
  `local.supporters-store.catalog-table`; a different table fails unavailable.
- `local.runtime-config-store.namespace`: separate synthetic `#config#v1` namespace.
- `local.runtime-config-store.artifact-directory`: absolute canonical directory.
- `local.runtime-config-store.schema-sha256`: externally pinned schema digest.

No options preserve the previous configuration503 behavior. Partial, conflicting
or invalid settings fail unavailable; they never select the fixture profile.
Every read strongly fetches the exact active key, validates its typed fields,
then rereads bounded digest-named artifact bytes and checks digest, provenance
and runtime compatibility. Missing/corrupt state or unavailable storage produces
503 without success validators. Successful200/304 policy bytes, ETags and refresh
metadata retain the existing public contract; private activation metadata is not
part of that response.

Optional existing `local.ai-restriction-state-directory` and
`local.ai-restriction-journal-directory` settings apply the independent restriction
store to every selected baseline. Publication, activation and rollback never
initialize, clear or reset that store.

## Explicit operator inputs

The operator is `scripts/release-local-runtime-config.py`. Invoke it using the
exact Python executable selected and digest-pinned in the input document:

```powershell
& $selectedPython -I -X utf8 scripts/release-local-runtime-config.py release-synthetic --synthetic-local-only --inputs-file $absoluteInputsFile --declaration-file $absoluteDeclarationFile --evidence-directory $newAbsoluteEvidenceDirectory
```

These variables are caller-supplied paths, not environment defaults. The evidence
directory must not exist. Every selected file/repository/executable has an explicit
canonical absolute path; symlinks/junctions and ambient endpoint/profile/credential
discovery are not accepted as authority. The wrapper requires Windows owned Job
support. It uses the existing locked offline formal tool, not an installed module
chosen from an ambient import path.

The version1 **operator input document** has exactly these fields:

- `formatVersion` (integer1).
- `python`, `uv`, `git`, `java`: each exactly `{path, sha256}`.
- `toolRepo`, `toolCommit`, `schemaRepo`, `configRepo`.
- `classpathFile`, `classpathSha256`: explicit UTF-8 packaged/resolved JVM
  classpath bytes and their digest, not a rediscovered classpath cache.

The version1 **declaration** has exactly these fields:

- `formatVersion`, `endpoint`, `table`, `namespace`, `operationId`.
- `expectedGeneration`, `artifactDirectory`, `artifactSha256`, `schemaSha256`.
- `sourceCommit`, `sourcePath`, `schemaCommit`.

Identifiers and digests are literal bounded values. Generation is a canonical
nonnegative signed-Long JSON integer, not a string/boolean/fraction; its successor
must also fit. Zero means the pointer must be absent. Source/schema/tool revisions
are exact Git object IDs; `sourcePath` selects a Git blob, never a mutable worktree
file. Unknown or duplicate fields/options are rejected.

The tagged tests use a different outer test manifest: exactly `formatVersion`,
`wrapper` (`{path,sha256}`) and `operatorInputs`. That nested document omits the
two classpath fields; the test writes and binds its actual classpath. Do not pass
the test manifest unchanged to the operator.

## Complete immutable publication

An existing digest-named artifact must already have exact valid bytes; the
operator never overwrites or repairs it. If the exact target is absent, it builds
from the pinned Git configuration/schema in a new private subdirectory of the
declared artifact directory, independently verifies that candidate, checks the
external identities and unchanged twelve non-artifact inputs, then flushes the
complete file and publishes its final name with an exclusive same-volume hard
link. There is no truncating, replacement or cross-filesystem-copy fallback.
A collision is usable only if the existing target has the same complete bytes.

The separate publication receipt records the mutation boundary. `PUBLISHED`
requires validated target bytes and stable input readback; uncertainty after a
link attempt is `PUBLICATION_UNCONFIRMED`, not a claim that no file appeared.
Private candidate files and receipts are retained. An orphan complete artifact
does not mean that an activation succeeded.

After publication (or for an existing artifact), the normal thirteen-file
snapshot and actual formal build/independent verify run before the sole JVM
activation attempt. The latter independently validates declaration and artifact
bytes again. No `verified: true` field or saved receipt replaces those checks.
The thirteen-file snapshot is pre-activation, not a claim that a new artifact
existed before publication; separate publication snapshots retain that chronology.

## Atomic activation, rollback and uncertainty

One conditional DynamoDB transaction writes the exact active pointer and an
immutable `activation#<operationId>` history together. The active key is `active`
under the declared namespace. The pointer has nine allowlisted fields: `pk`,
`sk`, `kind`, `generation`, `operationId`, `artifactSha256`, `schemaSha256`,
`sourceCommit`, `schemaCommit`. History changes `sk`/`kind` and adds
`expectedGeneration`. This is a private local protocol, not a public write API.

Each new operation advances the monotonic generation, even when rolling back to
an old artifact. A→B→A is generations1→2→3, not a reset to1. A fresh stale intent
cannot bypass that fence merely because content matches again. Reusing an
operation ID for a different declaration conflicts. An exact historical retry
may report its old recorded generation and the newer observed active generation,
without moving the current pointer or creating another history.

The CLI emits one safe UTF-8 JSON line:

- `0 / CONFIRMED`: exact bounded readback established the result; includes
  `operationId`, historical `generation`, observed `activeGeneration`, `replayed`.
- `2 / UNCONFIRMED`: a write may have occurred but confirmation is unavailable.
- `3 / OPERATION_CONFLICT`: a conflicting declaration or generation.
- `4 / ARTIFACT_REJECTED` or `RELEASE_UNAVAILABLE`: wrapper formal/availability
  failure; the JVM uses `RELEASE_UNAVAILABLE` for its unavailable result.
- `64 / INVALID_COMMAND`: invalid inputs, including the existing-file checksum
  mismatch rejected during input admission.

A successful transaction return alone is not confirmation. Lost acknowledgement
or unavailable readback is not rollback; retain evidence and explicitly retry
the **same** declaration only when resolving that operation is intended. The
wrapper makes no automatic second activation. An externally killed wrapper may
emit no valid result at all; missing/truncated evidence is not a no-effect proof.

The adapter performs at most two admission reads, one transaction and two strong
readbacks. Those counts are not an end-to-end latency guarantee. The wrapper keeps
its180-second workflow stage-admission budget, normal30/30/25-second
formal/verify/JVM caps and at-most30-second publication preparation stages.
These do not establish a hard wall-clock bound on filesystem work or cleanup.
Owned child cleanup may force
an unknown activation outcome; caps are not permission to label it rejected.

## Verification boundaries

Real tagged tests exercise normal HTTP, strong exact SDK readback, standalone
formal release processes, both CAS branches, stale ABA/ID reuse, real committed
ACK loss plus failed reconciliation, exact replay, invalid releases, independent
restriction-byte preservation and ordinary persisted database restart.

Use the existing separate `:services:core:localSupportersStoreTest` task with
explicit `-PlocalDynamoDistribution`, `-PlocalDynamoArtifacts` and
`-PlocalConfigReleaseInputs`. Missing requested prerequisites fail rather than
skip. Ordinary all-module `check` and core `bootJar`/`lambdaZip` are separate
tiers. Running Android refresh/offline behavior, cloud permissions/durability,
provider/authentication, cost and final owner review require their own evidence;
none follows from a local tagged test pass.
