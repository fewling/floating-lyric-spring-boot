"""Closed identity workload source profile, not an IAM/CloudFormation simulator."""
import re

PHASES = ["bootstrap-admin-only", "attach-admin-only", "public-reviewed"]
CASE_POLICIES = ["CASE_SENSITIVE_CANDIDATE", "CASE_INSENSITIVE_CANDIDATE"]
DIGEST_PATTERN = "^$|^[a-f0-9]{64}$"
ALIAS_PATTERN = "^$|^arn:aws:lambda:us-east-1:[0-9]{12}:function:[A-Za-z0-9_-]{1,64}:guard$"
POOL_PATTERN = "^us-east-1_[A-Za-z0-9]{1,55}$"
CLIENT_PATTERN = "^[A-Za-z0-9_+]{1,128}$"
GUARD_PATTERNS = {
    "PermissionsBoundaryArn": "^arn:aws:iam::[0-9]{12}:policy/[A-Za-z0-9_+=,.@-]+(/[A-Za-z0-9_+=,.@-]+)*$",
    "ExpectedUserPoolId": POOL_PATTERN,
    "ExpectedPublicClientId": CLIENT_PATTERN,
    "ArtifactBucketName": "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$",
    "ArtifactObjectKey": "^artifacts/sha256/[a-f0-9]{64}/[A-Za-z0-9._/-]+[.]zip$",
    "ArtifactObjectVersion": "^[A-Za-z0-9+/=._-]{1,1024}$",
    "ArtifactCodeSha256Base64": "^[A-Za-z0-9+/]{43}=$",
    "ArtifactHandler": r"^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+(::[A-Za-z_$][A-Za-z0-9_$]*)?$",
}
POOL_PARAMETERS = {
    "Phase": {"AllowedValues": PHASES},
    "CandidateCasePolicy": {"AllowedValues": CASE_POLICIES},
    "GuardAliasArn": {"AllowedPattern": ALIAS_PATTERN},
    "ReadinessReviewSha256": {"AllowedPattern": DIGEST_PATTERN, "Default": ""},
    "CanonicalizationReviewSha256": {"AllowedPattern": DIGEST_PATTERN, "Default": ""},
}


def ref(name):
    return {"Ref": name}


def att(name, attribute="Arn"):
    return {"Fn::GetAtt": [name, attribute]}


def equals(left, right):
    return {"Fn::Equals": [left, right]}


def negate(value):
    return {"Fn::Not": [value]}


def check(condition, message):
    if not condition:
        raise ValueError(message)


def same_json(actual, expected):
    """JSON booleans are not numeric zero/one in this closed source contract."""
    if type(actual) is not type(expected):
        return False
    if isinstance(actual, dict):
        return set(actual) == set(expected) and all(same_json(actual[key], expected[key]) for key in actual)
    if isinstance(actual, list):
        return len(actual) == len(expected) and all(same_json(left, right) for left, right in zip(actual, expected))
    return actual == expected


def walk(value):
    yield value
    if isinstance(value, dict):
        for child in value.values():
            yield from walk(child)
    elif isinstance(value, list):
        for child in value:
            yield from walk(child)


def require_acyclic(template):
    """Inspect resource edges only; parameter literals do not create stack backedges."""
    resources = template["Resources"]
    edges = {name: set() for name in resources}
    for name, resource in resources.items():
        dependencies = resource.get("DependsOn", [])
        dependencies = [dependencies] if isinstance(dependencies, str) else dependencies
        edges[name].update(dependencies)
        for item in walk(resource):
            if not isinstance(item, dict):
                continue
            if "Ref" in item and item["Ref"] in resources:
                edges[name].add(item["Ref"])
            if "Fn::GetAtt" in item:
                target = item["Fn::GetAtt"]
                edges[name].add(target[0] if isinstance(target, list) else target.split(".")[0])
            if "Fn::Sub" in item:
                expression = item["Fn::Sub"]
                expression = expression[0] if isinstance(expression, list) else expression
                for symbol in re.findall(r"\$\{([^!}]+)\}", expression):
                    target = symbol.split(".")[0]
                    if target in resources:
                        edges[name].add(target)
    visited, pending = set(), set()

    def visit(name):
        check(name in resources, "Unknown resource dependency")
        check(name not in pending, "Resource dependency cycle")
        if name in visited:
            return
        pending.add(name)
        for dependency in edges[name]:
            visit(dependency)
        pending.remove(name)
        visited.add(name)

    for name in edges:
        visit(name)


def require_parameters(actual, expected):
    check(set(actual) == set(expected), "Unexpected parameter contract")
    for name, fields in expected.items():
        parameter = actual[name]
        check(set(parameter) == {"Type", "Description", *fields}, "Hidden parameter default or constraint")
        check(parameter["Type"] == "String" and isinstance(parameter["Description"], str),
              "Only literal non-secret input descriptions are supported")
        check(all(same_json(parameter[key], value) for key, value in fields.items()), "Weakened parameter constraint")


def require_rules(actual, expected):
    check(set(actual) == set(expected), "Required activation/artifact rule missing")
    for name, rule in expected.items():
        item = actual[name]
        check(set(item) == set(rule), "Unsupported activation rule shape")
        if "RuleCondition" in rule:
            check(same_json(item["RuleCondition"], rule["RuleCondition"]), "Activation condition weakened")
        assertions = item["Assertions"]
        check(len(assertions) == len(rule["Assertions"]), "Required activation assertion missing")
        for assertion, expression in zip(assertions, rule["Assertions"], strict=True):
            check(set(assertion) == {"Assert", "AssertDescription"}, "Unsupported activation assertion")
            check(isinstance(assertion["AssertDescription"], str) and same_json(assertion["Assert"], expression),
                  "Activation assertion weakened")


def require_common(template, scope, resources, extra_sections=()):
    check(set(template) == {"AWSTemplateFormatVersion", "Description", "Metadata", "Parameters",
                            "Rules", "Resources", "Outputs", *extra_sections}, "Unsupported template extension")
    check(template["AWSTemplateFormatVersion"] == "2010-09-09", "Native template version required")
    check(isinstance(template["Description"], str), "Literal description required")
    metadata = {
        "Scope": scope, "InitialRegion": "us-east-1", "CostGate": "NO_GO",
        "ExecutionAuthorization": "NOT_ESTABLISHED",
        "PublicActivationAdmission": "NO_GO_ALIAS_MUTATION_UNRESOLVED",
        "ParentIssue": "https://github.com/fewling/flutter-floating-lyric/issues/299",
        "SliceIssue": "https://github.com/fewling/flutter-floating-lyric/issues/322",
    }
    if scope == "identity-pool-staged":
        metadata["CandidateCanonicalizationOnly"] = True
    else:
        metadata["PhysicalCatalogueComposition"] = "BLOCKED_DAT_001"
    check(same_json(template["Metadata"], {"AWS299": metadata}), "Source cannot claim readiness or cost authority")
    check(set(template["Resources"]) == set(resources), "Unexpected identity workload resource")
    for name, kind in resources.items():
        resource = template["Resources"][name]
        check(set(resource) == {"Type", "DeletionPolicy", "UpdateReplacePolicy", "Properties"},
              "Required resources cannot be conditional, inline code or unreviewed extensions")
        check(resource["Type"] == kind, "Unexpected resource type")
        check(resource["DeletionPolicy"] == resource["UpdateReplacePolicy"] == "Retain",
              "Identity resources must retain deletion/replacement state")
    for item in walk(template):
        if isinstance(item, dict):
            check(not ({"Fn::ImportValue", "Transform", "cfn-lint"} & set(item)),
                  "Cross-stack imports, transforms and linter controls are unsupported")
        elif isinstance(item, str):
            check("{{resolve:" not in item, "Dynamic secret references are unsupported")
    require_acyclic(template)


def require_outputs(actual, expected):
    check(same_json(actual, {name: {"Value": value} for name, value in expected.items()}),
          "Only exact non-exported resource/configuration identifiers may be output")


def require_pool(template):
    require_common(template, "identity-pool-staged", {
        "IdentityPool": "AWS::Cognito::UserPool", "IdentityPublicClient": "AWS::Cognito::UserPoolClient",
    }, ("Conditions",))
    require_parameters(template["Parameters"], POOL_PARAMETERS)
    phase, alias = ref("Phase"), ref("GuardAliasArn")
    attached = negate(equals(phase, "bootstrap-admin-only"))
    public = equals(phase, "public-reviewed")
    require_rules(template["Rules"], {
        "BootstrapHasNoHook": {"RuleCondition": equals(phase, "bootstrap-admin-only"),
                               "Assertions": [equals(alias, "")]},
        "AttachedPhasesRequireGuard": {"RuleCondition": attached,
                                      "Assertions": [negate(equals(alias, ""))]},
        "PublicRequiresReadinessReviews": {"RuleCondition": public, "Assertions": [{"Fn::And": [
            negate(equals(ref("ReadinessReviewSha256"), "")),
            negate(equals(ref("CanonicalizationReviewSha256"), "")),
        ]}]},
    })
    check(same_json(template["Conditions"], {
        "AttachGuard": attached, "PublicSignupEnabled": public,
        "CandidateCaseSensitive": equals(ref("CandidateCasePolicy"), "CASE_SENSITIVE_CANDIDATE"),
    }), "Pool/guard phase conditions weakened")
    check(same_json(template["Resources"]["IdentityPool"]["Properties"], {
        "UserPoolTier": "LITE", "DeletionProtection": "ACTIVE",
        "AdminCreateUserConfig": {"AllowAdminCreateUserOnly": {"Fn::If": ["PublicSignupEnabled", False, True]}},
        "UsernameAttributes": ["email"],
        "UsernameConfiguration": {"CaseSensitive": {"Fn::If": ["CandidateCaseSensitive", True, False]}},
        "AutoVerifiedAttributes": ["email"],
        "LambdaConfig": {"Fn::If": ["AttachGuard", {"PreSignUp": alias}, ref("AWS::NoValue")]},
    }), "Public signup must remain phase-bound and guarded, with an explicit candidate case policy")
    check(same_json(template["Resources"]["IdentityPublicClient"]["Properties"], {
        "UserPoolId": ref("IdentityPool"), "GenerateSecret": False,
        "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"],
        "SupportedIdentityProviders": ["COGNITO"], "AllowedOAuthFlowsUserPoolClient": False,
        "PreventUserExistenceErrors": "ENABLED", "EnableTokenRevocation": True,
        "ReadAttributes": ["email", "email_verified"], "WriteAttributes": ["email"],
    }), "Only the public no-secret password/refresh client without OAuth or external IdPs is supported")
    require_outputs(template["Outputs"], {
        "UserPoolId": ref("IdentityPool"), "UserPoolArn": att("IdentityPool"),
        "PublicClientId": ref("IdentityPublicClient"), "Phase": phase,
        "CandidateCasePolicy": ref("CandidateCasePolicy"), "GuardAliasArn": alias,
    })


def require_guard(template):
    require_common(template, "identity-guard-candidate", {
        "IdentityGuardLogGroup": "AWS::Logs::LogGroup", "IdentityGuardRole": "AWS::IAM::Role",
        "IdentityGuard": "AWS::Lambda::Function", "IdentityGuardVersion": "AWS::Lambda::Version",
        "IdentityGuardAlias": "AWS::Lambda::Alias", "CognitoPreSignUpPermission": "AWS::Lambda::Permission",
    })
    require_parameters(template["Parameters"], {
        name: {"AllowedPattern": pattern} for name, pattern in GUARD_PATTERNS.items()
    })
    require_rules(template["Rules"], {"VersionedArtifactRequired": {
        "Assertions": [negate(equals(ref("ArtifactObjectVersion"), "null"))],
    }})
    properties = {name: item["Properties"] for name, item in template["Resources"].items()}
    check(same_json(properties["IdentityGuardLogGroup"], {"RetentionInDays": 14}), "Bounded retained log group required")
    check(same_json(properties["IdentityGuardRole"], {
        "PermissionsBoundary": ref("PermissionsBoundaryArn"),
        "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
            "Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole",
        }]},
        "Policies": [{"PolicyName": "IdentityGuardLogsOnly", "PolicyDocument": {
            "Version": "2012-10-17", "Statement": [{
                "Effect": "Allow", "Action": ["logs:CreateLogStream", "logs:PutLogEvents"],
                "Resource": att("IdentityGuardLogGroup"),
                "Condition": {"Bool": {"aws:SecureTransport": "true"}},
            }],
        }}],
    }), "Only scoped logging is allowed until DAT-001 catalogue/access review; no wildcard or catalogue grant")
    check(same_json(properties["IdentityGuard"], {
        "Runtime": "java25", "SnapStart": {"ApplyOn": "None"},
        "Architectures": ["x86_64"], "Handler": ref("ArtifactHandler"),
        "Role": att("IdentityGuardRole"), "Code": {
            "S3Bucket": ref("ArtifactBucketName"), "S3Key": ref("ArtifactObjectKey"),
            "S3ObjectVersion": ref("ArtifactObjectVersion"),
        },
        "MemorySize": 256, "Timeout": 4, "ReservedConcurrentExecutions": 1,
        "LoggingConfig": {"LogFormat": "JSON", "ApplicationLogLevel": "WARN", "SystemLogLevel": "WARN",
                          "LogGroup": ref("IdentityGuardLogGroup")},
        "Environment": {"Variables": {
            "IDENTITY_EXPECTED_USER_POOL_ID": ref("ExpectedUserPoolId"),
            "IDENTITY_EXPECTED_PUBLIC_CLIENT_ID": ref("ExpectedPublicClientId"),
        }},
    }), "Guard artifact, trusted IDs, bounded runtime and explicit logging must remain bound")
    version = properties["IdentityGuardVersion"]
    check(set(version) == {"FunctionName", "CodeSha256", "Description"}
          and version["FunctionName"] == ref("IdentityGuard")
          and version["CodeSha256"] == ref("ArtifactCodeSha256Base64")
          and isinstance(version["Description"], str), "Immutable digest-bound version required")
    check(same_json(properties["IdentityGuardAlias"], {
        "FunctionName": ref("IdentityGuard"), "FunctionVersion": att("IdentityGuardVersion", "Version"), "Name": "guard",
    }), "Hook must target a stable qualified version alias, never LATEST")
    check(same_json(properties["CognitoPreSignUpPermission"], {
        "Action": "lambda:InvokeFunction", "FunctionName": ref("IdentityGuardAlias"),
        "Principal": "cognito-idp.amazonaws.com",
        "SourceArn": {"Fn::Sub": "arn:${AWS::Partition}:cognito-idp:${AWS::Region}:${AWS::AccountId}:userpool/${ExpectedUserPoolId}"},
        "SourceAccount": ref("AWS::AccountId"),
    }), "Cognito invoke must be alias-, pool-, region- and account-scoped")
    require_outputs(template["Outputs"], {
        "GuardAliasArn": ref("IdentityGuardAlias"), "GuardVersion": att("IdentityGuardVersion", "Version"),
        "ExpectedUserPoolId": ref("ExpectedUserPoolId"), "ExpectedPublicClientId": ref("ExpectedPublicClientId"),
    })


def require_supported(pool, guard):
    require_pool(pool)
    require_guard(guard)


def evaluate_review_expression(value, parameters, conditions=None):
    """Evaluate only this profile's review truth-table subset; not a CFN engine."""
    if not isinstance(value, dict):
        return value
    if "Ref" in value:
        return parameters[value["Ref"]]
    if "Fn::Equals" in value:
        left, right = value["Fn::Equals"]
        return evaluate_review_expression(left, parameters) == evaluate_review_expression(right, parameters)
    if "Fn::Not" in value:
        return not evaluate_review_expression(value["Fn::Not"][0], parameters)
    if "Fn::And" in value:
        return all(evaluate_review_expression(item, parameters) for item in value["Fn::And"])
    if "Fn::If" in value:
        condition, yes, no = value["Fn::If"]
        selected = evaluate_review_expression(conditions[condition], parameters)
        return evaluate_review_expression(yes if selected else no, parameters, conditions)
    raise ValueError("Unsupported review expression")


def require_pool_values(parameters):
    check(set(parameters) == set(POOL_PARAMETERS), "Exact phase parameter values required")
    for name, constraint in POOL_PARAMETERS.items():
        value = parameters[name]
        check(isinstance(value, str), "Exact string parameter required")
        if "AllowedValues" in constraint:
            check(value in constraint["AllowedValues"], "Unsupported phase/case candidate")
        else:
            check(re.fullmatch(constraint["AllowedPattern"], value) is not None, "Invalid phase evidence/alias shape")
    phase = parameters["Phase"]
    alias = parameters["GuardAliasArn"]
    check((phase == "bootstrap-admin-only") == (alias == ""), "Guard attachment must match phase")
    if phase == "public-reviewed":
        check(parameters["ReadinessReviewSha256"] != "" and parameters["CanonicalizationReviewSha256"] != "",
              "Public phase requires external review evidence identifiers")


def require_transition(previous, proposed):
    """Reject unsafe declared transitions, not attest real cloud state or review approval."""
    extra = {"UserPoolId", "PublicClientId", "GuardVersion"}
    for state in (previous, proposed):
        check(set(state) == set(POOL_PARAMETERS) | extra, "Exact declared state fields required")
        require_pool_values({key: state[key] for key in POOL_PARAMETERS})
        check(isinstance(state["UserPoolId"], str) and re.fullmatch(POOL_PATTERN, state["UserPoolId"]),
              "Exact observed pool identifier required")
        check(isinstance(state["PublicClientId"], str) and re.fullmatch(CLIENT_PATTERN, state["PublicClientId"]),
              "Exact observed client identifier required")
        check(isinstance(state["GuardVersion"], str)
              and re.fullmatch(r"^$|^[1-9][0-9]*$", state["GuardVersion"]), "Exact guard version required")
        check((state["Phase"] == "bootstrap-admin-only") == (state["GuardVersion"] == ""),
              "Attached phases require a concrete immutable guard version")
    check(all(previous[name] == proposed[name] for name in (
        "CandidateCasePolicy", "UserPoolId", "PublicClientId",
    )), "Case flips or pool/client replacement are not alias reconciliation or staged activation")
    allowed = {
        ("bootstrap-admin-only", "bootstrap-admin-only"), ("bootstrap-admin-only", "attach-admin-only"),
        ("attach-admin-only", "bootstrap-admin-only"), ("attach-admin-only", "attach-admin-only"),
        ("attach-admin-only", "public-reviewed"), ("public-reviewed", "public-reviewed"),
        ("public-reviewed", "attach-admin-only"),
    }
    transition = previous["Phase"], proposed["Phase"]
    check(transition in allowed, "Attach/readiness or disable-first transition required")
    if "public-reviewed" in transition:
        check(all(previous[name] == proposed[name] for name in ("GuardAliasArn", "GuardVersion")),
              "Public activation/disable must retain the same attached guard version")
