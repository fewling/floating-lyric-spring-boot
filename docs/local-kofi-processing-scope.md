# Synthetic local Ko-fi bounded processing (R4 draft)

## Authority and first slice

This reversible local increment continues Spring
`b02a699cc0f5fdd45cca4071856a5a1a0f80daa8` in the isolated
`feat/aws-migration-299-kofi-processing` worktree. Parent #337.5–7 and the retained
R3 acceptance-gap report identify the missing behavior: accepted ingress is not
yet connected to discovered, bounded recovery. Root confirmed the seams below.
Root retained the actual first behavioral RED: real form200, original RECEIVED
digest and unchanged empty public catalog, followed by actual CLI64 for the
previously absent command. `first-red-readback-01.json` binds that observation
and ordinary owned cleanup (SHA-256
`8a8da7cea7beba37846538356ab7bf4dd0ce4df9ce460b3af2021989908c829a`).
The minimal consumer/command is now staged; root's GREEN execution is pending.

The first vertical is actual dummy-authenticated form HTTP → original durable
receipt/public-empty → one fresh bounded CLI invocation without an event key →
the unchanged public `GET /v1/supporters` contains exactly one safe Ko-fi row.
The test uses the existing source-owned `LocalDynamoFixture`, real shared tables,
actual Spring HTTP and a separate JVM running the current real CLI. No mocked
SDK response, manually keyed recovery, direct publish or raw item edit performs
the tested effect. Root alone records RED/GREEN and all runtime/package verification.

## Private draft invocation

```text
process-kofi-pending --synthetic-local-only
  --endpoint http://127.0.0.1:<owned-port>
  --inbox-table <existing-shared-inbox>
  --catalog-table <existing-shared-catalog>
  --namespace synthetic-kofi-processing-337#supporters#v1
  --writer-epoch 1 --max-evaluated-items <1..10> [--cursor <exact-R2-token>]
```

This is a Ko-fi-only synthetic operator command, not a public API, provider
callback, permission grant or production worker trigger. Existing common guards
and pre-client argument validation remain; no event-key/platform override or
implicit epoch/table/namespace is admitted. The first test uses limit1 and no
cursor. Its fixture owns the fresh dataset and namespace; ownership does not
authenticate arbitrary manually seeded rows or prove future production triggers.

## Staged composition and invariants

- Use the existing R2 strongly consistent one-page discovery. At most one Query,
  at most10 evaluated raw events and the actual scoped LastEvaluatedKey token;
  an empty filtered page may still have a continuation. No hidden paginator,
  scan, cursor fabrication/repair, recursive processing or receipt-authentication
  claim follows from candidate projection.
- Read the original full receipt through the existing shared store and require
  exact candidate key/digest equality before any R1 invocation, including an
  APPLIED race. Retain existing stored-shape/payload/mapping validation. Missing,
  malformed or mismatched receipt evidence cannot authorize a write.
- Carry the candidate digest through the optional internal R1
  `expectedRawPayloadSha256` parameter into its first original-receipt read.
  Normal store receive is immutable, but consumer validation followed by an
  unbound coordinator read could otherwise baseline a changed digest. The
  explicit handoff rejects that mismatch before journal read/admission, including
  APPLIED short-circuit. Legacy keyed callers retain the null default and their
  existing semantics; later fault tests must exercise this window separately.
- Invoke existing R1 recovery at most once per validated candidate with the
  explicitly supplied existing writer epoch. Reuse its due-time, run ownership,
  guarded original publication and exact readback; do not reproduce scheduling
  logic or invent receipt/mapping/version/epoch repairs.
- R1 retains 5s then30s backoff, three consumed attempt slots, and the300s RUNNING
  scheduling reservation. Reservation expiry is not cancellation or rollback.
  Not-due BACKOFF and active RUNNING do not gain a slot. Quarantine stays visible;
  no automatic replay/unquarantine, refunded slot or fourth automatic effect.
  Existing explicit replay remains separate and authorized only by its own rules.
- R2's10s budget belongs to read-only discovery and its encoder, not all R1
  effects. Do not reapply an expired discovery clock after effects and call the
  batch rolled back. Bound processing structurally by one page/one R1 invocation
  per candidate and existing bounded SDK/store operations. Safely bound the
  processing result encoding separately without claiming an end-to-end deadline.
- Return safe actual per-candidate APPLIED/PENDING/BACKOFF/RUNNING/QUARANTINED,
  conflict/unconfirmed/unavailable outcomes plus actual continuation. A cursor
  advances evaluated discovery, not a durable processed watermark; partial or
  uncertain work is not completion/absence/rollback proof. No private payload,
  token, mapping, amount/currency, email, message or exception data is emitted.

The private result outcome is `KOFI_PENDING_PROCESSED_LOCAL`, meaning one bounded
invocation, **not** that all results are APPLIED. It returns actual discovery
`evaluatedCount`, `returnedCount`, reported discovery `queryCount`, continuation,
`endOfPass`, `absenceProvesRollback:false` and one safe result per candidate.
Each result names its candidate tuple/digest, observed outcome and whether the
consumer validated the original receipt. A returned R1 result carries its actual
safe receipt/state/attempt count; exceptions leave receipt/recovery null, not
invented zero-attempt metadata. Projection/query counters are not physical SDK
instrumentation or proof of provider authenticity.

Exit0 covers actual APPLIED or observed PENDING/BACKOFF/RUNNING/QUARANTINED
outcomes; it is not a publication-completion assertion. Any per-candidate
UNCONFIRMED selects exit2, otherwise UNAVAILABLE selects4, otherwise CONFLICT
selects3. The full page/result body still reports the actual individual outcomes.
Discovery failure uses the existing unavailable protocol. A separate262,144-byte
processing result cap does not recheck the spent discovery clock after effects;
an unexpected post-effect size failure is unconfirmed, never rollback.

No new table, queue, scheduler/retry framework, dependency, generated DTO edit,
public GET schema, Android behavior, automatic ingress publication or production
callback adoption is part of this increment. Source-generated carrier/public
client ownership remains unchanged.

## Verification gates and open acceptance

The first meaningful RED is retained, and root released only the minimal
implementation. An SDK setup timeout, missing generated class, compile failure
or absent CLI process was not substituted for that RED. Next gate is the exact
unchanged first tracer GREEN, followed by separate meaningful
duplicate/due/restart/fault/quarantine cycles.
Current full R3 tiers and historical failures remain separate; no old result is
relabelled by this work.

Actual packaged processing, normal native Android wall/refresh/offline, external
provider secrets/delivery, deployed/authenticated trigger, alert destination,
writer handover/restore, cloud IAM/durability/cost and final owner acceptance
remain open. `LOCAL_JOURNAL_ONLY` is not delivered DLQ/alert evidence. Nothing
here closes #337/#335/#299, publishes, merges or grants production authority.
