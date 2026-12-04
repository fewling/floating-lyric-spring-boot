# Bounded pending-supporter discovery: local evidence

Partial #299/#335 R2 checkpoint. **The migration goal is not complete.** AWS
authentication remains deferred and cost remains **NO_GO**. No merge, issue
closure, cloud/provider execution or production acceptance is claimed.

## Source and behavior

Tested code: `6687708d9d8536410f8d3e0d9940fe33aa05552f`, parent `b906948c44851c2f769bef5cfa064bc50737878b`. The reviewed increment has
13 files. [Operator guide](../local-supporter-discovery.md)
and [accepted local scope](../local-supporter-discovery-scope.md).

The private synthetic CLI returns raw RECEIVED candidates even without recovery
metadata. Each invocation uses one strongly consistent, ascending, per-platform
inbox Query with explicit evaluated limit1..10, strict actual-key continuation,
post-decoding byte caps and shared monotonic admission. Empty filtered pages can
still continue. Candidates do not validate receipts or authorize publication.
Caller round-robin/wrap is explicit; there is no automatic scheduler or bounded
detection-age claim under unrestricted ingestion. Public HTTP/SDK contracts,
existing publication, mapping, epoch and token behavior remain unchanged.

The draft writer receives only a separately fenced inbox Query grant. Reader
permissions remain catalog-only. Offline source checks are not effective IAM.

## Actual verification tiers

- Full owned DynamoDB Local integration: **30 passed**, zero failures/errors/skips;
  102 inputs stable. Fresh saved XML and ordinary process cleanup retained.
- Fresh offline JDK25 ordinary checks and package build: **120 passed**, zero failures/errors/skips;
  207 source/JDK inputs stable. `check bootJar lambdaZip compileLocalDynamoLauncher`
  used `--rerun-tasks --offline --max-workers=1` and the explicit pinned distribution.
- Offline CloudFormation/source-policy suite: **17 passed**; actual validator
  reports zero E/W/I diagnostics and zero network attempts. Eleven Query-widening
  mutations were rejected and valid source recovered.
- Actual extracted-ZIP runtime only: **37 separate CLI processes**, all normal exit0;
  501 immutable inputs stable, two ordinary same-owner DB stops/restart with explicit
  Windows10061 refusal. Actual pages: 3 Afdian and
  2 Ko-fi, including an empty filtered first page and empty terminal pages.
  Original receipts, original receive acknowledgements and null recovery metadata were preserved.
- Independent Standards, Spec and packaged-control reviews: **zero findings**,
  with frozen raw-byte bindings. These reviews are static, not runtime certificates.

The focused native trace observed19 forwarded discovery Query calls and zero
other observed discovery SDK operations. This is not a packet, RCU, cost or cloud
parity count; packaged queryCount fields are separately labelled as reported.

## Retained setup diagnostic

The first full run failed before discovery, awaiting the first inbox CreateTable
response header. All source inputs were stable and owned processes stopped.
Read-only inspection of its stopped native file found persisted table metadata;
that is not acknowledgement/timing proof. Ten fresh unchanged first-create probes
passed; the unchanged full original rerun passed. **Root cause remains unproven;
no causal fix or timeout widening is claimed.** Original failure, probe collector
diagnostic, exact readback and falsifiable timing limitations remain in the packet.

## Review/publication boundary

[Machine evidence](local-supporter-discovery-evidence.json) contains exact receipt,
source and review bindings. The separate local artifact index binds raw logs,
fresh XML, runtime manifests and the two documents; its independent audit and
eventual evidence-only publication commit are recorded separately. Raw worktree
hashes and normalized Git blobs are distinct. No hosted CI-green claim is made.

Real Android/provider/authentication, automatic processing, writer handover,
delivered alerts, effective cloud permissions/durability/cost, rollout and final
owner acceptance remain open. This increment cannot close the parent or delivery
issues. All four coordinated PRs remain drafts until final review.
