# Local public supporter read foundation (#299 / #335)

This is a persisted **synthetic local read** foundation, not a deployed service,
provider integration, payment/identity authority, migration or production writer.
No AWS request, deployment, provider call, charged probe or real supporter export
is required or authorized by these examples. The existing configuration and
restriction implementations and the separate authentication service are unchanged.

## Shared authority and remaining production work

`SupporterCatalogReadPort` returns one complete public catalog containing both
Afdian and Ko-fi recognition. The HTTP adapter depends on that port, not on a
provider namespace or filesystem implementation. Future platform ingress and
mapping work must feed the same catalog authority; independent provider-owned
projection stores would create conflicting read authorities.

Only the explicit `local-fixture` profile selects the persisted synthetic adapter,
and it additionally requires an absolute `local.supporters-file` path. There is
no bundled successful catalog or implicit empty fallback. The default profile and
every non-local profile remain unavailable, even when a local path is supplied.

The current bootstrap CloudFormation draft defines S3, an empty native secret
and IAM boundaries. It has **no supporter projection/inbox DynamoDB resource**.
This increment does not invent an existing deployed table or add a competing
store. The shared production projection/inbox contract, durable authenticated
receipt, writer fencing/idempotence, namespaced persistence/IAM/CloudFormation,
provider mapping/reconciliation and replay/DLQ operation remain unimplemented.
No unused inbox interface is presented as delivery of those requirements.

Consequently #335 and the parent DAT-006/DAT-007/AC-010, Android and production
acceptance remain open. Synthetic HTTP or packaged-handler execution is not
live provider, invoice, Android release, AWS availability or cost-ceiling proof.

## Source format and public projection

Use a new private synthetic file, for example by copying the test fixture into
an ignored build directory. Its envelope is:

```json
{"schemaVersion":1,"items":[],"pollAfterSeconds":300}
```

`items` uses the existing discriminated public recognition shapes:

- Afdian: `platform: "afdian"`, exact nonempty `userId`, nonempty `tier`, signed
  64-bit integer `rank`, `supporterSince`, `lastSupportAt`, boolean `active`,
  optional/null string `displayName` and `avatarUrl`.
- Ko-fi: `platform: "kofi"`, exact nonempty `id`, `supportedAt`, optional/null
  string `displayName` and `avatarUrl`.

Names may be absent, null or empty; lapsed Afdian records remain present and
retain their supplied `active` flag. Recognition keys are not application-account
UUIDs or proof of account ownership. Keys are not trimmed, case-folded or otherwise
normalized. Repeating one exact `(platform, provider key)` rejects the whole read;
the same key on different platforms denotes different recognition records.

Dates must be strictly valid UTC RFC3339 strings ending in `Z` or `+00:00`, with
at most six fractional digits. Invalid calendar values, leap-second normalization,
non-UTC offsets and higher precision are rejected, not truncated or coerced.
Supported input date strings are preserved in the public projection. Numeric
integer fields accept mathematically exact JSON integer values, including `1.0`
and `1e0` where in range; fractions, booleans, strings and overflow are rejected.

The adapter opens the file once per request and reads at most 1 MiB plus one
detection byte; the catalog has at most 10,000 records. UTF-8, duplicate JSON keys,
trailing JSON, schema version, required fields and optional public field types
are validated before returning a snapshot. A malformed known record rejects the
whole read instead of silently dropping recognition.

Unknown/private source properties may be present but are never copied. Public
JSON is built using an explicit allowlist; amounts, currencies, email/account
UUIDs, credentials, private event/history payloads and source paths are not
returned or included in the public catalog revision. Do not place real secrets
or production data in this synthetic input.

## Intended transport contract

The source-owned OpenAPI repository governs `GET /v1/supporters`. It is public:
no login, bearer/API key, application UUID or paid admission is required. Core
has no authentication chain; only a GET mapping is added, with normal framework
implicit HEAD behavior and no changes to the separate auth service.

The response envelope is `schemaVersion: 1`, a lowercase SHA256 `revision`,
`items`, and required nullable `nextCursor`. The revision hashes the exact UTF-8
JSON array of the **ordered complete public catalog**, not private source data,
polling metadata or an individual page.

Order is Afdian first, by rank descending, `supporterSince` descending, then exact
`userId` ascending. Ko-fi follows by `supportedAt` descending, then exact `id`
ascending. `lastSupportAt` does not replace the existing Afdian ordering rule.

Optional `limit` is an integer 1–100, default 50. Optional `cursor` is opaque and
bounded to 4,096 characters. Its bounded versioned payload binds the complete
public revision, selected limit and next offset. It is public pagination state,
not a signature, authentication token or authorization proof. Malformed, stale
or limit-mismatched cursors return HTTP 400 instead of mixing revisions.

Successful pages use a strong ETag equal to SHA256 of their **exact response
bytes**, including the selected cursor, and `Cache-Control: no-cache`. Different
selected page bytes must not alias. Identical terminal representations requested
with different limits may legitimately share their exact-byte ETag; the tag is
not salted with invisible request values. Both the complete public catalog and
each full response page, including envelope/cursor, are bounded to 1 MiB.

Only valid weak `If-None-Match` comparison or the existence wildcard may yield
bodyless HTTP 304. Every conditional request first reads and validates the
current source and cursor. Missing, unreadable, malformed or unsupported source
is HTTP 503 even if an old ETag matches. Valid empty `items` is HTTP 200.

The storage-only optional `pollAfterSeconds` defaults to 300 and must be an exact
integer 30–300. It is published as one `Supporters-Refresh-After` header on 200
and validated 304, without entering the public body, revision or ETag. It is only
a scheduling hint: not freshness, login identity, payment status or paid-work
permission. Invalid source metadata is a malformed source, not a successful
fallback response. Errors have no success validator or cadence header and use
generic `INVALID_SUPPORTERS_REQUEST` / `SUPPORTERS_UNAVAILABLE` envelopes without
source paths, private values or parser diagnostics.

## Loopback demonstration

Use the existing pinned JDK 25 / Gradle wrapper and locked dependencies. Build
commands must respect the root task's serialized build lease during development.

```powershell
$env:JAVA_HOME = '<JDK-25-directory>'
$env:PATH = "$env:JAVA_HOME/bin;$env:PATH"
.\gradlew.bat :services:core:bootJar --offline --console=plain
New-Item -ItemType Directory -Path services/core/build/supporters-demo -Force
Copy-Item services/core/src/test/resources/supporters/representative.json services/core/build/supporters-demo/catalog.json
$catalog = (Resolve-Path services/core/build/supporters-demo/catalog.json).Path
& "$env:JAVA_HOME/bin/java.exe" -jar services/core/build/libs/core-0.0.1-SNAPSHOT.jar --spring.profiles.active=local-fixture --server.address=127.0.0.1 --server.port=18088 "--local.supporters-file=$catalog"
```

In another shell, read `http://127.0.0.1:18088/v1/supporters?limit=1` without auth.
Use the returned opaque `nextCursor` with the same `limit`. Editing only this new
synthetic serving copy affects a subsequent request without restarting. Missing
or malformed storage should produce safe 503; restoring valid bytes allows a
legitimate retry. Never edit another app/native verification's fixture.

## Verification status

Transport and packaged-runtime checks are recorded in the root task's pinned
artifact directory. The first observed behavioral RED was a real public HTTP
request: expected 200, received 404. A subsequent Kotlin compilation diagnostic
is retained separately and is not counted as a behavioral test.

This document describes the reviewable target contract. A verification receipt
must name the exact exercised source/artifact, commands, exits and test counts
before implementation is claimed complete. Production provider/inbox/persistence,
AWS deployment/cost and real Android acceptance are not implied by local checks.
