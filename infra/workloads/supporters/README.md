# Shared supporter workload draft (#299 / #335)

**Source only. GATE-COST remains NO-GO; deployment is not authorized.** This
separate workload stack implements the storage/IAM draft in
[the delegated scope](../../../docs/local-supporters-store-scope.md), ARC-005 and
OPS-001. It neither changes the bootstrap stack nor establishes live permissions,
provider authenticity, Android acceptance, production migration or cloud durability.
The public `GET /v1/supporters` contract is unchanged.

## Shared storage and namespace

The native `template.json` defines two shared DynamoDB tables and separate future
Lambda reader/writer roles. Both Ko-fi and Afdian use the same private inbox and
catalog; provider identity belongs in exact encoded item keys, not separate tables.
No Lambda/API deployment, provider hookup, account ARN, KMS key, stream, index or
automatic expiry is introduced.

- `Environment` is explicitly `dev`, `uat` or `prod`; there is no default.
- `SchemaVersion` explicitly matches `v1` through `v999`; there is no default.
  These identifiers are exact: do not trim, repair or case-fold them in runtime
  configuration.
- Both tables have String HASH `pk` and String RANGE `sk`. `Namespace` outputs
  `${Environment}#supporters#${SchemaVersion}` for the exact `pk` value.
- Draft names are `floating-lyric-supporters-${Environment}-${SchemaVersion}-inbox`
  and the corresponding `-catalog`. These are future names, not inventoried tables.
  Changing environment/schema means a protected replacement, not a data migration;
  concurrent stacks cannot safely claim the same physical names. Roles are
  automatically named; outputs expose only namespace/resource identifiers.
- All four per-table read/write cap parameters default to **5 request units per
  second**, with an explicit positive integer choice up to 50. They are reversible
  draft throttles, not measured load, availability, spend limits or cost approval.
  Transactional request-unit consumption and retained storage still matter.

Tables explicitly select `PAY_PER_REQUEST`, deletion protection, `DeletionPolicy:
Retain`, and `UpdateReplacePolicy: Retain`. Retained old tables still exist and can
continue costing money. No TTL deletes private journals. Retention is not a backup,
restore procedure, indefinite application-level preservation guarantee or evidence
that HK$50 is achievable. Those gates remain open.

`SSESpecification: {"SSEEnabled": false}` explicitly selects **AWS-owned-key
at-rest encryption**, not plaintext or disabled encryption. Setting it to true
selects AWS-managed KMS encryption; that is a different, unreviewed key/cost choice.
No customer-managed key or KMS grant is invented. This meaning comes from the
[CloudFormation SSE specification](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-ssespecification.html).

## Data-plane permissions

Every grant names only the table ARN(s) produced by this stack, requires TLS,
matches the exact namespace with `ForAllValues:StringEquals`, and checks
`Null(dynamodb:LeadingKeys) = false`. The presence check prevents an absent
multivalued key from passing vacuously. Neither role grants Scan, PartiQL,
DeleteItem, table administration or account-wide wildcard access.

The reader has only catalog `dynamodb:GetItem`, restricted by
`dynamodb:EnclosingOperation = TransactGetItems`. Discover the head with a one-item
`TransactGetItems`, then transactionally read head plus selected immutable chunks.
A public API means unauthenticated recognition reads, **not public DynamoDB access**.

The writer can read exact inbox/catalog keys for receipt reconciliation and
snapshots, receive a nontransactional inbox `PutItem`, and perform transactional
`PutItem`, `UpdateItem` and `ConditionCheckItem` across the two tables. No standalone
catalog mutation is granted. The adapter, not IAM, enforces uniqueness conditions,
epochs, digest matching and atomic publication. Tombstones do not require DeleteItem.
Transactions authorize their underlying item actions; there are no invented
`dynamodb:TransactGetItems` or `dynamodb:TransactWriteItems` IAM grants.

The writer's separate fourth statement permits `dynamodb:Query` only on the
private inbox table, with the same exact namespace/presence/TLS fence. It grants
no catalog Query, index ARN or public-reader enumeration. The R2 local adapter
uses one ascending, strongly consistent raw-event page and enforces evaluated
item, projected-byte, continuation and elapsed-admission limits. IAM LeadingKeys
restricts the partition, not the `event#` sort prefix or Query Limit; those remain
application constraints. Projection/filtering does not reduce read capacity,
and this source change establishes neither cost nor effective IAM acceptance.
See the [local discovery scope](../../../docs/local-supporter-discovery-scope.md)
and [Query authorization conditions](https://docs.aws.amazon.com/service-authorization/latest/reference/list_dynamodb.html#amazondynamodb-Query).

These are reviewed **identity-policy source constraints**, not an IAM simulator or
proof that a deployed session is allowed/denied. Local DynamoDB does not enforce
these cloud roles. See [transaction IAM](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html),
[fine-grained conditions](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/specifying-conditions.html),
and the [service authorization reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_dynamodb.html).

## Explicit bootstrap/boundary/execution gaps

Both roles reuse the bootstrap **pattern**: required supplied
`PermissionsBoundaryArn`, no fabricated account/policy ARN, generated role names,
standard Lambda service trust, and narrow inline policies. No compute attachment or
PassRole permission is created. Future deployment must verify the chosen runtime,
trust and exact boundary independently.

The existing bootstrap source has **no boundary policy document and no
CloudFormation execution role**. Its artifact publisher grants S3 only; its secret
supply/reader roles grant Secrets Manager only. None currently supplies the
supporter permissions, and the existing secret reader cannot simply be presented
as a working catalog role. No bootstrap file or seven-resource whitelist is widened.

Before a cloud change, the actual externally managed boundary must allow the
required underlying item actions on the reviewed tables/namespace; otherwise it
caps these role grants away. Its contents are unknown, so no working reuse or
specific live denial is asserted. The actual CFN execution role also needs reviewed
table create/describe/update/tag permissions and role/trust/inline-policy/boundary
management scoped to the concrete future targets. Runtime roles must not inherit
those control-plane rights. Physical role names, execution-role scope, service
handler permissions, SCPs and boundary contents need later owner-controlled
inventory/change-set review; this draft does not manufacture an executable deploy
administrator. [IAM boundaries](https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies_boundaries.html)
are permission ceilings, not permission grants.

## Offline validation and evidence

Use the already prepared environment locked by
`tools/bootstrap_validation/{pyproject.toml,uv.lock}`. No new Python project,
dependency, schema updater, AWS CLI or network-enabled validation path is added.
With that environment present, from the repository root:

```powershell
uv run --project tools/bootstrap_validation --frozen --offline --no-sync python -B `
  infra/workloads/supporters/verify_workload.py validate `
  --template infra/workloads/supporters/template.json
uv run --project tools/bootstrap_validation --frozen --offline --no-sync python -B `
  -m unittest discover -s infra/workloads/supporters/tests -v
```

`--output <new-file>` optionally writes identical JSON to a new receipt; existing
evidence is never overwritten. The CLI accepts no deploy or linter-suppression
flags and never echoes rejected template/argument values. It reuses the existing
pinned **cfn-lint 1.61.0** runner, installed schemas and fixed E/W/I policy, including
the in-process network/DNS guard around import and lazy linter consumption. Receipts
bind source hashes, lock/config, template bytes/hash, diagnostics, region and
`deployment_authorized: false`, `cost_gate: NO_GO`. This is not an OS sandbox.

The first real CLI RED rejected absent workload source. After valid source passed,
a second RED showed that removing the schema-valid reader namespace fence was
accepted; the workload policy then rejected it and valid source recovered. Tests
exercise real schema diagnostics, storage/permissions/namespace/cap mutations,
rejection followed by recovery, no-overwrite, safe failures and a caught network
attempt wrapping the real linter. They do not manufacture cloud IAM outcomes.

Primary property references checked on **2026-12-04 UTC**:
[DynamoDB Table](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-dynamodb-table.html),
[on-demand throughput](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-ondemandthroughput.html),
[SSE](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-ssespecification.html).
The throughput API supports `-1` to remove a cap; this narrower draft rejects it.

Verification tier: **offline schema and source-policy tests only**. Actual account,
effective IAM, replacement/retention/restore, throttling, provider data, production
traffic and GATE-COST acceptance remain unverified. No resources were created.
