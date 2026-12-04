"""Closed supporter workload source profile; not an IAM permission simulator."""
from source_policy import statements

NAMESPACE = {"Fn::Sub": "${Environment}#supporters#${SchemaVersion}"}
TABLES = ("SupporterInbox", "SupporterCatalog")
ROLES = ("SupporterReaderRole", "SupporterWriterRole")
CAPS = ("InboxMaxReadUnits", "InboxMaxWriteUnits", "CatalogMaxReadUnits", "CatalogMaxWriteUnits")
BOUNDARY_PATTERN = "^arn:aws:iam::[0-9]{12}:policy/[A-Za-z0-9_+=,.@-]+(/[A-Za-z0-9_+=,.@-]+)*$"


def arn(name):
    return {"Fn::GetAtt": [name, "Arn"]}


def namespace_condition(operation=None, nontransactional=False):
    condition = {
        "ForAllValues:StringEquals": {"dynamodb:LeadingKeys": [NAMESPACE]},
        "Null": {"dynamodb:LeadingKeys": "false"},
        "Bool": {"aws:SecureTransport": "true"},
    }
    if operation:
        condition["StringEquals"] = {"dynamodb:EnclosingOperation": operation}
    if nontransactional:
        condition["Null"]["dynamodb:EnclosingOperation"] = "true"
    return condition


def allow(actions, resource, condition):
    return {"Effect": "Allow", "Action": actions, "Resource": resource, "Condition": condition}


def require_supported(value):
    allowed = {"AWSTemplateFormatVersion", "Description", "Metadata", "Parameters", "Resources", "Outputs"}
    if set(value) != allowed or value["AWSTemplateFormatVersion"] != "2010-09-09":
        raise ValueError("Only an unconditional native workload draft is supported")
    if not isinstance(value["Description"], str):
        raise ValueError("Description must be literal")
    metadata = value["Metadata"]
    if metadata != {"AWS299": {
        "Scope": "shared-supporter-workload", "InitialRegion": "us-east-1",
        "CostGate": "NO_GO", "ExecutionAuthorization": "NOT_ESTABLISHED",
        "ParentIssue": "https://github.com/fewling/flutter-floating-lyric/issues/299",
        "SliceIssue": "https://github.com/fewling/flutter-floating-lyric/issues/335",
    }}:
        raise ValueError("Source checks do not establish execution or cost authorization")
    resources = value["Resources"]
    expected_types = {**{name: "AWS::DynamoDB::Table" for name in TABLES},
                      **{name: "AWS::IAM::Role" for name in ROLES}}
    if set(resources) != set(expected_types) or any(
        resources[name].get("Type") != kind for name, kind in expected_types.items()
    ):
        raise ValueError("Only the shared inbox/catalog and separated reader/writer roles are supported")
    parameters = value["Parameters"]
    if set(parameters) != {"Environment", "SchemaVersion", "PermissionsBoundaryArn", *CAPS}:
        raise ValueError("Only explicit namespace, boundary and bounded capacity inputs are supported")
    for name, item in parameters.items():
        if not isinstance(item, dict) or not isinstance(item.get("Description"), str):
            raise ValueError("Parameter labels must be literal")
        allowed_keys = {"Type", "Description", "AllowedValues", "Default"} if name in CAPS else {
            "Type", "Description", "AllowedValues" if name == "Environment" else "AllowedPattern",
        }
        if set(item) != allowed_keys:
            raise ValueError("Namespace and boundary inputs must be explicit without hidden defaults")
        if name in CAPS:
            values = item["AllowedValues"]
            if item["Type"] != "Number" or not isinstance(values, list) or not values or any(
                type(cap) is not int or not 1 <= cap <= 50 for cap in values
            ) or type(item["Default"]) is not int or item["Default"] not in values:
                raise ValueError("Capacity caps must be bounded positive integers, never unlimited")
        elif item["Type"] != "String":
            raise ValueError("Namespace and boundary inputs must be strings")
    if parameters["Environment"]["AllowedValues"] != ["dev", "uat", "prod"]:
        raise ValueError("Environment must match the explicit draft namespaces")
    if parameters["SchemaVersion"]["AllowedPattern"] != "^v[1-9][0-9]{0,2}$":
        raise ValueError("Schema namespaces must reject ambiguous or normalized identifiers")
    if parameters["PermissionsBoundaryArn"]["AllowedPattern"] != BOUNDARY_PATTERN:
        raise ValueError("The established supplied-boundary source contract must remain explicit")

    for name, suffix, read_cap, write_cap in (
        ("SupporterInbox", "inbox", "InboxMaxReadUnits", "InboxMaxWriteUnits"),
        ("SupporterCatalog", "catalog", "CatalogMaxReadUnits", "CatalogMaxWriteUnits"),
    ):
        resource = resources[name]
        if set(resource) != {"Type", "DeletionPolicy", "UpdateReplacePolicy", "Properties"} or any(
            resource.get(key) != "Retain" for key in ("DeletionPolicy", "UpdateReplacePolicy")
        ):
            raise ValueError("Both shared data stores must retain deletion and replacement state")
        props = resource["Properties"]
        if set(props) != {"TableName", "BillingMode", "DeletionProtectionEnabled", "SSESpecification",
                          "AttributeDefinitions", "KeySchema", "OnDemandThroughput", "Tags"}:
            raise ValueError("Indexes, TTL, imports, streams and other workload expansion require review")
        if props["TableName"] != {"Fn::Sub": f"floating-lyric-supporters-${{Environment}}-${{SchemaVersion}}-{suffix}"}:
            raise ValueError("Physical tables must be shared and environment/schema namespaced")
        if props["BillingMode"] != "PAY_PER_REQUEST" or props["DeletionProtectionEnabled"] is not True:
            raise ValueError("On-demand mode and deletion protection are required")
        if props["SSESpecification"] != {"SSEEnabled": False}:
            raise ValueError("The reviewed encryption mode is explicit AWS-owned-key encryption, not managed KMS")
        if props["AttributeDefinitions"] != [
            {"AttributeName": "pk", "AttributeType": "S"}, {"AttributeName": "sk", "AttributeType": "S"}
        ] or props["KeySchema"] != [
            {"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}
        ]:
            raise ValueError("Both tables use exact namespace and tuple-key string components")
        if props["OnDemandThroughput"] != {
            "MaxReadRequestUnits": {"Ref": read_cap}, "MaxWriteRequestUnits": {"Ref": write_cap},
        }:
            raise ValueError("Each shared table must use its explicit read/write capacity caps")
        if props["Tags"] != [
            {"Key": "Project", "Value": "floating-lyric"}, {"Key": "Workload", "Value": "supporters"},
            {"Key": "Environment", "Value": {"Ref": "Environment"}},
            {"Key": "SchemaVersion", "Value": {"Ref": "SchemaVersion"}},
        ]:
            raise ValueError("Shared workload ownership tags must match the namespace")

    expected_statements = {
        "SupporterReaderRole": [allow(["dynamodb:GetItem"], arn("SupporterCatalog"),
                                       namespace_condition("TransactGetItems"))],
        "SupporterWriterRole": [
            allow(["dynamodb:GetItem"], [arn(name) for name in TABLES], namespace_condition()),
            allow(["dynamodb:PutItem"], arn("SupporterInbox"), namespace_condition(nontransactional=True)),
            allow(["dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:ConditionCheckItem"],
                  [arn(name) for name in TABLES], namespace_condition("TransactWriteItems")),
            allow(["dynamodb:Query"], arn("SupporterInbox"), namespace_condition()),
        ],
    }
    for name in ROLES:
        if set(resources[name]) != {"Type", "Properties"}:
            raise ValueError("Runtime roles cannot be conditionally removed or expanded")
        props = resources[name]["Properties"]
        if set(props) != {"PermissionsBoundary", "AssumeRolePolicyDocument", "Policies"} or (
            props["PermissionsBoundary"] != {"Ref": "PermissionsBoundaryArn"}
        ):
            raise ValueError("Every workload role requires the supplied boundary and no extra attachment/name")
        if statements(props["AssumeRolePolicyDocument"]) != [{
            "Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole",
        }]:
            raise ValueError("Only the established future Lambda service trust is supported")
        policies = props["Policies"]
        if not isinstance(policies, list) or len(policies) != 1 or set(policies[0]) != {"PolicyName", "PolicyDocument"}:
            raise ValueError("Only the separated namespace-scoped runtime policy is supported")
        if not isinstance(policies[0]["PolicyName"], str) or (
            statements(policies[0]["PolicyDocument"]) != expected_statements[name]
        ):
            raise ValueError("Runtime data permissions must remain table/namespace/operation scoped")

    outputs = {
        "Namespace": NAMESPACE,
        "InboxTableName": {"Ref": "SupporterInbox"}, "InboxTableArn": arn("SupporterInbox"),
        "CatalogTableName": {"Ref": "SupporterCatalog"}, "CatalogTableArn": arn("SupporterCatalog"),
        "ReaderRoleArn": arn("SupporterReaderRole"), "WriterRoleArn": arn("SupporterWriterRole"),
    }
    if set(value["Outputs"]) != set(outputs) or any(
        item.get("Value") != outputs[name] or set(item) != {"Value"} for name, item in value["Outputs"].items()
    ):
        raise ValueError("Only unconditional namespace/resource metadata outputs are supported")
