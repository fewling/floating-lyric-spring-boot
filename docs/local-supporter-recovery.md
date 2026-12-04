# Synthetic local supporter recovery (R1 draft)

Use the [store operator prerequisites](local-supporter-store-operator.md) for the source-owned launcher, UUID-owned persisted dataset, existing tables, JDK/classpath and exact common options. Append those common options to every command below. This guide adds no provisioning/reset workflow. Keep the [recovery scope and open gates](local-supporter-recovery-scope.md).

This is an exact-key local rehearsal, not authentication, provider verification, production administration, cloud durability, paid-work approval or notification delivery. Query/discovery remains separate R2 work; no new HTTP route exists.

## Commands

Grammar only: substitute actual owned/inspected values, not the angle-bracket labels.

```text
recover-synthetic --platform <afdian|kofi> --event-id-base64 <exact-token> --writer-epoch <actual-epoch>
inspect-recovery --platform <afdian|kofi> --event-id-base64 <exact-token>
replay-synthetic --platform <afdian|kofi> --event-id-base64 <exact-token> --expected-recovery-revision <actual-revision> --replay-request-id <canonical-request-uuid>
```

Platform is part of identity. Event tokens must be canonical **standard Base64**, with required padding, of the exact nonempty strict-UTF-8 event ID; the encoded store key must fit 1,024 bytes. IDs are never trimmed, normalized or repaired. Epoch/revision spellings are canonical positive signed-64 decimal integers; replay UUIDs are canonical lower-case. Use the legitimate retained writer epoch, not a guessed replacement. Inspect/replay accept **no epoch override**. Unknown, duplicate, missing or command-inapplicable options reject before client construction.

## Recover and inspect

`recover-synthetic` admits at most one attempt per invocation and reports `RECOVERY_LOCAL`, current receipt, scheduling state and per-run count. Each run allows three admitted attempts; unconfirmed outcomes use 5s then 30s backoff. A RUNNING reservation expires 300,000ms after actual admission. Expiry permits scheduling takeover, **not cancellation, rollback or an execution deadline**: an earlier worker may still finish its identical guarded effect. Admitted slots stay consumed after lost acknowledgement; an unknown outcome or absence does not refund them.

`inspect-recovery` is read-only: it neither admits nor reconciles metadata. `recovery:null` means no recovery record, not a fabricated zero-attempt run. PENDING/count0 has null attempt/admission fields. Inspection includes actual state/revision/count, run/attempt links, reason, due/quarantine times and alert. `reservationExpiresAtEpochMillis` is derived for RUNNING only; otherwise null.

Metadata can lag a confirmed original APPLIED receipt. Check the actual receipt and `publicationConfirmed`, not scheduling state alone; `absenceProvesRollback` is always false. A later recover may reconcile APPLIED. Use the unchanged public `GET /v1/supporters` to observe the public representation.

Known publication conflict quarantines immediately with reason/alert kind `PUBLICATION_CONFLICT`. Exhausted unconfirmed work quarantines at count3 with reason `PUBLICATION_UNCONFIRMED` and kind `RETRY_EXHAUSTED_UNCONFIRMED`. Both store delivery `LOCAL_JOURNAL_ONLY`; neither means an external alert was sent. Quarantine stops automatic attempts. Use legitimate reconciliation, never raw-item edits or replacement event/mapping/version/epoch values.

## Explicit replay

New replay requires actual current QUARANTINED metadata, matching inspected revision and original RECEIVED receipt. It retains original event/publication authority and creates a linked PENDING/count0 run: **acceptance is not publication**. Its immutable four-field acknowledgement is `requestId`, `fromRevision`, `toRevision`, `newRunId`.

Retain the request UUID and original expected revision before invocation. Exact duplicates return the same acknowledgement even after the head advances/APPLIED; the accompanying current receipt may change. Reusing that UUID with another declaration conflicts. A replay cannot repair the original recognition expectation or writer authority.

For argument preparation only, use an actual successful inspection stdout file; use absolute forward-slash paths. Do not treat these assignments as a server response:

```powershell
$recoveryInspectionPath = Read-Host 'Actual UTF-8 inspect stdout path'
$recoveryUtf8 = [Text.UTF8Encoding]::new($false, $true)
$recoveryView = [IO.File]::ReadAllText($recoveryInspectionPath, $recoveryUtf8) | ConvertFrom-Json
if ($recoveryView.outcome -ne 'RECOVERY_INSPECTION_LOCAL' -or
    $recoveryView.recovery.state -ne 'QUARANTINED' -or
    $recoveryView.receipt.state -ne 'RECEIVED') { throw 'Inspect the actual quarantined event first.' }
$recoveryKeyOptions = @('--platform', [string]$recoveryView.receipt.platform,
    '--event-id-base64', [Convert]::ToBase64String($recoveryUtf8.GetBytes([string]$recoveryView.receipt.eventId)))
$recoveryRevision = ([long]$recoveryView.recovery.revision).ToString([Globalization.CultureInfo]::InvariantCulture)
$recoveryRequestId = [guid]::NewGuid().ToString('D')
$recoveryReplayOptions = $recoveryKeyOptions + @('--expected-recovery-revision', $recoveryRevision,
    '--replay-request-id', $recoveryRequestId)
```

Record these exact options in the owned run evidence, then pass them after `replay-synthetic` using the linked launcher/common setup. Retry unknown acceptance with those same options; do not generate another UUID.

## Exit status

| Exit | Meaning |
| --- | --- |
|0|Command acknowledged; recover may be BACKOFF/RUNNING/QUARANTINED, and replay may be PENDING. Inspect actual receipt/publication confirmation.|
|2|UNCONFIRMED; a write may have committed.|
|3|Declaration, revision or business-authority conflict; no blind repair.|
|4|Store/client/bounds unavailable; not rollback proof.|
|5|`receipt` command found no receipt; absence is not rollback proof.|
|64|Invalid command/input, before client construction.|
