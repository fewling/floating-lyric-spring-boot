# Offline bootstrap source validation

This command checks the narrow [bootstrap source profile](../../infra/bootstrap/scope.md)
for #299/#315. It creates no AWS resources, requests no credentials and has no
deploy/change-set/secret-value operation. Successful validation always reports
`deployment_authorized: false`; it is not a cost-GO artifact or permission to run
a hosted job. Final owner review and actual cloud acceptance remain pending.

## Prepare the isolated locked tool

From this repository root, use Git, uv and Python 3.14:

```powershell
uv sync --project tools/bootstrap_validation --locked --python 3.14 --link-mode copy
```

The tool project pins `cfn-lint==1.61.0` and locks its transitive dependencies in
`uv.lock`. Initial installation may download packages from public PyPI. It does
not install/configure the AWS CLI or change the JVM, Flutter, generated SDK or
the OpenAPI configuration-artifact tool's environment. Final commands below
use the already prepared environment, frozen/offline with no synchronization.

## Validate exact source bytes

```powershell
uv run --project tools/bootstrap_validation --frozen --offline --no-sync `
  python tools/bootstrap_validation/verify_bootstrap.py validate `
  --template infra/bootstrap/template.json --output '<new-receipt-file>'
if ($LASTEXITCODE -ne 0) { throw 'Bootstrap source validation failed.' }
```

`--output` is optional. Its parent directory must exist; the named file must
not exist. Evidence is never overwritten, including on repeated validation.
The command emits one JSON result on stdout, and writes the identical JSON to
the requested new file. It identifies the original template SHA-256/byte count,
`cfn_lint_version`, fixed validation region `us-east-1`, diagnostic counts/IDs,
`network_attempts: 0`, `scope: offline-source-validation`, and the false deployment
authorization. It does not invent a Git revision for modified worktree bytes.

Validation/argument/output failures exit 1 with safe JSON and a false deployment
authorization. Argument values, template values, diagnostic messages and source
snippets are not echoed. The parser accepts only the exact documented arguments;
there are no deploy/execute/secret-value flags. Normal `--help` prints usage.

## What is checked

- Strict UTF-8 JSON, duplicate-key/non-finite-literal/trailing-data rejection and
  a 1 MiB source input cap. Other CloudFormation limits may reject a smaller file.
- Actual pinned `cfn-lint` against installed local schemas for `us-east-1`, with
  all non-experimental error/warning/informational checks included and mandatory.
  The API call is the single authority for these fixed check settings. The
  source-owned empty `cfnlint-config.json` only avoids inheriting a caller's
  lint file; it does not duplicate those settings.
  Embedded `cfn-lint` control directives are rejected before library evaluation:
  they cannot supply ignore lists, schema overrides or custom rule-loading paths.
- CloudFormation dynamic-reference markers (`{{resolve:`) are rejected in
  decoded template strings before library evaluation. Secret descriptions,
  inline policy names and statement Sids must be literal text, preventing
  intrinsic functions from assembling a reference in exposed metadata labels.
  Normal reviewed ARN/reference intrinsics remain supported. This is a narrow
  source-profile check, not a secret resolver or a general DLP scanner.
- The seven reviewed native resources and explicit OIDC creation/reuse rules,
  private/versioned/AES256/bucket-owner-enforced storage, retained data/provider/
  bucket-policy resources, TLS and conditional publication, empty native secret,
  metadata-only outputs and six externally supplied non-secret parameters.
- Exact repository/environment/audience OIDC trust, required role boundaries,
  artifact-only publishing, owner-only secret supply and Lambda-only scoped
  retrieval. Extra policies, managed-policy attachments, trust statements,
  resources, transforms or conditional removal of the non-provider bootstrap
  are rejected. Only provider creation is conditional; outputs remain available.

The source-policy checks deliberately cover a closed reviewed profile. They are
not a general IAM policy equivalence checker or an IAM/S3 permission simulator.
Semantically equivalent rewrites may require an explicit profile/test update and
review. Do not treat static rejection tests as proof of actual cloud denial.

During Python linter import/evaluation, socket connection/datagram and DNS resolver
entry points are denied and attempts counted. Any attempt makes validation fail,
including when a library catches the denial and returns a fallback result.
This is an in-process guard, not an OS sandbox for arbitrary native/untrusted
Python code; embedded linter plugins are consequently not accepted.

## Exercise the public command

```powershell
uv run --project tools/bootstrap_validation --frozen --offline --no-sync `
  python -m unittest discover -s tools/bootstrap_validation/tests -v
uv run --project tools/bootstrap_validation --frozen --offline --no-sync `
  python -m py_compile tools/bootstrap_validation/verify_bootstrap.py `
  tools/bootstrap_validation/source_policy.py tools/bootstrap_validation/offline_network.py `
  tools/bootstrap_validation/tests/test_cli.py
```

Tests invoke the real command and real linter using private temporary source
copies. Invalid CFN properties produce actual linter diagnostic identities;
policy-negative fixtures, validation recovery and no-overwrite behavior are
separate checks. The caught-network fault-injection test wraps the real linter
and substitutes a sentinel OS resolver: it exercises guard interception without
performing DNS/network access or fabricating provider responses.

No test here establishes an AWS account, protected GitHub environment, MFA,
effective permissions boundary, cost ceiling, change set, resource recreation,
secret retrieval/rotation, retention/replacement/restore behavior, hosted CI,
Android flow or production readiness. Those #315/#299 acceptance gates remain
explicitly unfulfilled.
