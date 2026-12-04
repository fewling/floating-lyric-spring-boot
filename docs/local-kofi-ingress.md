# Private synthetic Ko-fi receipt admission (#337)

This is a local rehearsal, not a production callback. AWS authentication remains
deferred, cost is NO_GO and the migration issues remain open. Read the
[scope](local-kofi-ingress-scope.md) before using it.

## Start with owned shared storage

Use the existing [shared-store operator](local-supporter-store-operator.md) to
create the owned synthetic tables and explicitly initialize the catalog. Do not
point this fixture at AWS, user data or an arbitrary local database. Start the
current core HTTP artifact with all of these explicit settings:

```text
--spring.profiles.active=local-supporter-store
--server.address=127.0.0.1
--server.port=<owned-port>
--local.supporters-store.endpoint=<owned-loopback-Dynamo-endpoint>
--local.supporters-store.inbox-table=<owned-synthetic-inbox-table>
--local.supporters-store.catalog-table=<owned-synthetic-catalog-table>
--local.supporters-store.namespace=<owned-synthetic-namespace>
--local.supporters-kofi.enabled=true
--local.supporters-kofi.verification-token=synthetic-only-kofi-337-token
```

The token must be an explicitly supplied printable-ASCII dummy, 16–128 characters
with the `synthetic-only-` prefix. Default/disabled profiles expose no ingress.
Mixed profiles, a nonliteral loopback bind or invalid dummy configuration fail
startup. Do not add `local-fixture`: that would weaken neither profile guard and
does not configure the shared-store profile. Its unconfigured `/v1/config` may
truthfully return 503; this does not turn a supporter response into a config pass.

The wire source lives in the independent OpenAPI repository at
`contracts/private/kofi-ingress.openapi.yaml`. Its pinned generator wrapper owns
`services/core/src/generated/java/.../KofiWebhookPayload.java`; never edit that
carrier by hand. It is deliberately outside public `index.yaml` and Android
generation. No new public SDK operation is implied.

## Send one immutable synthetic delivery

POST to `/internal/local/supporters/kofi` with
`Content-Type: application/x-www-form-urlencoded; charset=UTF-8`. The form must
contain exactly one `data` field holding JSON, for example:

```json
{"verification_token":"synthetic-only-kofi-337-token","type":"Donation","kofi_transaction_id":"synthetic-kofi-337-example","message_id":"synthetic-delivery-example","timestamp":"2026-12-04T11:00:00Z","is_public":true,"from_name":" Synthetic Supporter ","is_subscription_payment":false,"is_first_subscription_payment":false}
```

Encode the JSON as a form value; a raw JSON request is not a fallback. Retain the
exact decoded JSON UTF-8 bytes for retry, including field order and whitespace.
The raw form and decoded JSON each have a 65,536-byte local admission cap. These
are not asserted provider maximums. Do not log the carrier, raw body or token.

Only authenticated Donation events with both subscription flags explicitly false
are admitted as one-time receipts. Consistent subscriptions and unsupported
classes are authenticated then ignored. A positive first-subscription flag with
a false/absent subscription flag is malformed, not a tip. Eligible transactions
need the exact nonblank `kofi_transaction_id`; it is not an application identity.

Valid ISO dates normalize to UTC without losing precision. Otherwise-valid dates
with more than six fractional digits are rejected. Missing/invalid date text uses
one millisecond clock sample. An existing matching receipt is resolved before
mapping or clock sampling, so retries preserve its first durable date.

## Interpret the acknowledgement

- **200:** durable receipt, including exact replay, or authenticated ignore.
  It does **not** mean published, processed or authorized to become a writer.
- **400:** malformed form/UTF-8/JSON/scalars, contradictory flags, missing eligible
  identity or unsupported valid date precision.
- **401:** missing, empty or mismatched string token; no inbox access.
- **409:** the transaction key conflicts with the immutable raw digest.
- **413 / 415:** local byte limit / unsupported media type.
- **503:** unavailable or still-unconfirmed storage. It may have persisted;
  neither a failed call nor an absent/unreadable result proves rollback.

Inspect the exact receipt with the existing driver. For an admitted donation,
separately use the [R1 recovery operator](local-supporter-recovery.md), with its
explicit writer epoch and existing bounded retry/quarantine/replay authority.
Ingress never publishes or invokes recovery. Matching replay does not repair
versions, rotate epochs, regenerate dates or override the winning declaration.

The unchanged `GET /v1/supporters` exposes the transaction id, supported date,
privacy-gated trimmed name and null avatar only. Token, message, delivery id,
email, amount, currency and private store/recovery metadata never enter that row.
Real provider delivery, authenticated administration/delivered alerts, native
Android/release evidence, handover/restore, cloud/cost and owner acceptance are
separate remaining gates; a local 200 cannot close #337 or #299.
