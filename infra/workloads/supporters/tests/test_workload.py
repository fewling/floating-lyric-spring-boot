"""Exercise the public offline validator, including policy rejection/recovery."""
import copy
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

WORKLOAD = Path(__file__).resolve().parents[1]
CLI = WORKLOAD / "verify_workload.py"
TEMPLATE = WORKLOAD / "template.json"


class WorkloadSourceTests(unittest.TestCase):
    def setUp(self):
        self.original = json.loads(TEMPLATE.read_text(encoding="utf-8"))
        self.fixture_root = (WORKLOAD / "build").resolve()
        self.fixture_root.mkdir(exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(prefix="source-policy-", dir=self.fixture_root)
        self.directory = Path(self.temporary.name).resolve()
        self.addCleanup(self.clean_fixtures)

    def clean_fixtures(self):
        if not self.directory.is_relative_to(self.fixture_root):
            raise AssertionError("Fixture cleanup escaped the owned build directory")
        self.temporary.cleanup()

    def invoke(self, template=TEMPLATE, *arguments, cwd=None):
        process = subprocess.run(
            [sys.executable, "-B", str(CLI), "validate", "--template", str(template), *arguments],
            capture_output=True, text=True, timeout=60, check=False, cwd=cwd,
        )
        self.assertEqual(process.stderr, "")
        result = json.loads(process.stdout)
        self.assertFalse(result["deployment_authorized"])
        self.assertEqual(result["cost_gate"], "NO_GO")
        return process, result

    def candidate(self, value):
        fixture = self.directory / "candidate.json"
        fixture.write_text(json.dumps(value), encoding="utf-8")
        return fixture

    def rejected_then_recovers(self, value):
        process, _ = self.invoke(self.candidate(value))
        self.assertEqual(process.returncode, 1)
        process, _ = self.invoke(self.candidate(self.original))
        self.assertEqual(process.returncode, 0)

    @staticmethod
    def role_statement(value, role="SupporterReaderRole", index=0):
        return value["Resources"][role]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"][index]

    def test_checked_in_workload_has_schema_and_source_policy_acceptance(self):
        process, result = self.invoke()
        self.assertEqual(process.returncode, 0, result)
        self.assertEqual(result["diagnostics"], {
            "errors": 0, "warnings": 0, "informational": 0, "ids": [],
        })
        self.assertEqual(result["network_attempts"], 0)
        self.assertEqual(result["source_policy"], "accepted")
        self.assertEqual(result["template_sha256"], hashlib.sha256(TEMPLATE.read_bytes()).hexdigest())
        for relative, digest in result["validation_source_sha256"].items():
            self.assertEqual(hashlib.sha256((WORKLOAD.parents[2] / relative).read_bytes()).hexdigest(), digest)

    def test_reader_cannot_lose_namespace_fence_and_then_recover(self):
        invalid = copy.deepcopy(self.original)
        statement = self.role_statement(invalid)
        del statement["Condition"]["ForAllValues:StringEquals"]
        self.rejected_then_recovers(invalid)

    def test_both_tables_keep_retention_and_deletion_protection(self):
        for table in ("SupporterInbox", "SupporterCatalog"):
            for field in ("DeletionPolicy", "UpdateReplacePolicy", "DeletionProtectionEnabled"):
                with self.subTest(table=table, field=field):
                    value = copy.deepcopy(self.original)
                    if field == "DeletionProtectionEnabled":
                        value["Resources"][table]["Properties"][field] = False
                    else:
                        value["Resources"][table].pop(field)
                    process, _ = self.invoke(self.candidate(value))
                    self.assertEqual(process.returncode, 1)
        self.assertEqual(self.invoke()[0].returncode, 0)

    def test_no_provider_specific_table_or_extra_automatic_data_lifecycle(self):
        value = copy.deepcopy(self.original)
        value["Resources"]["KofiCatalog"] = copy.deepcopy(value["Resources"]["SupporterCatalog"])
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        value["Resources"]["SupporterInbox"]["Properties"]["TimeToLiveSpecification"] = {
            "AttributeName": "expires", "Enabled": True,
        }
        self.rejected_then_recovers(value)

    def test_aws_owned_key_encryption_is_explicit_without_unreviewed_kms(self):
        for table in ("SupporterInbox", "SupporterCatalog"):
            self.assertEqual(self.original["Resources"][table]["Properties"]["SSESpecification"], {"SSEEnabled": False})
        for encryption in (None, {"SSEEnabled": True, "SSEType": "KMS"}):
            with self.subTest(encryption=encryption):
                value = copy.deepcopy(self.original)
                props = value["Resources"]["SupporterInbox"]["Properties"]
                if encryption is None:
                    props.pop("SSESpecification")
                else:
                    props["SSESpecification"] = encryption
                process, _ = self.invoke(self.candidate(value))
                self.assertEqual(process.returncode, 1)
        self.assertEqual(self.invoke()[0].returncode, 0)

    def test_capacity_cannot_be_unlimited_unbounded_or_silently_unwired(self):
        for cap in ("InboxMaxReadUnits", "InboxMaxWriteUnits", "CatalogMaxReadUnits", "CatalogMaxWriteUnits"):
            with self.subTest(cap=cap):
                value = copy.deepcopy(self.original)
                value["Parameters"][cap]["AllowedValues"].append(-1)
                process, _ = self.invoke(self.candidate(value))
                self.assertEqual(process.returncode, 1)
        value = copy.deepcopy(self.original)
        value["Parameters"]["InboxMaxReadUnits"]["AllowedValues"].append(100000)
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        value["Resources"]["SupporterCatalog"]["Properties"].pop("OnDemandThroughput")
        self.rejected_then_recovers(value)

    def test_writer_has_one_namespace_tls_inbox_query_and_reader_remains_catalog_only(self):
        process, result = self.invoke()
        self.assertEqual(process.returncode, 0, result)
        self.assertEqual(result["source_policy"], "accepted")
        self.assertEqual(result["network_attempts"], 0)
        self.assertEqual(result["template_sha256"], hashlib.sha256(TEMPLATE.read_bytes()).hexdigest())

        # Inspect the actual checked-in template; never synthesize a Query grant.
        writer = self.original["Resources"]["SupporterWriterRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"]
        queries = [statement for statement in writer if "dynamodb:Query" in statement["Action"]]
        self.assertEqual(len(queries), 1, "The approved draft needs exactly one inbox-only discovery Query statement")
        self.assertEqual([statement["Action"] for statement in writer], [
            ["dynamodb:GetItem"],
            ["dynamodb:PutItem"],
            ["dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:ConditionCheckItem"],
            ["dynamodb:Query"],
        ], "Append the Query as the fourth statement without widening or shifting existing item grants")
        namespace_tls = {
            "ForAllValues:StringEquals": {
                "dynamodb:LeadingKeys": [{"Fn::Sub": "${Environment}#supporters#${SchemaVersion}"}],
            },
            "Null": {"dynamodb:LeadingKeys": "false"},
            "Bool": {"aws:SecureTransport": "true"},
        }
        self.assertEqual({key: value for key, value in queries[0].items() if key != "Sid"}, {
            "Effect": "Allow",
            "Action": ["dynamodb:Query"],
            "Resource": {"Fn::GetAtt": ["SupporterInbox", "Arn"]},
            "Condition": namespace_tls,
        })

        reader = self.original["Resources"]["SupporterReaderRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"]
        self.assertEqual([{key: value for key, value in statement.items() if key != "Sid"} for statement in reader], [{
            "Effect": "Allow",
            "Action": ["dynamodb:GetItem"],
            "Resource": {"Fn::GetAtt": ["SupporterCatalog", "Arn"]},
            "Condition": {**namespace_tls, "StringEquals": {"dynamodb:EnclosingOperation": "TransactGetItems"}},
        }])
        # This is an offline identity-policy source contract, not an IAM simulator:
        # LeadingKeys fences the partition, not the sort-key prefix or Query Limit.


    def test_reader_has_no_private_inbox_query_scan_or_nontransactional_read(self):
        for action in ("dynamodb:Query", "dynamodb:Scan", "dynamodb:PutItem", "dynamodb:TransactGetItems"):
            with self.subTest(action=action):
                value = copy.deepcopy(self.original)
                self.role_statement(value)["Action"].append(action)
                process, _ = self.invoke(self.candidate(value))
                self.assertEqual(process.returncode, 1)
        value = copy.deepcopy(self.original)
        self.role_statement(value)["Resource"] = {"Fn::GetAtt": ["SupporterInbox", "Arn"]}
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        self.role_statement(value)["Condition"].pop("StringEquals")
        self.rejected_then_recovers(value)

    def test_discovery_query_widenings_are_rejected_and_valid_source_recovers(self):
        self.assertEqual(self.role_statement(self.original, "SupporterWriterRole", 3)["Action"], ["dynamodb:Query"])
        for label, resource in (
            ("catalog", {"Fn::GetAtt": ["SupporterCatalog", "Arn"]}),
            ("index", {"Fn::Sub": "${SupporterInbox.Arn}/index/synthetic-discovery-index"}),
            ("wildcard", "*"),
        ):
            with self.subTest(query_resource=label):
                value = copy.deepcopy(self.original)
                self.role_statement(value, "SupporterWriterRole", 3)["Resource"] = resource
                self.rejected_then_recovers(value)

        with self.subTest(query_action="scan-added"):
            value = copy.deepcopy(self.original)
            self.role_statement(value, "SupporterWriterRole", 3)["Action"].append("dynamodb:Scan")
            self.rejected_then_recovers(value)
        with self.subTest(query_action="extra-query-on-inbox-and-catalog-read-grant"):
            value = copy.deepcopy(self.original)
            self.role_statement(value, "SupporterWriterRole", 0)["Action"].append("dynamodb:Query")
            self.rejected_then_recovers(value)

        for field in ("ForAllValues:StringEquals", "Null", "Bool"):
            with self.subTest(missing_query_condition=field):
                value = copy.deepcopy(self.original)
                self.role_statement(value, "SupporterWriterRole", 3)["Condition"].pop(field)
                self.rejected_then_recovers(value)
        with self.subTest(query_namespace="foreign"):
            value = copy.deepcopy(self.original)
            self.role_statement(value, "SupporterWriterRole", 3)["Condition"]["ForAllValues:StringEquals"]["dynamodb:LeadingKeys"] = [
                {"Fn::Sub": "${Environment}#foreign-supporters#${SchemaVersion}"},
            ]
            self.rejected_then_recovers(value)
        with self.subTest(query_namespace="requires-absent-leading-key"):
            value = copy.deepcopy(self.original)
            self.role_statement(value, "SupporterWriterRole", 3)["Condition"]["Null"]["dynamodb:LeadingKeys"] = "true"
            self.rejected_then_recovers(value)
        with self.subTest(query_transport="tls-false"):
            value = copy.deepcopy(self.original)
            self.role_statement(value, "SupporterWriterRole", 3)["Condition"]["Bool"]["aws:SecureTransport"] = "false"
            self.rejected_then_recovers(value)
        # Each helper call invokes the actual offline verifier for the mutation
        # and then the unchanged approved source. These are source-profile
        # rejections, not cloud IAM denial or sort-prefix/Limit enforcement.


    def test_namespace_fence_requires_exact_present_partition_and_tls(self):
        for field in ("Null", "Bool"):
            with self.subTest(field=field):
                value = copy.deepcopy(self.original)
                self.role_statement(value)["Condition"].pop(field)
                process, _ = self.invoke(self.candidate(value))
                self.assertEqual(process.returncode, 1)
        value = copy.deepcopy(self.original)
        self.role_statement(value)["Condition"]["ForAllValues:StringEquals"]["dynamodb:LeadingKeys"] = ["*"]
        self.rejected_then_recovers(value)

    def test_writer_cannot_delete_or_bypass_transactional_catalog_publication(self):
        value = copy.deepcopy(self.original)
        self.role_statement(value, "SupporterWriterRole", 2)["Action"].append("dynamodb:DeleteItem")
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        self.role_statement(value, "SupporterWriterRole", 2)["Condition"].pop("StringEquals")
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        self.role_statement(value, "SupporterWriterRole", 1)["Resource"] = {"Fn::GetAtt": ["SupporterCatalog", "Arn"]}
        self.rejected_then_recovers(value)

    def test_roles_require_supplied_boundary_narrow_trust_and_no_extra_permissions(self):
        for role in ("SupporterReaderRole", "SupporterWriterRole"):
            with self.subTest(role=role):
                value = copy.deepcopy(self.original)
                value["Resources"][role]["Properties"].pop("PermissionsBoundary")
                process, _ = self.invoke(self.candidate(value))
                self.assertEqual(process.returncode, 1)
        value = copy.deepcopy(self.original)
        value["Resources"]["SupporterReaderRole"]["Properties"]["AssumeRolePolicyDocument"]["Statement"][0]["Principal"] = "*"
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        self.role_statement(value)["Resource"] = "*"
        self.rejected_then_recovers(value)

    def test_environment_schema_outputs_and_cost_authority_are_not_implicit(self):
        value = copy.deepcopy(self.original)
        value["Parameters"]["Environment"]["Default"] = "prod"
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        value["Parameters"]["SchemaVersion"]["AllowedPattern"] = ".*"
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        value["Outputs"]["Namespace"]["Value"] = "dev#supporters#v1"
        self.rejected_then_recovers(value)
        value = copy.deepcopy(self.original)
        value["Metadata"]["AWS299"]["CostGate"] = "GO"
        self.rejected_then_recovers(value)

    def test_real_schema_error_cannot_be_hidden_by_caller_or_template_directive(self):
        value = copy.deepcopy(self.original)
        value["Resources"]["SupporterInbox"]["Properties"]["NotACloudFormationProperty"] = "SYNTHETIC-NOT-TO-ECHO"
        (self.directory / ".cfnlintrc.json").write_text(json.dumps({"ignore_checks": ["E3002"]}), encoding="utf-8")
        process, result = self.invoke(self.candidate(value), cwd=self.directory)
        self.assertEqual(process.returncode, 1)
        self.assertIn("E3002", result["diagnostics"]["ids"])
        self.assertNotIn("SYNTHETIC-NOT-TO-ECHO", process.stdout)
        value["Metadata"]["cfn-lint"] = {"config": {"ignore_checks": ["E3002"]}}
        process, _ = self.invoke(self.candidate(value))
        self.assertEqual(process.returncode, 1)
        self.assertEqual(self.invoke()[0].returncode, 0)

    def test_strict_json_rejects_duplicate_nonfinite_and_dynamic_reference_inputs(self):
        fixture = self.directory / "invalid.json"
        for raw in ('{"Resources":{},"Resources":{}}', '{"Amount":NaN}'):
            with self.subTest(raw=raw):
                fixture.write_text(raw, encoding="utf-8")
                self.assertEqual(self.invoke(fixture)[0].returncode, 1)
        value = copy.deepcopy(self.original)
        value["Description"] = "{{resolve:secretsmanager:synthetic:SecretString:value}}"
        self.rejected_then_recovers(value)

    def test_receipt_is_exact_and_cannot_be_overwritten_or_authorize_deploy(self):
        receipt = self.directory / "receipt.json"
        process, result = self.invoke(TEMPLATE, "--output", str(receipt))
        self.assertEqual(process.returncode, 0)
        saved = receipt.read_bytes()
        self.assertEqual(json.loads(saved), result)
        self.assertEqual(self.invoke(TEMPLATE, "--output", str(receipt))[0].returncode, 1)
        self.assertEqual(receipt.read_bytes(), saved)
        self.assertEqual(self.invoke(TEMPLATE, "--deploy", "SYNTHETIC-ARG-NOT-TO-ECHO")[0].returncode, 1)

    def test_caught_network_attempt_is_denied_around_real_linter(self):
        script = r'''
import sys, socket
from unittest.mock import patch
sys.path.insert(0, sys.argv[1])
import cfnlint.api
import verify_workload
real_lint = cfnlint.api.lint
def reached_platform(*args, **kwargs):
    raise AssertionError("Offline guard failed to intercept the sentinel resolver")
def catching_linter(*args, **kwargs):
    try:
        socket.getaddrinfo("must-not-resolve.invalid", 443)
    except Exception:
        pass
    return real_lint(*args, **kwargs)
cfnlint.api.lint = catching_linter
with patch.object(socket, "getaddrinfo", reached_platform):
    raise SystemExit(verify_workload.main(["validate", "--template", sys.argv[2]]))
'''
        process = subprocess.run([sys.executable, "-B", "-c", script, str(WORKLOAD), str(TEMPLATE)],
                                 capture_output=True, text=True, timeout=60, check=False)
        self.assertEqual(process.stderr, "")
        self.assertEqual(process.returncode, 1)
        self.assertFalse(json.loads(process.stdout)["deployment_authorized"])
        self.assertEqual(self.invoke()[0].returncode, 0)


if __name__ == "__main__":
    unittest.main()
