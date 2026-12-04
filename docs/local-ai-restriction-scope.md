# Independent local AI-disable tracer (#318)

This records the original global-only increment. The later
[model-specific increment](local-model-restriction-scope.md) extends the local
command/projection and supersedes the model-only exclusions below; it does not
waive any production, cloud, clear or paid-admission gate.

## Approved parent scope and this increment

Issue #318 requires separately permissioned owner-IAM disable/clear controls,
independent durable journal receipts, reconciliation, and effective policy. AWS
authentication is deferred. This increment implements and exercises only a
**synthetic, local, global-AI-disable tracer**. It is not #318 completion.

The operator invokes a separate JVM command without starting Spring or reading
normal configuration. The command can initialize fresh synthetic storage, disable
AI, and read restriction status. It cannot clear, enable, change quotas, edit
general configuration, or select a caller-supplied trusted identity/time.

The explicitly opted-in `local-fixture` configuration reader intersects the
validated baseline with this restriction. No operator HTTP endpoint or default
production composition is added. Existing public DTOs and policy-only ETags are
preserved; operation identity, actor, reason, receipt and local paths stay out of
public JSON. An unrestricted local status is not permission to spend.

Global disable covers both the translation switch and the optional choreography
generation/rendering switch. It does not rewrite the stored baseline or invent
per-model identities; other feature, provider and model data remain unchanged.

## Verification seams

- Invoke the actual CLI in a separate process, observe its structured result,
  and retry after journal failure. This checks process independence and retained
  operation identity, not IAM authorization or cloud durability.
- Read the real loopback `GET /v1/config` endpoint using a baseline-enabled
  synthetic fixture. Check effective disable, validators, corruption failure,
  baseline outage/recovery, restart and baseline rollback.
- Execute from the extracted Lambda ZIP as a packaging check. This does not
  deploy Lambda, invoke providers, create AWS resources, or authorize paid work.

## Storage invariants

State and its audit events are one atomic local-file replacement. The restrictive
state is committed before the independent journal write; completion is confirmed
only after reading back the exact immutable journal event. Journal failure must
leave the restriction in place and return an explicitly unconfirmed outcome.
Retry of the same operation/reason preserves the original audit event. Reusing
an operation ID for a different request conflicts without changing state.

There is no TTL, read-time initialization, clear, reset, or fallback-to-enabled
path. Initialization is an explicit fresh-storage-only synthetic action. Missing,
corrupt, mismatched, or incomplete storage cannot establish an unrestricted
effective policy. Independent journal entries must not be ignored when reading
an older state snapshot. Local locking and atomic replacement are not an S3/
DynamoDB transaction or a power-loss, backup, ACL or retention guarantee.

## Retained acceptance gates

Signed owner-IAM authentication/authorization; ordinary-role denial; per-model
restriction identity; explicit baseline-bound clear and reconciliation; private
versioned cloud journal, one-year audit retention and access controls; disaster
restore/replay; transactional reservation/dispatch claim; real deployment,
provider/native/invoice acceptance; GATE-COST GO and final owner review remain
unmet. No merge, issue closure or billed/production execution is authorized by
this local tracer's result.
