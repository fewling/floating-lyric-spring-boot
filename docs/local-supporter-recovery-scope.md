# Keyed supporter recovery — synthetic local R1 draft

## Authority and boundary

This follow-up starts from `9a2eae3b9e98cfcaaf6c4253564cb66c248a1099`
in a separate `feat/aws-migration-299-supporter-recovery` worktree. Parent
#299 US28–30, DAT-006, AC-010 and OPS-003 require bounded recovery, visibility
and replay. Felix authorized implementation through final owner review. The
existing shared-store checkpoint remains frozen and independently reviewable.

This is a reversible local synthetic draft, not adoption/migration of a real
journal or production schema. AWS authentication stays deferred; cost remains
NO_GO. No new dependency, table, index, Query/Scan/Delete permission, public
HTTP contract, provider verifier, alert destination or cloud invocation is
introduced. Existing `supporter-event-v1` data and publication requests retain
their format and semantics. No original event/digest/mapping/version is repaired.

## First executable tracer

Real separate operator JVMs initialize the owned local store and receive one
synthetic mapped event. An ordinary public HTTP read proves receive did not
publish. New `recover-synthetic` takes the existing exact platform/Base64 event
key and writer epoch, plus the existing explicit local common options. On this
uncontended successful path it returns exit0, `outcome: RECOVERY_LOCAL`, a
`recovery` object with `state: APPLIED` and `attemptCount: 1`, and the current
APPLIED `receipt`. The real public endpoint contains the one exact recognition,
not private event/retry metadata. A fresh-process duplicate returns the same
recovery/receipt without advancing either public version or ETag.

First demonstrate a behavioral RED: current CLI init/receive/receipt/HTTP work,
but the new recovery command is rejected. Compilation, classpath, launcher or
table failures do not count as that RED. Implement only the tracer next, then
add actual failure/restart/backoff/exhaustion/replay seams one at a time.
The happy-path tracer alone does not complete R1.

## Draft recovery behavior to exercise after the tracer

- Each invocation admits at most one durable attempt. The local policy is
  three admitted attempts, with5s then30s backoff after established failures.
  These are declared reversible local policy choices, not owner-selected
  production SLOs. Tests use an injected scheduling Clock; the operator uses UTC.
- A five-minute scheduling reservation permits recovery after an interrupted
  operator. Reservation expiry is not proof of rollback, cancellation or
  trustworthy provider time. A paused earlier worker may still finish its
  identical guarded publication; only the existing business epoch/version and
  durable event receipt fence that effect. Do not claim the reservation is an
  operation deadline. Derive the finite call budget from the implemented path
  and actual bounded SDK calls before accepting its timeout tests.
- Durable admission consumes a slot even when the caller loses acknowledgement
  or dies. Establish the exact claim by consistent readback before publishing.
  A failed claim/outcome readback remains UNCONFIRMED; no refunded allowance,
  invented scheduled retry, alert or replay authorization.
- Before admitting work, reconcile a confirmed original APPLIED receipt. It can
  only promote the scheduler view, never be downgraded by a late failure. A
  future-due/active reservation returns its safe state without publication.
- Transient/unconfirmed publication gets bounded backoff. A known business
  epoch/recognition conflict is inspectable quarantine requiring legitimate
  reconciliation, never a new expected version or timestamp-wins rule. Exhausted
  work cannot admit a fourth automatic attempt. Quarantine is scheduling state,
  not evidence that an earlier in-flight effect did not commit.
- `inspect-recovery` reads exact-key bounded metadata: state/revision, run and
  attempt identity/count, safe reason, next due/reservation and confirmed effect.
  The bounded local alert record is inspectable, not delivered email/SQS/monitoring.
  No raw payload, recognition declaration, account identity, path or exception
  text is emitted. A missing receipt never claims rollback.
- `replay-synthetic` requires the original exact key, expected recovery revision
  and a canonical replay-request UUID. It creates a bounded new run with a
  durable audit link, not a new donation event. Duplicate identical requests
  return the same replay acknowledgement; conflicting declarations reject.
  Replay cannot change the original mapping/version/epoch authority. Already
  APPLIED work remains APPLIED without another publication.
- Low-level `publish-synthetic` remains an explicitly manual local probe, not
  an automated recovery entry or authenticated admin route. All automatic R1
  admission uses the coordinator. A manual publication may still establish an
  APPLIED receipt while recovery is quarantined, which later reconciliation must
  honor. No global production retry/administration bound is claimed.

## Storage and concurrency constraints

Use an SDK-free recovery port/coordinator and a Dynamo adapter. Separate small,
strictly decoded metadata items live in the existing private inbox namespace;
the raw event item is unchanged. Recovery-head keys replace `event#` with the
same-width `retry#` prefix rather than appending a suffix to an already maximum
length accepted key. UUID-addressed run/attempt/replay records bind back to the
exact tuple and immutable raw digest. Declare every kind/version/field allowlist
before use; bound encoded items and every transaction. Follow only known bounded
references, never Query/Scan or an unbounded audit array.

Admission and completion are conditional, revision/attempt-fenced transactions.
Competing or late workers cannot overwrite newer scheduling/audit state. Unknown
outcomes use exact readback, not optimistic success. Metadata history is retained;
no TTL, truncation, deletion, arbitrary file adoption or real-data rewrite.

**Do not add changing attempt/lease/audit fields to the publication transaction.**
Same-head uncertain publication reconstructs exactly the existing durable token
and modeled request payload, even after recovery metadata changes. Scheduling
bookkeeping is separate and reconciles from the original event receipt. Any
future publication fence needs a separately designed stable plan/retirement
protocol, not casual token reuse with a different transaction.

## Required follow-up evidence

After the first RED/GREEN: real ordinary restart preserves admission/backoff;
not-due sends no publication; three admitted failures quarantine visibly; exact
replay recovers once; committed/discarded acknowledgements reconcile without a
duplicate effect; withheld same-head publication retains exact request/token;
claim/replay races and stale completions preserve CAS; longest accepted keys,
encoded bounds, malformed metadata, Unicode, privacy and original v1 journals
stay correct. Root owns every runtime/Gradle lease. Run affected/full checks and
independent source/evidence review against frozen inputs before publication.

Pending discovery is a separate R2: it must find raw RECEIVED rows even before
metadata exists, bound evaluated pages/items/bytes/time and continuation fairness,
and separately review any narrow inbox-only Query permission. R1 does not imply
that work exists. Provider authenticity/chronology/history, authenticated replay,
delivered DLQ/alerts, epoch handover, Android/release/device, AWS/IAM/durability,
cost acceptance, rollout/post-window gates and final owner review remain open.
