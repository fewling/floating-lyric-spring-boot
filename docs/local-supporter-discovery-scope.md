# Raw supporter discovery — reversible synthetic-local R2 draft

## Authority and boundary

This accepted local draft starts from `b906948c44851c2f769bef5cfa064bc50737878b` in the separate supporter-discovery worktree. It implements the next frontier declared by [R1](local-supporter-recovery-scope.md): find raw RECEIVED events even when recovery metadata does not exist. The frozen R1 worktree remains untouched.

[Parent #299](https://github.com/fewling/flutter-floating-lyric/issues/299) DAT-006/OPS-003 and [#335](https://github.com/fewling/flutter-floating-lyric/issues/335) govern the shared inbox/projection boundary. [#337](https://github.com/fewling/flutter-floating-lyric/issues/337) and [#338](https://github.com/fewling/flutter-floating-lyric/issues/338) retain provider ingress/verification/reconciliation ownership. This is not another provider table, queue or projection authority. Numeric limits below are reversible private prototype assumptions, not production adoption/SLOs. Authentication stays deferred and cost remains **NO_GO**.

The contract below records the original RECEIVED-only slice. The current Afdian-only
UNVERIFIED extension is documented in [local durable verification](local-afdian-verification.md)
and the [current operator guide](local-supporter-discovery.md); the Ko-fi query remains unchanged.

## One-page read-only contract

`discover-pending` uses existing explicit `--synthetic-local-only`, endpoint and settings common options; requires `--platform afdian|kofi` and `--max-evaluated-items` (canonical integer1..10); accepts optional `--cursor`. No epoch, index, page-loop, write, automatic recover, public HTTP/OpenAPI/generated SDK DTO, dependency or new table is introduced.

Each successful invocation makes exactly **one** strongly consistent inbox-table Query: partition equals configured namespace, sort prefix `event#<platform>#`, ascending, Limit equals the requested evaluated bound. Filter only `receiptState=RECEIVED`; project exactly pk/sk/kind/platform/eventId/rawPayloadSha256/receiptState. Do not list retry heads or fully read/validate receipts. R1 must reread the original receipt before any explicitly later effect.

`Limit` and `ScannedCount` concern evaluated items, not matches; filtered pages can be empty with continuation. Query's1MB ceiling precedes filtering/projection; neither reduces capacity consumption. These are separate from local encoded-byte budgets. [Query API](https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_Query.html), [capacity](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Query.Other.html).

Output is the existing local scope envelope plus `outcome:PENDING_CANDIDATES_LOCAL`, platform, `candidates:[{platform,eventId,rawPayloadSha256}]`, evaluatedCount=ScannedCount, returnedCount=candidate count, queryCount1, continuation:string|null, endOfPass=(continuation null), receiptsValidated:false, publicationPerformed:false, absenceProvesRollback:false. Counts must agree with the response and requested bound. No raw payload, mapped recognition, amount, credential, path or exception text is emitted. These are structurally checked **candidates**, not authenticated/validated receipts.

## Strict cursor and page admission

The opaque cursor is canonical unpadded Base64URL of strict UTF-8/exact v1 JSON binding version, inbox table, namespace, platform, ASC and the **actual** LastEvaluatedKey. Its native key is exactly two string attributes pk/sk, matching namespace and the canonical original event-key encoding/prefix; no synthesized last-candidate offset. Bound the token at8,192 encoded bytes before decoding. Reject unknown/duplicate/trailing fields, noncanonical encodings/numbers, malformed Unicode, foreign scope and invalid keys before constructing the CLI client. Cursor possession proves no authorization, chronology, snapshot, expiry or genuine traversal history.

Returned projected rows require the exact seven fields, kind `supporter-event-v1`, requested identity, RECEIVED, canonical exact key and lower-case64-hex digest. After SDK deserialization, conservative encoded attribute JSON is capped at16,384 bytes per projected row; the whole emitted UTF-8 page envelope, including cursor/flags, is capped at262,144 bytes. These are **not transport/preallocation or read-capacity byte caps**. Reject an entire malformed/over-budget page; emit no successful continuation and silently drop no known returned candidate.

## Elapsed checks and continuation fairness

Use an operation-relative10,000ms monotonic budget, checked before Query, after it and through bounded decoding/encoding before accepting output. Request API timeout is remaining budget capped at existing5s; attempt timeout is capped at remaining/API timeout and existing4s, with no SDK retries. Exhausted/late results fail unavailable, never successful late acknowledgement. This does not promise precise wall cancellation, enclosing process time or a production SLO. [Pinned timeout limits](https://github.com/aws/aws-sdk-java-v2/blob/2.59.16/core/sdk-core/src/main/java/software/amazon/awssdk/core/client/config/ClientOverrideConfiguration.java#L260-L297).

Query/storage/malformed-page/byte/time failures are read-only `SUPPORTER_STORE_UNAVAILABLE` (exit4), not write-UNCONFIRMED. Invalid command/cursor is exit64 before client construction. Failure leaves the caller's prior cursor unchanged, without rollback claims.

Resume actual continuation even on empty filtered pages; a nonempty key is not proof of another match. For a finite stable fixture, resumptions must progress and reach null, potentially via a final empty page. Maintain separate per-platform cursors with explicit caller round-robin and wrap after end-of-pass to catch behind-cursor inserts. No timestamp exists here; UTF-8 sort-key order is not event chronology. Strong consistency is not an atomic multi-item/paginated snapshot. Unrestricted ongoing ingestion gives no bounded detection age. [Pagination](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Query.Pagination.html), [isolation](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis.html#transaction-isolation).

## Evidence sequence and open gates

Root first stages a string-CLI tracer against a real owned fixture: initialize; receive two events whose encoded keys order APPLIED before untouched raw RECEIVED; manually publish only the first. Limit1 must produce an empty filtered first page with continuation, then the candidate and eventual finite-pass end, with no modifications and unchanged public body/ETag. Only genuine unsupported-command behavior after prerequisites qualifies as RED; implement afterward. An explicitly separate later recover may prove the returned key usable.

Follow with actual cursor/bounds/time/malformed/fairness/privacy evidence and independent frozen-source review. Separately review narrower inbox-only writer Query CFN plus exact validator/rejection tests; public reader unchanged, no Scan/index/wildcard grant. IAM LeadingKeys does not enforce sort prefixes or Limit. [Query IAM](https://docs.aws.amazon.com/service-authorization/latest/reference/list_dynamodb.html#amazondynamodb-Query).

No actual IAM/deployment, production queue/discovery schedule, delivered alert, provider/authentication, writer handover, native Android, cloud durability/cost, rollout or owner gate is passed by this scope. Local tests cannot certify cloud semantics/billing. No issue closure or full R2 completion is implied.
