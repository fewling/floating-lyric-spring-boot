# Ko-fi ingress: private source-first local scope (#337)

## Authority and isolation

This is a reversible implementation increment under the approved #299/#337
delivery scope, not final acceptance. It starts at Spring
`120feac632921c46e2bdfec6755e2f94efb0209c` in its own worktree. The original
master, previous migration worktrees and evidence remain untouched. AWS
authentication is deferred and GATE-COST is NO_GO. No real provider data,
callback change, secret lookup, cloud deployment or paid operation is involved.

The private OpenAPI entry point in the separate `supporter-kofi-contract`
worktree owns the draft request/status definitions and generated JVM wire model.
It is disconnected from public `index.yaml`; Android generation, the public
supporter schema and `GET /v1/supporters` remain unchanged. The proposed private
route `/internal/local/supporters/kofi` is not a selected production callback.

## Phases and proof

1. Validate the private source and generate Java models using the already pinned
   OpenAPI Generator 7.23.0. Prove compilation and Jackson 3 deserialization
   against the existing backend libraries before calling the new seam usable.
   No new runtime dependency, handwritten DTO or generated-file edit is allowed.
2. Record one real owned-Dynamo/Spring HTTP tracer RED. It must compile, initialize
   real storage and fail at the absent ingress (404 versus expected 200), not at
   a fixture prerequisite. Preserve any other failure as diagnostic evidence.
3. Implement the narrow admission path; make that tracer GREEN before expanding
   auth, privacy, duplicate, clock/race, unavailable and malformed-input cases.
   Ingress only records the receipt. Publication uses explicit existing R1
   recovery, not a new implicit writer or retry/scheduling foundation.

Root alone runs generators, JVM/Gradle/DB/app processes, dependency commands,
commits and publication. Workers stage only their assigned sources.

## Reversible private draft choices

- Require the one exact `local-supporter-store` profile, literal loopback server
  address, an explicit `local.supporters-kofi.enabled=true`, and an explicitly
  supplied synthetic-only dummy token. No default-profile ingress or real token
  configuration is enabled. Existing shared tables/namespace and writer fencing
  remain authoritative.
- Accept only form-urlencoded POST with exactly one `data` field containing JSON.
  There is no raw-JSON fallback. Cap the whole raw form and decoded JSON at
  65,536 bytes each; these are local admission limits, not provider maximums.
  Strict UTF-8, duplicate-key detection and scalar types fail closed.
- Verify the nonempty `verification_token` against the server-held dummy token
  with byte-length admission and constant-time equal-length comparison before
  any inbox access. No invented signature/HMAC or application-account ownership.
- Preserve the supported Donation/non-subscription behavior. A positive
  subscription flag cannot gain recognition from the Donation label. Malformed
  or contradictory subscription declarations must not be coerced into a tip.
  Authenticated unsupported classes are explicitly ignored, not published.
- An eligible donation requires the exact nonempty `kofi_transaction_id`; use
  that value as the Ko-fi event identity and public transaction identifier, not
  `message_id`, email or an account UUID. `message_id` remains private provenance.
  A new one-time recognition has expected version zero; this does not establish
  provider chronology, refunds, corrections or changed-delivery policy.
- The raw digest binds the exact decoded `data` JSON UTF-8 bytes, including field
  order/whitespace, not a normalized serialization. Fixtures contain only dummy
  credentials. Real secret retention/rotation is outside this local increment.
- Keep trimmed `from_name` only when `is_public` is true; otherwise use a null
  public name. Avatar is null. Public rows contain no payment amount/currency,
  token, email, message, delivery ID or raw private payload.
- Support an ISO timestamp, normalized to UTC within the existing public
  microsecond precision cap. An otherwise valid ISO timestamp with more than
  six fractional digits returns 400 instead of being silently truncated or
  replaced with a fallback. Missing/invalid timestamp text uses one injected
  clock.millis() sample, represented as a millisecond instant like legacy JS
  Date. Do not claim all permissive JavaScript Date grammar is reproduced.
  Resolve an existing matching exact receipt before mapping or sampling the
  fallback clock. The first durable mapping freezes that date.
- On a concurrent or uncertain receive, one bounded exact receipt readback may
  confirm the matching winning key/digest without remapping or overwriting it.
  A different digest conflicts. Missing/unreadable state remains unavailable or
  unconfirmed, never accepted or described as rollback. No retry loop.
- Source-owned statuses distinguish accepted durable/ignored 200, malformed 400,
  token 401, immutable conflict 409, oversized 413, unsupported media 415 and
  unavailable/unconfirmed 503. A 200 never claims publication. Responses and
  diagnostics must not echo private values or parser exception payloads.

## Remaining acceptance

Exercise genuine HTTP requests, real durable receipt/replay, separately explicit
R1 recovery and the unchanged public API. Native Android refresh/offline and
startup ANRs remain a separate unresolved tier, not a headless substitute.
Real provider delivery, production routes/secrets, deployed repair/alerts,
authenticated administration, writer handover/restore, cloud IAM/durability/cost,
release-device evidence and final owner review remain open. Nothing here closes
#337, #335 or #299, marks a PR ready, merges code or authorizes production.
