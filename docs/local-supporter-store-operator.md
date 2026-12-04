# Synthetic local supporter-store operator (#299/#335)

This separate JVM entrypoint exercises the actual shared supporter inbox and
projection without starting Spring or reading its configuration. It is a local
rehearsal tool, not provider authentication, a production operator API, cloud
durability proof or paid-work permission. The public application still reads
only `GET /v1/supporters`; no operator HTTP route is added.

The [shared-store scope](local-supporters-store-scope.md) retains the outstanding
provider, retry/DLQ, handover, Android, IAM, deployment and cost acceptance gates.

## Explicit prerequisites

Use the [pinned source-owned local runtime](../scripts/local-dynamodb/README.md)
and its freshly owned persisted dataset. Its owner must create/verify the two
local test tables before invoking this command. The CLI does not launch a
database, create tables, edit raw projection items or delete/reset storage.

The main class is
`com.floating.lyrics.core.supporters.LocalSupporterStoreCli`. It is included in
the core runtime/library packaging. With an extracted core Lambda ZIP, the JVM
classpath is `<extracted-package>/lib/*`; alternatively use the exact resolved
core runtime classpath. Root's process test passes that actual classpath in a
Java argument file and retains child-process receipts.

Every command requires these common options, with no defaults:

```text
--synthetic-local-only
--endpoint http://127.0.0.1:<owned-local-port>
--inbox-table <existing-shared-inbox-table>
--catalog-table <existing-separate-shared-catalog-table>
--namespace synthetic#supporters#v1
```

The endpoint must be literal IPv4 loopback HTTP with an explicit port and no
credentials, query, fragment or other path. Existing settings guards require
separate valid table names and a synthetic supporter namespace. The client uses
static dummy signing inputs, an empty explicit profile source and bounded calls;
it does not fall back to ambient credentials, endpoint discovery or an AWS URL.
These restrictions do not constitute an OS outbound-network sandbox.

Unknown, duplicate, missing and command-inapplicable options are rejected before
constructing a client. Identifiers are never trimmed, case-folded or repaired.

## Commands

Append the common options to exactly one of:

```text
initialize-synthetic --writer-epoch 1
receive-synthetic --event-file <absolute-synthetic-envelope-file>
receipt --platform afdian --event-id-base64 b3BlcmF0b3ItZXZlbnQtMDAx
publish-synthetic --platform afdian --event-id-base64 b3BlcmF0b3ItZXZlbnQtMDAx --writer-epoch 1
```

The example event-ID token decodes to `operator-event-001`. `afdian` and `kofi`
are exact platform values and form part of event identity. The event-ID token
must be canonical standard Base64, including padding when required, and decode
as strict UTF-8. The resulting provider-qualified encoded key must fit the
existing store's key bound. A writer epoch is a positive signed-64 integer in
canonical decimal spelling, not caller-selected authorization.

Initialization is explicit and uses the adapter's existing conditional/readback
semantics. It is not a reset, epoch-rotation or automatic table-provisioning
command. Receiving acknowledges durable inbox storage only; publication is a
separate operation. A matching receive replay returns the original RECEIVED
acknowledgement even when current `receipt` status is APPLIED.

## Synthetic receive envelope

The file must be an absolute existing regular non-symlink file. It is opened
without following a final symbolic link and read with a fixed byte limit before
any client is constructed. For example, this is input—not a claimed server
response:

```json
{
  "schemaVersion": 1,
  "synthetic": true,
  "platform": "afdian",
  "eventId": "operator-event-001",
  "expectedRecognitionVersion": 0,
  "rawPayloadBase64": "eyJzeW50aGV0aWMiOnRydWV9",
  "recognition": {
    "platform": "afdian",
    "userId": "operator-recognition-001",
    "tier": "Synthetic operator supporter",
    "rank": 30,
    "supporterSince": "2024-01-02T03:04:05.123456Z",
    "lastSupportAt": "2026-11-20T08:09:10Z",
    "active": false,
    "displayName": null,
    "avatarUrl": null
  }
}
```

Only those envelope fields are accepted. Schema/expected-recognition versions
must be integer JSON values; schema is exactly1 and expected version is
nonnegative signed-64. Raw bytes use canonical standard Base64 and remain exact
opaque bytes; the example raw payload is `{"synthetic":true}`. The recognition
must be an object for the selected platform and pass the existing public
allowlist/date/exact-number validator. Public rank-number semantics are unchanged.
Malformed UTF-8, unpaired surrogate strings, duplicate keys and trailing JSON are
rejected, not repaired. The object is serialized as the store's mapped
declaration; raw event bytes are retained separately.

CLI input limits are327,680 UTF-8 envelope bytes,65,536 decoded raw-payload bytes
and131,072 serialized mapping bytes. Existing conservative encoded item,
transaction and catalog limits still apply; passing individual CLI caps is not
proof that the combined storage/publication will fit.

## Results and honest uncertainty

Stdout is one JSON object. Every result explicitly contains `synthetic:true`,
`authorization:"NONE_LOCAL_REHEARSAL"`, `cloudDurabilityProven:false` and
`paidWorkAuthorized:false`. Successful receive/read/publish responses include a
flat `receipt` object containing only `platform`, `eventId`,
`rawPayloadSha256`, `state`, `recognitionVersion` and `catalogVersion`. RECEIVED
versions are explicit null; APPLIED versions come from durable store readback.
Raw payloads, mapping objects, amounts, account IDs, selected paths and exception
text are not returned.

- Exit0: `INITIALIZED_SYNTHETIC`, `RECEIVED_LOCAL`, `RECEIPT_LOCAL` or
  `APPLIED_LOCAL`, as appropriate to the command.
- Exit2: `UNCONFIRMED`. A write may have committed. Inspect or retry the exact
  original request; do not infer rollback or create a new event identity.
- Exit3: `OPERATION_CONFLICT`. Existing durable declarations or writer/version
  preconditions conflict; no blind overwrite is performed.
- Exit4: `SUPPORTER_STORE_UNAVAILABLE`. Storage/client/encoded bounds could not
  establish completion. This also does not prove rollback.
- Exit5: `NOT_FOUND_LOCAL`, with `absenceProvesRollback:false`. Missing current
  receipt data alone is not a completed-write or rollback proof.
- Exit64: `INVALID_COMMAND`. Supplied options/input failed validation before
  client construction.

Exact operator replay does not establish provider authenticity, current payment
ownership or permission to spend. Native/cloud behavior, actual IAM enforcement,
cost eligibility and final owner review remain separate acceptance gates.
