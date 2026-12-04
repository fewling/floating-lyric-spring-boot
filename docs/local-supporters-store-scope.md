# Shared supporter store - delegated offline scope (#299/#335)

## Authority and boundaries

Continue from tested Spring `d99ec3c55470732c91ba2dad4446c0536b7926ec` in the
separate `feat/aws-migration-299-supporter-store` worktree. The original updated
master checkout and the published public-read/cache checkpoint remain intact.
Parent ARC-005 already selects DynamoDB on-demand, conditional writes and
transactions. #335 owns the one shared inbox/projection namespace; provider
slices must reuse it. These are reversible draft implementation choices under
Felix's autonomy-through-final-review request, not new owner answers or release
approval. AWS authentication and GATE-COST remain deferred/NO-GO.

The active vertical is:

```text
explicit local synthetic mapped event
  -> durable shared inbox receipt
  -> epoch/version-fenced idempotent projection publication
  -> existing public GET /v1/supporters
  -> unchanged generated client/Hive/production supporter section
```

No provider webhook signature, real payment/account linkage, deployment, live
provider processing, production migration, IAM enforcement, cloud durability or
cost acceptance is inferred. No additional public HTTP route or changed
supporter wire schema is needed. Every introduced store operation must be used
by this path or its real operator/recovery tests; no unused inbox stubs.

## Draft shared storage protocol

- Two shared tables separate private inbox retention/access from the public
  catalog projection. Both providers share each table; there is no per-provider
  catalog authority. A namespace scopes environment/schema explicitly.
- Provider event identity is exact `(platform,eventId)`; recognition identity is
  exact `(platform,providerRecognitionKey)`. Neither is an application UUID,
  account ownership proof or paid-work permission. Encode tuple keys
  unambiguously; do not trim, case-fold, coerce or repair identifiers.
- A received mapped event contains original private payload bytes, their digest,
  one validated platform-owned public recognition change, and an expected
  recognition version. The platform adapter owns authenticity/mapping/chronology;
  the shared store never invents a timestamp-wins rule. Local input is labelled
  synthetic, not evidence of provider verification.
- Durable receive uses conditional uniqueness and exact readback. Exact replay
  returns the original receipt; the same event key with a different payload or
  mapping/version declaration conflicts, never overwrites the original journal.
  Receipt acknowledgement means durable inbox storage, not completed projection.
- Projection publication atomically commits the event effect and its applied
  receipt together, conditioned on current supporter writer epoch, catalog
  version, event state and expected recognition version. Reprocessing an applied
  event cannot apply its effect twice. A stale writer/version must not publish.
- A canonical internal snapshot contains public records plus private store
  versions/tombstones. It does not contain raw event payloads, amounts, payment
  identity or credentials. Store the immutable snapshot in bounded binary chunks
  and a small current-head descriptor; public JSON is reconstructed through the
  same strict allowlist/order/date/integer projection as the existing read.
- Read the small head, then use an actual transactional keyed read of that head
  and its selected immutable chunks. A changed head causes bounded retry; missing,
  corrupt, mismatched or oversized chunks fail unavailable. Check byte count and
  digest before decoding. Do not claim a multi-page Query/Scan is a transaction
  snapshot. The public catalog/page remain capped at1MiB; internal snapshot/chunk
  bounds must fit the real400KiB item/100-action/4MiB transaction limits with
  metadata/action reserve. Test actual encoded boundaries, not entry counts alone.
- Unknown write outcomes are unconfirmed until exact strongly consistent receipt
  readback or a legitimate identical retry establishes success. Absence during
  an in-flight write does not establish rollback. Persist any operation identity
  needed for identical retries; server request-token idempotency is not the
  durable deduplication authority and lasts only10minutes.
- Introduce bounded retry/dead-letter/replay behavior as exercised vertical
  follow-ups, not unused fields. Persist safe reason codes/attempt history and
  preserve original event/digest. No tight retry loop or silent discard/repair.

## Runtime and infrastructure isolation

- Pin candidate AWS Java SDK v2 `2.59.16`; no unrelated dependency upgrades. Keep
  SDK types inside the adapter, use the existing JDK25/Gradle lock conventions,
  and record the actual resolved dependency graph.
- Local mode must require literal IPv4 loopback, static dummy signing inputs,
  fixed region, explicit table/namespace settings, bounded calls, disabled endpoint
  discovery/account-based endpoints/metadata, an empty explicit profile source
  and no telemetry publishers/default credentials chain. Other profiles must not
  silently select local or cloud storage. Ambiguous sources fail closed.
- Actual DynamoDB Local3.3.2 archive/native inputs are checksum-bound. Its CLI
  cannot bind a host. The reviewed test-only launcher pins the JAR/API shape,
  sets the actual Jetty connector host before start and verifies the socket.
  Root additionally verifies OS listener PID/address, retains stdin ownership,
  ordinary stop/PID absence and fresh task-owned persisted datasets. It is not
  an OS outbound sandbox or deployed AWS parity proof.
- A separate Spring-owned workload CloudFormation draft owns shared tables and
  table/namespace-scoped reader/writer permissions with retention, encryption,
  on-demand capacity controls and the established permissions-boundary pattern.
  Do not put databases inside bootstrap or weaken its seven-resource whitelist.
  No current table/account/ARN or cost eligibility is invented.

## Execution sequence and acceptance

1. Complete tool/dependency prerequisites and a source-owned local test harness.
   Compilation/setup failures are not behavioural REDs. Root serializes runtime,
   Gradle and dependency/lock leases; agents own disjoint source files.
2. First real behavioural tracer: persist one synthetic event/receipt, publish
   through the fenced store, read the existing public HTTP endpoint, and compare
   literal recognition/privacy/order fields. Observe RED before implementing it.
3. Add exact replay/conflicting digest, both-provider isolation, interrupted
   receive-before-process, same-key competing versions, stale epoch, unknown
   commit/retry, ordinary restart, malformed/unavailable store and encoded limits
   one seam at a time. Demonstrate coherent reads during publication.
4. Exercise bounded pending/retry/dead-letter inspection and legitimate replay,
   plus provider-owned chronology conflicts. Fault injection must be labelled;
   DynamoDB Local cannot reproduce cloud transaction conflicts/throughput.
5. Run generated-client/Hive/production-section integration against this real
   persisted adapter, keep native/Android acceptance separate, then locked full
   JVM checks, relevant app checks, independent review and source-bound evidence.
6. Publish a compatible draft checkpoint only after exact-head/readback audit.
   Keep all unmet parent/child criteria open until actual final owner review and
   required Android/provider/cloud/cost acceptance. Do not close #335 on a local
   database or a successful test subset.

## Current implementation qualifications

The local adapter now stores the initial publication plan with a transactional
head condition, rather than a standalone inbox update. A pending plan whose
catalog has advanced may be replaced only when the writer epoch still matches
and the recognition's declared expected version is unchanged. Replacement
transactionally checks the current head and exact old received plan. Same-head
uncertainty retains the persisted publication token and payload; plan replacement
does not reuse that token for its different transaction. Competing operations
can return a bounded conflict/unconfirmed result for a later legitimate retry.
This is not an automatic retry worker or a deployed IAM enforcement result.

The tagged tests distinguish ordinary database restart, controlled writer
interleaving, deliberately withheld SDK requests and discarded acknowledgements.
The last two are labelled boundary fault injections, not actual network loss or
cloud transaction timing. A large served catalog and one raw-payload rejection
do not establish every internal snapshot, mapping or transaction-size boundary.

Writer-epoch comparison is not epoch rotation or a reconciled handover. The
current two-state received/applied journal does not yet implement pending
discovery, bounded retry/backoff, dead-letter alerts or authenticated replay.
Those remain explicit work, together with provider authenticity/chronology,
native Android, cloud/cost acceptance and final owner review. No local test result
waives those requirements.
