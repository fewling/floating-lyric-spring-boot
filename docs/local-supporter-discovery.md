# Synthetic local pending-supporter discovery (R2 draft)

`discover-pending` lists mapped RECEIVED event **candidates**, including events without recovery metadata. Afdian additionally includes authenticated UNVERIFIED raw hints from the [local verification flow](local-afdian-verification.md); Ko-fi remains RECEIVED-only. Discovery does not publish, validate originals, admit recovery or create an operator HTTP route. Operator authentication remains deferred and cost **NO_GO**. Keep the [original scope and open gates](local-supporter-discovery-scope.md).

## Prerequisites and invocation

Use the [store operator prerequisites](local-supporter-store-operator.md) and [recovery guide](local-supporter-recovery.md): JDK 25, the pinned source-owned loopback DynamoDB Local launcher, a freshly owned persisted dataset and its already-created inbox/catalog tables. This command does not provision, adopt, reset or stop a database.

For a freshly built and verified core Lambda ZIP, extract `services/core/build/distributions/core-local-lambda.zip`; its runtime classpath is `<extracted-package>/lib/*`. The separate main is `com.floating.lyrics.core.supporters.LocalSupporterStoreCli`, not the Spring HTTP main. The same exact resolved core runtime classpath/UTF-8 Java argument-file convention can be used. This packaging convention is not evidence that a particular R2 package was exercised.

Grammar only; replace labels with actual owned values:

```text
<java25> -cp "<extracted-package>/lib/*" com.floating.lyrics.core.supporters.LocalSupporterStoreCli discover-pending <common-options> --platform afdian --max-evaluated-items 1
```

Every invocation requires all common options, without defaults:

```text
--synthetic-local-only
--endpoint http://127.0.0.1:<owned-port>
--inbox-table <existing-inbox-table>
--catalog-table <existing-distinct-catalog-table>
--namespace synthetic#supporters#v1
```

The endpoint must be literal IPv4-loopback HTTP with an explicit port and no credentials, query or fragment. The existing client uses dummy signing inputs and empty explicit profiles, not ambient AWS credentials. This is not an OS network sandbox.

Required `--platform` is exactly `afdian` or `kofi`; `--max-evaluated-items` is a canonical decimal integer from 1 through 10. Optional `--cursor <actual-continuation>` resumes a prior successful page. Discovery accepts **no writer epoch or event-ID option**. Unknown, duplicate, missing or command-inapplicable options reject before client construction. Keep process arguments ASCII and protocol files strict UTF-8; forward returned cursors unchanged.

## Page results and resumption

Each successful invocation performs one ascending, strongly consistent inbox-table Query, not a paginator: exact namespace partition, raw `event#<platform>#` prefix and projected identity/digest fields. Ko-fi filters RECEIVED only; Afdian filters RECEIVED or UNVERIFIED. Returned rows must bind the state to its matching mapped-event or authenticated-hint kind. Discovery does not enumerate retry/verification heads or read full private payload/mapping declarations.

Stdout is one UTF-8 JSON object. Alongside `synthetic:true`, `authorization:NONE_LOCAL_REHEARSAL`, `cloudDurabilityProven:false` and `paidWorkAuthorized:false`, success contains:

- `outcome:PENDING_CANDIDATES_LOCAL`, platform and `candidates:[{platform,eventId,rawPayloadSha256}]`.
- `evaluatedCount` before filtering, `returnedCount` matching candidate count, and `queryCount:1`.
- `continuation:string|null`, with `endOfPass:true` exactly when continuation is null.
- `receiptsValidated:false`, `publicationPerformed:false`, `absenceProvesRollback:false`.

Limit bounds evaluated items, **not matching candidates**. An empty filtered page can have continuation. Resume its actual cursor even when no candidates were returned; a nonempty cursor does not promise another match. The last candidate may still be followed by an empty terminal page. Finish a pass only when the actual continuation becomes null, not when candidate count is zero.

The cursor is opaque, canonical unpadded Base64URL of strict UTF-8 versioned data, scoped to inbox table, namespace, platform, ASC and the actual LastEvaluatedKey. Maximum encoded token size is 8,192 bytes. Never synthesize a last-candidate offset, edit/normalize a token or reuse one under another scope. A cursor proves neither authorization nor snapshot/traversal history.

The caller owns traversal budgets and persisted cursors. Keep a separate cursor per platform/scope, round-robin bounded calls, and wrap after end-of-pass by omitting the cursor on a later pass to catch behind-cursor inserts. A stable finite dataset can finish; unrestricted ongoing ingestion has no guaranteed detection age. Encoded-key ordering is not provider chronology, and strong reads are not an atomic paginated snapshot.

## Bounds and failures

After SDK deserialization, conservative encoded projected-row size is capped at 16,384 bytes; the full emitted UTF-8 page envelope, including cursor/flags, at 262,144 bytes. These are not transport/preallocation limits or read-capacity/cost caps. Query's separate 1 MB ceiling precedes filtering/projection; neither filtering nor projection reduces read-capacity consumption.

An operation-relative 10,000 ms monotonic admission budget is checked around Query and through decoding/final encoding. Request timeouts use remaining budget capped at 5 seconds per API call and 4 seconds per attempt, without SDK retries. This does **not** promise precise wall-clock cancellation, enclosing process duration or a production SLO. Malformed, late or over-budget pages fail as a whole without a successful new continuation.

| Exit | Discovery meaning |
| --- | --- |
|0|`PENDING_CANDIDATES_LOCAL`; inspect the actual page, including empty pages.|
|64|`INVALID_COMMAND`; invalid options/cursor rejected before client construction.|
|4|`SUPPORTER_STORE_UNAVAILABLE`; Query/storage/page/byte/time validation failed.|

Retain the caller's previous cursor after failure; absence or failure proves no rollback. Discovery failures are read-only unavailability, not write-UNCONFIRMED acknowledgements.

## Explicit later recovery

A candidate can become stale and is not an authenticated or validated receipt. If an owner explicitly chooses an effect, use [R1 recovery](local-supporter-recovery.md) separately with the exact platform/event ID encoded as canonical **standard Base64** and the legitimate retained writer epoch. R1 rereads the original receipt and preserves its mapping/version/epoch authority. Do not repair raw items or reinterpret discovery as recovery authorization.

No complete-suite, packaged-R2, effective IAM, provider, Android, cloud durability/cost or final R2 acceptance follows from these instructions. IAM's namespace fence does not enforce sort-prefix/Limit; current verification must come from separately retained actual receipts and review.
