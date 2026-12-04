# Offline bootstrap foundation (#299 / #315)

Draft source only, final owner review pending. Spring owns direct CloudFormation
templates under ARC-007. This slice creates no AWS resources and runs no hosted
workflow. There is no valid GATE-COST GO or established owner account/identity.
Successful lint is never execution authorization.

## Source-owned interfaces

- `infra/bootstrap/template.json`: native CloudFormation, initial `us-east-1`.
- `tools/bootstrap_validation/verify_bootstrap.py validate --template <path>`:
  strict JSON parsing, pinned offline `cfn-lint` and narrow source invariants.
  Optional `--output <new-file>` retains the result without overwriting evidence.
- `scripts/verify-bootstrap.ps1`: root-owned reusable wrapper for the locked
  offline command and public CLI tests. It has no deploy/change-set operation.

Validation outputs source SHA-256/byte count, tool version, region, diagnostic
IDs/counts and `deployment_authorized: false`. It does not echo template values,
secret values or raw provider diagnostics. The result is source-validation
evidence, not an AWS change set or approved cost-GO artifact. Unsupported commands
and arguments are rejected without echoing their values.

## Template decisions

Seven narrowly scoped resources, with no new application, API, database, VPC,
customer-managed KMS key or IAM deployment administrator:

1. Conditional native GitHub OIDC provider, HTTPS issuer
   `token.actions.githubusercontent.com`, audience `sts.amazonaws.com`.
2. Private versioned S3 artifact bucket: AES256 default encryption, all public
   access blocks, bucket-owner-enforced ownership, no automatic version deletion.
3. Bucket policy denies insecure transport and object writes to
   `artifacts/sha256/*` without `If-None-Match`. The supported publication design
   is single `PutObject` with `If-None-Match: *`, not an unreviewed multipart/copy
   publication recipe. Versioning alone is not overwrite prevention.
4. Native empty Secrets Manager secret: neither `SecretString` nor
   `GenerateSecretString`, no value-bearing parameters/outputs. Use its default
   AWS-managed Secrets Manager encryption key; no customer-managed key is created.
5. GitHub artifact publisher role: only conditional object publication and scoped
   object/version readback under that prefix, no secret/IAM/CFN/deploy/activation
   writes. Exact audience and repository/environment subject in OIDC trust.
6. Secret supply role: trusted only by an explicit external owner IAM role ARN;
   scoped secret put/version-stage/metadata operations, no GitHub trust or secret
   value-read permission.
7. Future Lambda secret reader role: standard Lambda service trust and only this
   secret's retrieval/metadata permissions. No workload or PassRole grant is made.

The source profile accepts only literal descriptive labels. Secret descriptions,
inline policy names and statement IDs cannot use intrinsic expressions; dynamic
references are outside this bootstrap's source contract, including in text or
intrinsic-string forms. This prevents a later deployment from turning a secret
value into ordinary descriptive metadata. These checks are not a general
plaintext-secret detector or a dynamic-reference resolver.

All three roles require an externally supplied permissions-boundary ARN and use
auto-generated physical names. OIDC mode `create` or `existing` is explicitly
selected, with CFN rules preventing ambiguous mode/ARN combinations; no missing
ARN silently creates a provider. A newly created provider, artifact bucket,
bucket policy and secret retain deletion/replacement state. Retention is not
backup or free storage. The role policies do not grant routine data deletion.

Required supplied parameters: GitHub repository, protected environment, OIDC
mode, existing-provider ARN when selected, owner secret-supply role ARN and
permissions-boundary ARN. None asserts that those resources/protections exist.
The existing owner account/MFA/operator and initial CFN execution role remain
external prerequisites. Actual environment branch protection, trust, boundary,
same-account identity, service availability and KMS behavior require later live
readback under the approved execution scope.

## Verification seams and limits

Use the real CLI for valid source, cfn-lint rejection of invalid CFN properties,
and rejection/recovery for public/unversioned/unencrypted storage, missing
retention/TLS/conditional-write safeguards, value-bearing secret definitions,
wildcard OIDC trust, missing boundaries and privilege expansion. Reject duplicate
JSON keys and non-finite/ambiguous source. Lint uses installed local schemas;
network/DNS attempts inside the Python validation path are denied. Bootstrap
tool dependency installation may fetch public PyPI packages; final checks run
frozen/offline and do not use AWS credentials.

These are source invariants and static schema validation, not an IAM simulator,
proof of effective cloud permissions or an S3/Secrets Manager integration test.
Required later: valid cost GO/concrete execution approval, owner/MFA/bootstrap
identity verification, reviewed execution role and change set, actual recreation
and resource/policy readback, immutable private upload, controlled secret value
supply/retrieval/rotation, retention/replacement/cleanup drills and cost meters.

## Primary references

- [Empty native secret](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-secretsmanager-secret.html).
- [Native OIDC provider](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-oidcprovider.html).
- [GitHub OIDC on AWS](https://docs.github.com/en/actions/how-tos/secure-your-work/security-harden-deployments/oidc-in-aws).
- [S3 conditional-write enforcement](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes-enforce.html).
- [AWS cfn-lint validation scope](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-lint.html).
