# Staged Cognito identity workload candidate (#299 / #322)

**Source only. GATE-COST is NO-GO; deployment and public activation are not
authorized.** This packet supplies actual native CloudFormation wiring, not a
console-only recipe, but is not a complete deployable identity vertical slice.
DAT-001 still blocks a physical catalogue schema/import before authoritative
all-source inventory. No production catalogue, working no-argument Lambda
bootstrap, deployable reviewed hook ZIP, real issuer or five-second acceptance
is established here.

**Known security blocker:** authenticated email updates are not protected by
PreSignUp. The candidate deliberately keeps
`public_activation_admission: NO_GO_ALIAS_MUTATION_UNRESOLVED` in its metadata and
checker receipts. See the [primary-source alias-mutation review](alias-mutation-review.md).
No successful source check or review-digest string clears this blocker.

## Two stacks, no dependency cycle

`pool.template.json` owns a retained, deletion-protected **Lite** user pool and
retained public **no-secret** client. Its explicit flows are
`ALLOW_USER_PASSWORD_AUTH` and `ALLOW_REFRESH_TOKEN_AUTH`; there is no SRP,
admin/custom auth, OAuth or third-party IdP in this isolated candidate. This is
not a claim that all legacy/provider cohorts are supported.

`guard.template.json` consumes the pool/client outputs as literal parameters.
It owns a Java25 Lambda candidate, digest-bound immutable version, qualified
`:guard` alias, retained fourteen-day log group required by parent OBS-004,
externally boundary-constrained LogsOnly runtime role, and the actual Cognito
invoke permission. Permission is
restricted to the qualified alias, Cognito service principal, exact trusted pool
ID in this region/account, and `SourceAccount`. No exports/imports, custom
resources, SSM indirection or new service are used.

Creation order is acyclic: pool/client first; then guard using their literal
identifiers; then an update to the **same** pool stack attaches the guard. The
guard never references the pool resource through an import or reverse stack edge.
The source checker inspects both resource graphs for cycles.

## Fail-closed signup staging, not full alias protection

The pool's `Phase` is explicit, with **no default**:

1. **`bootstrap-admin-only`**: `AllowAdminCreateUserOnly: true`, no hook, no
   public self-signup. Supply `GuardAliasArn` explicitly as an empty string;
   it has no default. Capture actual pool ID/ARN, client ID and case-policy output.
2. **`attach-admin-only`**: create the guard stack from those exact literal
   identifiers and reviewed artifact inputs; attach its exact alias output while
   self-signup stays disabled.
3. **`public-reviewed`**: a future source phase, not currently admissible. Only
   after resolving post-signup alias mutation and separately authorized real
   readback/readiness review, keep the same attached guard/version and enable self-signup.
   Native Rules require a qualified guard ARN plus readiness and canonicalization
   evidence SHA256 identifiers. These identifiers do **not** authenticate approval,
   verify history or prove that any review occurred.

Every public phase has `LambdaConfig.PreSignUp`; there is no conditional no-hook
public fallback. Actual attachment, permission and denial behavior must still be
tested in Cognito before activation. A malformed/misbound artifact is not made
safe or working by passing this checker.

For reconfiguration or rollback, first move public to **attached-admin-only** with
the same guard/version, verify that public signup is disabled and wait for actual
provider propagation/readback, then change the hook/configuration. Re-run readiness
checks before re-enabling public signup. Cognito trigger changes can take time to
reach every request; CFN completion is not instantaneous enforcement evidence.

The offline `check-transition` command rejects declared bootstrap-to-public
shortcuts, public detach, guard alias/version changes across activation/disable,
pool/client replacement and **any case-policy flip**, including while admin-only.
It checks structural compatibility of declared documents, not observed cloud
history or safe public admission. Admin-only signup mode does not revoke existing
users' tokens or prevent their attribute updates. Independently updating
the guard alias while public is not prevented by an offline command; the actual
execution role/change-set/review process must enforce disable-first operation.

## Case and trusted configuration boundaries

`CandidateCasePolicy` has no default and explicitly selects
`CASE_SENSITIVE_CANDIDATE` or `CASE_INSENSITIVE_CANDIDATE`. Email is the username
attribute and auto-verified attribute; this means Cognito's verification flow,
not a handler grant of `autoVerifyEmail`. The candidate choice is not an approved
production server alias policy.

AWS documents that case-insensitive pools flatten email case in trigger output;
stable subject/provider identifiers remain case-sensitive. A case-sensitive pool
cannot simply be changed to case-insensitive: a new pool and conflict-resolution
migration are required. A CFN property saying no interruption does not waive that
restriction. Do not use pool replacement or a case flip as alias reconciliation.
See [case-sensitivity behavior](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-case-sensitivity.html)
and [CFN username configuration](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-cognito-userpool-usernameconfiguration.html).

The guard requires explicit `ExpectedUserPoolId` and `ExpectedPublicClientId`.
The template's `IDENTITY_EXPECTED_USER_POOL_ID` and
`IDENTITY_EXPECTED_PUBLIC_CLIENT_ID` environment names are a **candidate composition
contract** for a separately reviewed artifact. Current
`PreSignUpStreamHandler(TrustedSignupConfiguration(userPoolId, clientId), guard)`
is constructor-injected and has no no-argument bootstrap or environment API.
It must **not** be supplied as though it were a working Lambda entrypoint.
`ArtifactHandler` is required, has no default, and must name the actual independently
reviewed deployable entrypoint that consumes trusted server configuration. No
incoming event, `clientMetadata`, `validationData`, client UID or exception flag
may establish these trusted values.

## Artifact, runtime and DAT-001 limits

Artifact bucket, content-addressed ZIP key, exact non-null object version,
base64 ZIP SHA256 and actual handler string are required external inputs.
`AWS::Lambda::Version.CodeSha256` binds version publication to the supplied ZIP
digest; it is not artifact provenance, no-arg constructor or readiness proof.
No inline code, function URL, weighted alias routing or mutable `$LATEST` target
is supplied.

`SnapStart: {ApplyOn: None}` explicitly preserves opt-out; no snapshots are
enabled to satisfy an advisory. This is an allowed native setting, not a linter
suppression or performance claim. See [CFN SnapStart settings](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-lambda-function-snapstart.html).

The isolated hook explicitly uses **source-candidate** 256 MiB memory, a
four-second timeout and reserved concurrency of one. It must not initialize Spring;
the parent's 1 GiB business-Lambda scope is not silently applied to this distinct
minimal hook. These fixed source candidates are neither production configuration
approval nor a cost-GO/performance result.
A four-second Lambda timeout does not establish Cognito's total fixed five-second
synchronous deadline, cold/warm timing, retry behavior or actual failure handling.
No provisioned concurrency or continuously running worker is introduced.

The role grants only `logs:CreateLogStream` and `logs:PutLogEvents` on the
stack-owned retained log group, requiring TLS. There is no CreateLogGroup,
DynamoDB, Scan, Query, write, Cognito admin, secret, PassRole or deployment grant.
**This is intentionally not a working catalogue reader role.** No table/key/
namespace/LeadingKeys/schema contract is guessed. Completing real catalogue
composition and exact least-privilege read access remains blocked by DAT-001 and
is a required later vertical step, not waived by an externally supplied artifact.

All identity resources retain deletion/replacement state. Retention is not backup
or free storage. Old permissions/versions/roles/logs/pools/clients require reviewed
exact-target cleanup and cost reconciliation. The existing bootstrap seven-resource
whitelist is untouched; its publisher/secret roles are not repurposed as identity
runtime or deployment administrators.

## Offline checks and reproducibility

`identity_policy.py` is an intentionally closed source profile, not an IAM
simulator or general semantic-equivalence checker. Pure-stdlib mutation tests use
actual checked-in templates, exercise rejection followed by source recovery, and
never call cfn-lint, AWS or child processes.

```powershell
python3 -B -m unittest discover -s infra/workloads/identity/tests -v
python3 -B infra/workloads/identity/verify_identity.py source-check `
  --pool-template infra/workloads/identity/pool.template.json `
  --guard-template infra/workloads/identity/guard.template.json
```

`source-check` explicitly reports `schema_validation: not_run`; it is not a schema
pass. Full schema validation is a separate coordinated offline action using the
existing prepared tool environment and unchanged
`tools/bootstrap_validation/{pyproject.toml,uv.lock}`:

```powershell
& 'D:/personal_projects/aws-migration-299/worktrees/spring/tools/bootstrap_validation/.venv/Scripts/python.exe' -B `
  infra/workloads/identity/verify_identity.py validate `
  --pool-template infra/workloads/identity/pool.template.json `
  --guard-template infra/workloads/identity/guard.template.json
```

That root-coordinated existing interpreter reuses pinned cfn-lint 1.61.0,
installed us-east-1 schemas, mandatory
E/W/I checks, strict UTF-8 JSON and existing in-process DNS/socket denial guard.
No dependency installation, schema updater, CLI suppression flag or bootstrap
profile expansion is added. Root owns retained public-CLI schema receipts. The
worker's separately authorized diagnostic run used the exact pinned linter and
the same network guard/fixed E/W/I configuration; those pre-retention-fix
diagnostics were empty. Current post-fix schema validation remains pending.

The first root CLI run rejected two W1030 diagnostics because `GuardAliasArn`'s
empty default was resolved against the PreSignUp ARN constraints even though the
bootstrap branch omits the hook. Removing only that default makes empty bootstrap
input explicit; attached/public rules still forbid it. The guard also had I2530
because SnapStart was omitted. The installed `SnapStartSupported` rule permits an
explicit `ApplyOn: None` opt-out, which leaves SnapStart disabled. No check,
redaction policy, tool lock, memory/timeout/concurrency or bootstrap rule was
waived. Root's second public-CLI run passed, followed by a fresh third run after
Python import/type/privacy-boundary lint corrections. The rejected first receipt
is retained, not overwritten or reclassified.

`--output '<new-file>'` retains exact JSON without overwriting existing evidence.
Receipts bind both template bytes/hashes, checker/tests and existing lock/config/
network-guard sources; all results retain `deployment_authorized: false`,
`cost_gate: NO_GO`, `public_activation_admission: NO_GO_ALIAS_MUTATION_UNRESOLVED`,
`known_security_gaps: [POST_SIGNUP_EMAIL_MUTATION_NOT_GUARDED]` and false
actual-issuer/deadline/history/approval assertions.
Rejected input values and raw diagnostics are not echoed.

For declared transition checking:

```powershell
python3 -B infra/workloads/identity/verify_identity.py check-transition `
  --previous-state reviewed-previous-state.json `
  --proposed-state reviewed-proposed-state.json
```

Each strict JSON state contains the five pool parameter values plus exact
`UserPoolId`, `PublicClientId` and `GuardVersion` from independently reviewed
readback. Bootstrap alone has empty alias/version. A successful transition check
reports only `declared_transition: structural_only` and does not admit public
activation. Synthetic test state documents are not approval or real readback;
no example production values are supplied.

Historical verification tiers: **pure-Python source/mutation tests and pinned
offline schema diagnosis**. The earlier two regressions produced `Ran 30 tests ...
FAILED (failures=2)`; their source fixes then produced `Ran 30 tests ... OK`.
The guarded diagnostic run returned `diagnostics: []`, `network_attempts: 0`.
The retained byte-for-byte checkpoints are the
[30-test source result](verification/source-tests-c01.json) and
[third public-CLI schema result](verification/schema-validation-03.json).
They bind their historical checker/test/template hashes, including the incorrect
seven-day guard retention. Schema acceptance did not establish parent-spec
compliance; neither receipt is overwritten or reclassified as a fourteen-day pass.
Ruff passed at that historical checkpoint, not asserted for new bytes here.

An independent spec review found the normative bug: parent **OBS-004 requires
fourteen-day guard log retention**, while both the template and closed profile
accepted seven. The added actual-template regression produced the qualified
31-test RED: only
`test_guard_log_retention_is_parent_required_fourteen_days` failed `7 != 14`, with
zero errors/skips and stable source inputs. Its receipt is
`staging/afdian-native-ui-27/identity33-cfn/source-tests-c02-red/receipt.json`, SHA256
`c5959a5cb40c31499edf69a2738885c9b53a2caeafd61122f8a6c5aedb12d8bb`.

The corrected source now sets the actual log group and its closed policy
pin to exactly fourteen days. At that checkpoint the 31-test file had SHA256
`779564d6656343a33022dc9dd162dbaad00f3beeb5ced0f1501e9e324ea868ca`.
Fresh root-owned checks passed: **31 tests, zero failures/errors/skips**, the
fourth pinned schema validation has **zero errors/warnings/information for each
template and zero network attempts**, and post-fix Ruff reports `All checks passed!`.
The actual current outputs are copied without edits:
[31-test GREEN](verification/source-tests-c03-green.json) and
[fourth schema result](verification/schema-validation-04.json).
No result is retrofitted onto the historical 30-test/schema-03 receipts.

Final commit preparation removed only redundant terminal blank lines and pinned
checkout attributes for byte-bound identity source/records. Fresh checks against
those final bytes again passed **31 tests, zero failures/errors/skips**, and
**zero schema errors/warnings/information for both templates, zero network attempts**:
[current source suite](verification/source-tests-p05.json) and
[fifth schema result](verification/schema-validation-05.json).
The fourteen-day retention and every runtime/permission/NO_GO value are unchanged.
The earlier fourteen-day receipts remain historical byte-specific results.

The only local exception rationale remains the safe CLI privacy boundary:
ordinary library exceptions must not echo rejected inputs or raw diagnostics.
No CFN check or global lint setting is suppressed. This source/schema
pass does not clear alias-mutation, catalogue/entrypoint, actual issuer, deadline
or cost blockers. No cloud resource, SDK operation, native flow or paid work ran.

## Required real acceptance still open

Before any execution: parent cost GO and exact approved synthetic scope;
owner/MFA/account/region inventory; execution role and effective boundary review;
artifact provenance/version/digest and real no-arg composition; DAT-001 catalogue
inventory plus agreed private format, read-only access and atomic ready publication;
pool/server policy compatibility; reviewed staged change sets and real propagation;
configured issuer allow/deny/malformed/forged-client cases; full deadline and retries;
retention/replacement/recovery/cleanup/cost readback and native-client acceptance.
Neither this packet nor a passing offline check closes #322 or #299.

[Cognito trigger lifecycle and qualified aliases](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-working-with-lambda-triggers.html)
and [pre-sign-up semantics](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-pre-sign-up.html)
remain provider contract references, not evidence of execution here.
