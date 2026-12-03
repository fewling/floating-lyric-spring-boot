"""Narrow source invariants for the reviewed bootstrap, not an IAM simulator."""

ARTIFACT_PREFIX = {"Fn::Sub": "${ArtifactBucket.Arn}/artifacts/sha256/*"}
PROVIDER = {"Fn::If": ["CreateGitHubOidcProvider", {"Ref": "GitHubOidcProvider"},
                        {"Ref": "ExistingGitHubOidcProviderArn"}]}
PARAMETERS = {"GitHubRepository", "GitHubEnvironment", "OidcProviderMode",
              "ExistingGitHubOidcProviderArn", "SecretSupplyPrincipalArn", "PermissionsBoundaryArn"}


def reject_template_controls(value):
    pending = [value]
    while pending:
        item = pending.pop()
        if isinstance(item, dict):
            if "cfn-lint" in item:
                raise ValueError("Template-controlled linter configuration is not accepted")
            pending.extend(item.keys())
            pending.extend(item.values())
        elif isinstance(item, list):
            pending.extend(item)
        elif isinstance(item, str) and "{{resolve:" in item:
            raise ValueError("Dynamic references are not permitted bootstrap source")


def require_literal_text(value):
    if not isinstance(value, str):
        raise ValueError("Reviewed metadata labels must be literal text")


def statements(document):
    if document.get("Version") != "2012-10-17" or set(document) != {"Version", "Statement"}:
        raise ValueError("An explicit IAM policy document is required")
    if not isinstance(document["Statement"], list):
        raise ValueError("Policy statements must be explicit")
    for row in document["Statement"]:
        if "Sid" in row:
            require_literal_text(row["Sid"])
    return [{key: item for key, item in row.items() if key != "Sid"} for row in document["Statement"]]


def require_supported(value):
    if set(value) - {"AWSTemplateFormatVersion", "Description", "Metadata", "Parameters", "Rules", "Conditions", "Resources", "Outputs"}:
        raise ValueError("Transforms and unreviewed template extensions are not bootstrap scope")
    types = {"GitHubOidcProvider": "AWS::IAM::OIDCProvider", "ArtifactBucket": "AWS::S3::Bucket",
             "ArtifactBucketPolicy": "AWS::S3::BucketPolicy", "BootstrapSecret": "AWS::SecretsManager::Secret",
             "ArtifactPublisherRole": "AWS::IAM::Role", "SecretSupplyRole": "AWS::IAM::Role", "SecretReaderRole": "AWS::IAM::Role"}
    if set(value["Resources"]) != set(types) or any(value["Resources"][name].get("Type") != kind for name, kind in types.items()):
        raise ValueError("Only the seven reviewed bootstrap resources are supported")
    if any("Condition" in resource for name, resource in value["Resources"].items() if name != "GitHubOidcProvider"):
        raise ValueError("Only provider creation may be conditional")
    parameters = value["Parameters"]
    if set(parameters) != PARAMETERS or any(item.get("Type") != "String" for item in parameters.values()):
        raise ValueError("Only reviewed non-secret bootstrap inputs are supported")
    for name, item in parameters.items():
        if name == "ExistingGitHubOidcProviderArn":
            if item.get("Default") != "":
                raise ValueError("Provider selection must be explicit")
        elif "Default" in item:
            raise ValueError("Owner-supplied inputs must not be invented")
    secret = value["Resources"]["BootstrapSecret"]["Properties"]
    if set(secret) - {"Description"}:
        raise ValueError("Secret values and generation are not bootstrap source inputs")
    if "Description" in secret:
        require_literal_text(secret["Description"])
    outputs = {
        "ArtifactBucketName": {"Ref": "ArtifactBucket"},
        "ArtifactBucketArn": {"Fn::GetAtt": ["ArtifactBucket", "Arn"]},
        "GitHubOidcProviderArn": PROVIDER,
        "ArtifactPublisherRoleArn": {"Fn::GetAtt": ["ArtifactPublisherRole", "Arn"]},
        "BootstrapSecretArn": {"Ref": "BootstrapSecret"},
        "SecretSupplyRoleArn": {"Fn::GetAtt": ["SecretSupplyRole", "Arn"]},
        "SecretReaderRoleArn": {"Fn::GetAtt": ["SecretReaderRole", "Arn"]},
    }
    if set(value["Outputs"]) != set(outputs) or any(
        value["Outputs"][name].get("Value") != expected or
        set(value["Outputs"][name]) - {"Value", "Description"} for name, expected in outputs.items()
    ):
        raise ValueError("Only reviewed resource identifiers may be output")
    for name in ("ArtifactBucketPolicy", "GitHubOidcProvider", "ArtifactBucket", "BootstrapSecret"):
        resource = value["Resources"][name]
        if resource.get("DeletionPolicy") != "Retain" or resource.get("UpdateReplacePolicy") != "Retain":
            raise ValueError("Deletion and replacement must retain state")
    properties = value["Resources"]["ArtifactBucket"]["Properties"]
    if set(properties) != {"PublicAccessBlockConfiguration", "VersioningConfiguration", "BucketEncryption", "OwnershipControls"}:
        raise ValueError("Unreviewed artifact-bucket behavior is outside this bootstrap")
    block = properties["PublicAccessBlockConfiguration"]
    names = ("BlockPublicAcls", "BlockPublicPolicy", "IgnorePublicAcls", "RestrictPublicBuckets")
    if any(block.get(name) is not True for name in names):
        raise ValueError("Public artifact storage is outside the reviewed scope")
    if properties.get("VersioningConfiguration") != {"Status": "Enabled"}:
        raise ValueError("Artifact versioning is required")
    if properties.get("BucketEncryption") != {"ServerSideEncryptionConfiguration": [
        {"ServerSideEncryptionByDefault": {"SSEAlgorithm": "AES256"}}
    ]}:
        raise ValueError("The reviewed artifact encryption is required")
    if properties.get("OwnershipControls") != {"Rules": [{"ObjectOwnership": "BucketOwnerEnforced"}]}:
        raise ValueError("Bucket owner enforced ownership is required")
    if "LifecycleConfiguration" in properties:
        raise ValueError("Automatic artifact deletion is outside this bootstrap")
    policy = value["Resources"]["ArtifactBucketPolicy"]["Properties"]
    expected = [
        {"Effect": "Deny", "Principal": "*", "Action": "s3:*",
         "Resource": [{"Fn::GetAtt": ["ArtifactBucket", "Arn"]}, {"Fn::Sub": "${ArtifactBucket.Arn}/*"}],
         "Condition": {"Bool": {"aws:SecureTransport": "false"}}},
        {"Effect": "Deny", "Principal": "*", "Action": "s3:PutObject", "Resource": ARTIFACT_PREFIX,
         "Condition": {"Null": {"s3:if-none-match": "true"}}},
    ]
    if policy.get("Bucket") != {"Ref": "ArtifactBucket"} or statements(policy["PolicyDocument"]) != expected:
        raise ValueError("Artifact transport and conditional-write controls must remain intact")
    patterns = {
        "GitHubRepository": "^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$",
        "GitHubEnvironment": "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$",
        "ExistingGitHubOidcProviderArn": "^$|^arn:aws:iam::[0-9]{12}:oidc-provider/token[.]actions[.]githubusercontent[.]com$",
        "SecretSupplyPrincipalArn": "^arn:aws:iam::[0-9]{12}:role/[A-Za-z0-9_+=,.@-]+(/[A-Za-z0-9_+=,.@-]+)*$",
        "PermissionsBoundaryArn": "^arn:aws:iam::[0-9]{12}:policy/[A-Za-z0-9_+=,.@-]+(/[A-Za-z0-9_+=,.@-]+)*$",
    }
    if any(parameters[name].get("AllowedPattern") != expected for name, expected in patterns.items()):
        raise ValueError("Only explicit bounded bootstrap identities are supported")
    if parameters["OidcProviderMode"].get("AllowedValues") != ["create", "existing"]:
        raise ValueError("OIDC selection must be explicit")
    create = {"Fn::Equals": [{"Ref": "OidcProviderMode"}, "create"]}
    existing = {"Fn::Equals": [{"Ref": "OidcProviderMode"}, "existing"]}
    empty_arn = {"Fn::Equals": [{"Ref": "ExistingGitHubOidcProviderArn"}, ""]}
    if value["Conditions"] != {"CreateGitHubOidcProvider": create}:
        raise ValueError("OIDC composition must not infer provider creation")
    expected_rules = {
        "ExistingProviderRequired": (existing, {"Fn::Not": [empty_arn]}),
        "CreatedProviderHasNoExistingArn": (create, empty_arn),
    }
    if set(value["Rules"]) != set(expected_rules):
        raise ValueError("Provider mode rules are required")
    for name, (condition, assertion) in expected_rules.items():
        rule = value["Rules"][name]
        assertions = rule.get("Assertions")
        if rule.get("RuleCondition") != condition or not isinstance(assertions, list) or len(assertions) != 1 or assertions[0].get("Assert") != assertion:
            raise ValueError("Ambiguous provider mode is not accepted")
    provider = value["Resources"]["GitHubOidcProvider"]
    if provider.get("Condition") != "CreateGitHubOidcProvider" or provider.get("Properties") != {
        "Url": "https://token.actions.githubusercontent.com", "ClientIdList": ["sts.amazonaws.com"]
    }:
        raise ValueError("Only the reviewed GitHub OIDC provider is supported")
    trust = value["Resources"]["ArtifactPublisherRole"]["Properties"]["AssumeRolePolicyDocument"]
    if statements(trust) != [{"Effect": "Allow", "Principal": {"Federated": PROVIDER},
                              "Action": "sts:AssumeRoleWithWebIdentity", "Condition": {"StringEquals": {
                                  "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
                                  "token.actions.githubusercontent.com:sub": {"Fn::Sub": "repo:${GitHubRepository}:environment:${GitHubEnvironment}"}}}}]:
        raise ValueError("Only exact protected-environment OIDC trust is supported")
    expected_policies = {
        "ArtifactPublisherRole": [
            {"Effect": "Allow", "Action": "s3:PutObject", "Resource": ARTIFACT_PREFIX,
             "Condition": {"Null": {"s3:if-none-match": "false"}}},
            {"Effect": "Allow", "Action": ["s3:GetObject", "s3:GetObjectVersion"], "Resource": ARTIFACT_PREFIX},
        ],
        "SecretSupplyRole": [{"Effect": "Allow", "Action": ["secretsmanager:PutSecretValue",
                               "secretsmanager:UpdateSecretVersionStage", "secretsmanager:DescribeSecret",
                               "secretsmanager:ListSecretVersionIds"], "Resource": {"Ref": "BootstrapSecret"}}],
        "SecretReaderRole": [{"Effect": "Allow", "Action": ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"],
                               "Resource": {"Ref": "BootstrapSecret"}}],
    }
    for name, expected in expected_policies.items():
        properties = value["Resources"][name]["Properties"]
        if set(properties) != {"PermissionsBoundary", "AssumeRolePolicyDocument", "Policies"} or properties["PermissionsBoundary"] != {"Ref": "PermissionsBoundaryArn"}:
            raise ValueError("Every role requires the reviewed boundary and scoped inline policy")
        policies = properties["Policies"]
        if not isinstance(policies, list) or len(policies) != 1 or set(policies[0]) != {"PolicyName", "PolicyDocument"} or statements(policies[0]["PolicyDocument"]) != expected:
            raise ValueError("Unreviewed role privileges are not accepted")
        require_literal_text(policies[0]["PolicyName"])
    supply = value["Resources"]["SecretSupplyRole"]["Properties"]["AssumeRolePolicyDocument"]
    reader = value["Resources"]["SecretReaderRole"]["Properties"]["AssumeRolePolicyDocument"]
    if statements(supply) != [{"Effect": "Allow", "Principal": {"AWS": {"Ref": "SecretSupplyPrincipalArn"}}, "Action": "sts:AssumeRole"}]:
        raise ValueError("Only the supplied owner role may supply secret versions")
    if statements(reader) != [{"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]:
        raise ValueError("Only the reviewed Lambda trust is supported")
