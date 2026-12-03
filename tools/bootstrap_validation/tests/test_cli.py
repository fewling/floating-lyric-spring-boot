"""Exercise the offline bootstrap command as its caller does."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

PROJECT = Path(__file__).resolve().parents[1]
TOOL = PROJECT / "verify_bootstrap.py"
TEMPLATE = PROJECT.parents[1] / "infra/bootstrap/template.json"


class BootstrapCliTest(unittest.TestCase):
    def setUp(self):
        scratch = PROJECT / ".test-tmp"
        scratch.mkdir(exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(prefix="cli-", dir=scratch)
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)

    def candidate(self, value):
        path = self.directory / "candidate.json"
        path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8", newline="\n")
        return path

    def source(self):
        return json.loads(TEMPLATE.read_text(encoding="utf-8"))

    def rejected_then_recovered(self, value):
        response = self.command("validate", "--template", str(self.candidate(value)))
        self.assertNotEqual(0, response.returncode, response.stdout)
        self.assertIs(False, json.loads(response.stdout)["deployment_authorized"])
        self.assertEqual("", response.stderr)
        recovered = self.command("validate", "--template", str(TEMPLATE))
        self.assertEqual(0, recovered.returncode, recovered.stdout + recovered.stderr)

    def command(self, *arguments, cwd=None):
        environment = {key: value for key, value in os.environ.items() if not key.startswith("AWS_")}
        environment["AWS_EC2_METADATA_DISABLED"] = "true"
        return subprocess.run([sys.executable, str(TOOL), *arguments], capture_output=True, text=True,
                              env=environment, cwd=cwd, timeout=120)

    def test_valid_bootstrap_returns_source_evidence_not_execution_authority(self):
        response = self.command("validate", "--template", str(TEMPLATE))
        self.assertEqual(0, response.returncode, response.stdout + response.stderr)
        result = json.loads(response.stdout)
        self.assertEqual("offline-source-validation", result["scope"])
        self.assertIs(False, result["deployment_authorized"])
        self.assertEqual("us-east-1", result["region"])
        self.assertEqual("1.61.0", result["cfn_lint_version"])
        self.assertEqual({"errors": 0, "warnings": 0, "informational": 0, "ids": []}, result["diagnostics"])

    def test_invalid_cloudformation_property_has_real_linter_diagnostic_without_value_echo(self):
        value = self.source()
        value["Resources"]["ArtifactBucket"]["Properties"]["NotACloudFormationProperty"] = "DO-NOT-ECHO-CFN-VALUE"
        response = self.command("validate", "--template", str(self.candidate(value)))
        self.assertNotEqual(0, response.returncode)
        result = json.loads(response.stdout)
        self.assertIn("E3002", result["diagnostics"]["ids"])
        self.assertNotIn("DO-NOT-ECHO-CFN-VALUE", response.stdout + response.stderr)

    def test_public_artifact_storage_is_rejected_then_valid_source_recovers(self):
        value = self.source()
        value["Resources"]["ArtifactBucket"]["Properties"]["PublicAccessBlockConfiguration"]["BlockPublicPolicy"] = False
        self.rejected_then_recovered(value)

    def test_artifact_versioning_encryption_ownership_and_lifecycle_remain_in_scope(self):
        mutations = (
            lambda p: p.update(VersioningConfiguration={"Status": "Suspended"}),
            lambda p: p.update(BucketEncryption={"ServerSideEncryptionConfiguration": [
                {"ServerSideEncryptionByDefault": {"SSEAlgorithm": "aws:kms"}}]}),
            lambda p: p.update(OwnershipControls={"Rules": [{"ObjectOwnership": "ObjectWriter"}]}),
            lambda p: p.update(LifecycleConfiguration={"Rules": [{"Status": "Enabled", "ExpirationInDays": 1}]}),
        )
        for mutate in mutations:
            value = self.source()
            mutate(value["Resources"]["ArtifactBucket"]["Properties"])
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
        self.assertEqual(0, self.command("validate", "--template", str(TEMPLATE)).returncode)

    def test_delete_and_replacement_retention_cannot_be_removed(self):
        for resource in ("ArtifactBucketPolicy", "GitHubOidcProvider", "ArtifactBucket", "BootstrapSecret"):
            value = self.source()
            value["Resources"][resource].update(DeletionPolicy="Delete", UpdateReplacePolicy="Delete")
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, resource + response.stdout)
            for field in ("DeletionPolicy", "UpdateReplacePolicy"):
                value = self.source()
                value["Resources"][resource].pop(field)
                response = self.command("validate", "--template", str(self.candidate(value)))
                self.assertNotEqual(0, response.returncode, resource + "/" + field + response.stdout)
        self.assertEqual(0, self.command("validate", "--template", str(TEMPLATE)).returncode)

    def test_tls_and_conditional_publication_guards_cannot_be_weakened(self):
        for index in (0, 1):
            value = self.source()
            value["Resources"]["ArtifactBucketPolicy"]["Properties"]["PolicyDocument"]["Statement"].pop(index)
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
        value = self.source()
        value["Resources"]["ArtifactBucketPolicy"]["Properties"]["PolicyDocument"]["Statement"].append({
            "Effect": "Allow", "Principal": "*", "Action": "s3:GetObject",
            "Resource": {"Fn::Sub": "${ArtifactBucket.Arn}/*"}})
        self.rejected_then_recovered(value)

    def test_secret_is_empty_and_source_does_not_accept_secret_value_parameters(self):
        for property_name, item in (("SecretString", "DO-NOT-ECHO-SECRET-VALUE"), ("GenerateSecretString", {})):
            value = self.source()
            value["Resources"]["BootstrapSecret"]["Properties"][property_name] = item
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
            self.assertNotIn("DO-NOT-ECHO-SECRET-VALUE", response.stdout + response.stderr)
        value = self.source()
        value["Parameters"]["SecretValue"] = {"Type": "String", "Default": "DO-NOT-ECHO-SECRET-VALUE"}
        self.rejected_then_recovered(value)

    def test_oidc_is_exact_and_create_reuse_composition_cannot_be_ambiguous(self):
        value = self.source()
        trust = value["Resources"]["ArtifactPublisherRole"]["Properties"]["AssumeRolePolicyDocument"]["Statement"][0]
        trust["Condition"]["StringEquals"]["token.actions.githubusercontent.com:aud"] = "not-sts"
        self.rejected_then_recovered(value)
        value = self.source()
        value["Resources"]["ArtifactPublisherRole"]["Properties"]["AssumeRolePolicyDocument"]["Statement"][0]["Condition"]["StringEquals"]["token.actions.githubusercontent.com:sub"] = "repo:*"
        response = self.command("validate", "--template", str(self.candidate(value)))
        self.assertNotEqual(0, response.returncode, response.stdout)

        for rule in ("ExistingProviderRequired", "CreatedProviderHasNoExistingArn"):
            value = self.source()
            value["Rules"].pop(rule)
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
        value = self.source()
        value["Parameters"]["GitHubEnvironment"]["AllowedPattern"] = ".*"
        response = self.command("validate", "--template", str(self.candidate(value)))
        self.assertNotEqual(0, response.returncode, response.stdout)

    def test_roles_cannot_gain_secret_or_administrator_authority(self):
        value = self.source()
        value["Resources"]["ArtifactPublisherRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"].append({
            "Effect": "Allow", "Action": "secretsmanager:GetSecretValue", "Resource": {"Ref": "BootstrapSecret"}})
        self.rejected_then_recovered(value)
        for role in ("ArtifactPublisherRole", "SecretSupplyRole", "SecretReaderRole"):
            value = self.source()
            value["Resources"][role]["Properties"].pop("PermissionsBoundary")
            self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)
            value = self.source()
            value["Resources"][role]["Properties"]["ManagedPolicyArns"] = [
                {"Fn::Sub": "arn:${AWS::Partition}:iam::aws:policy/AdministratorAccess"}]
            self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)
        value = self.source()
        value["Resources"]["SecretReaderRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"][0]["Action"].append("secretsmanager:PutSecretValue")
        self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)
        value = self.source()
        value["Resources"]["SecretSupplyRole"]["Properties"]["AssumeRolePolicyDocument"]["Statement"].append({
            "Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "*"}})
        self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)


    def test_extra_resources_transforms_and_value_outputs_are_not_bootstrap_scope(self):
        value = self.source()
        value["Resources"]["UnexpectedRole"] = self.source()["Resources"]["SecretReaderRole"]
        self.rejected_then_recovered(value)
        value = self.source()
        value["Transform"] = "AWS::Serverless-2016-10-31"
        self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)
        value = self.source()
        value["Outputs"]["UnreviewedValue"] = {"Value": "DO-NOT-ECHO-OUTPUT-VALUE"}
        response = self.command("validate", "--template", str(self.candidate(value)))
        self.assertNotEqual(0, response.returncode)
        self.assertNotIn("DO-NOT-ECHO-OUTPUT-VALUE", response.stdout + response.stderr)


    def test_only_exact_validate_arguments_are_accepted_without_echoing_values(self):
        response = self.command("validate", "--templ", str(TEMPLATE))
        self.assertNotEqual(0, response.returncode, response.stdout)
        for arguments in (("deploy", "DO-NOT-ECHO-ARGUMENT"),
                          ("validate", "--template", str(TEMPLATE), "--secret-value", "DO-NOT-ECHO-ARGUMENT"),
                          ("validate", "--template", str(TEMPLATE), "--execute")):
            response = self.command(*arguments)
            self.assertNotEqual(0, response.returncode)
            self.assertIs(False, json.loads(response.stdout)["deployment_authorized"])
            self.assertNotIn("DO-NOT-ECHO-ARGUMENT", response.stdout + response.stderr)
            self.assertEqual("", response.stderr)


    def test_embedded_lint_control_cannot_weaken_or_replace_validation(self):
        for location in ("template", "resource"):
            value = self.source()
            target = value if location == "template" else value["Resources"]["ArtifactBucket"]
            target.setdefault("Metadata", {})["cfn-lint"] = {"config": {"ignore_checks": ["E3002"]}}
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
        self.assertEqual(0, self.command("validate", "--template", str(TEMPLATE)).returncode)


    def test_ambiguous_nonfinite_invalid_utf8_and_oversized_sources_reject_and_recover(self):
        raw = TEMPLATE.read_bytes()
        bad = (raw.replace(b'"Description":', b'"Description":"first","Description":', 1),
               raw.replace(b'"Scope": "offline-bootstrap-foundation"', b'"Scope": NaN'),
               raw + b"\n{}", b"\xff" + raw, raw + b" " * 1_048_576)
        path = self.directory / "invalid.json"
        for candidate in bad:
            path.write_bytes(candidate)
            response = self.command("validate", "--template", str(path))
            self.assertNotEqual(0, response.returncode, response.stdout)
            self.assertIs(False, json.loads(response.stdout)["deployment_authorized"])
            self.assertEqual("", response.stderr)
        path.write_bytes(raw)
        self.assertEqual(0, self.command("validate", "--template", str(path)).returncode)

    def test_output_is_exact_receipt_and_existing_evidence_is_not_overwritten(self):
        target = self.directory / "receipt.json"
        response = self.command("validate", "--template", str(TEMPLATE), "--output", str(target))
        self.assertEqual(0, response.returncode, response.stdout + response.stderr)
        self.assertEqual(json.loads(response.stdout), json.loads(target.read_text(encoding="utf-8")))
        original = target.read_bytes()
        rejected = self.command("validate", "--template", str(TEMPLATE), "--output", str(target))
        self.assertNotEqual(0, rejected.returncode)
        self.assertEqual(original, target.read_bytes())
        recovered = self.command("validate", "--template", str(TEMPLATE), "--output", str(self.directory / "new.json"))
        self.assertEqual(0, recovered.returncode)

    def test_caught_dns_attempt_still_rejects_validation_before_any_real_resolution(self):
        # Fault injection wraps the real cfn-lint, never a synthesized lint result.
        script = r"""
import sys, socket
from unittest.mock import patch
sys.path.insert(0, sys.argv[1])
import cfnlint.api
import verify_bootstrap
real_lint = cfnlint.api.lint
resolver = sys.argv[3]
def platform_was_reached(*args, **kwargs):
    raise AssertionError("The offline guard did not intercept the resolver")
def catching_linter(*args, **kwargs):
    try:
        getattr(socket, resolver)("must-not-resolve.invalid", 443)
    except Exception:
        pass
    return real_lint(*args, **kwargs)
cfnlint.api.lint = catching_linter
with patch.object(socket, resolver, platform_was_reached):
    raise SystemExit(verify_bootstrap.main(["validate", "--template", sys.argv[2]]))
"""
        for resolver in ("gethostbyname", "gethostbyname_ex", "gethostbyaddr", "getnameinfo", "getaddrinfo"):
            response = subprocess.run([sys.executable, "-c", script, str(PROJECT), str(TEMPLATE), resolver],
                                      capture_output=True, text=True, timeout=120)
            self.assertNotEqual(0, response.returncode, resolver + response.stdout)
            self.assertIs(False, json.loads(response.stdout)["deployment_authorized"])
            self.assertEqual("", response.stderr)


    def test_existing_provider_mode_cannot_condition_away_the_bootstrap(self):
        value = self.source()
        for name, resource in value["Resources"].items():
            if name != "GitHubOidcProvider":
                resource["Condition"] = "CreateGitHubOidcProvider"
        for name, output in value["Outputs"].items():
            if name != "GitHubOidcProviderArn":
                output["Condition"] = "CreateGitHubOidcProvider"
        self.rejected_then_recovered(value)
        value = self.source()
        value["Outputs"]["BootstrapSecretArn"]["Condition"] = "CreateGitHubOidcProvider"
        self.assertNotEqual(0, self.command("validate", "--template", str(self.candidate(value))).returncode)


    def test_secret_dynamic_reference_is_not_permitted_description_metadata(self):
        value = self.source()
        value["Resources"]["BootstrapSecret"]["Properties"]["Description"] = "{{resolve:secretsmanager:review-only:SecretString:field}}"
        self.rejected_then_recovered(value)


    def test_intrinsic_metadata_labels_cannot_construct_dynamic_references(self):
        marker = "{{resolve:secretsmanager:review-only:SecretString:field}}"
        for description in ({"Fn::Sub": marker}, {"Fn::Join": ["", ["{{res", "olve:secretsmanager:review-only:SecretString:field}}"]]}):
            value = self.source()
            value["Resources"]["BootstrapSecret"]["Properties"]["Description"] = description
            response = self.command("validate", "--template", str(self.candidate(value)))
            self.assertNotEqual(0, response.returncode, response.stdout)
            self.assertIs(False, json.loads(response.stdout)["deployment_authorized"])
            self.assertEqual("", response.stderr)
        for role in ("ArtifactPublisherRole", "SecretSupplyRole", "SecretReaderRole"):
            for label in ("PolicyName", "policy-Sid", "trust-Sid"):
                value = self.source()
                properties = value["Resources"][role]["Properties"]
                intrinsic = {"Fn::Join": ["", ["Inert", "Label"]]}
                if label == "PolicyName":
                    properties["Policies"][0]["PolicyName"] = intrinsic
                elif label == "policy-Sid":
                    properties["Policies"][0]["PolicyDocument"]["Statement"][0]["Sid"] = intrinsic
                else:
                    properties["AssumeRolePolicyDocument"]["Statement"][0]["Sid"] = intrinsic
                response = self.command("validate", "--template", str(self.candidate(value)))
                self.assertNotEqual(0, response.returncode, role + label + response.stdout)
        value = self.source()
        value["Metadata"]["AWS299"]["ReviewOnly"] = marker
        self.rejected_then_recovered(value)


    def test_cwd_lint_configuration_cannot_hide_real_schema_errors(self):
        (self.directory / ".cfnlintrc.yaml").write_text(json.dumps({
            "ignore_checks": ["E", "W", "I"], "regions": ["eu-west-1"]}), encoding="utf-8")
        value = self.source()
        value["Resources"]["ArtifactBucket"]["Properties"]["NotACloudFormationProperty"] = "DO-NOT-ECHO-AMBIENT-VALUE"
        response = self.command("validate", "--template", str(self.candidate(value)), cwd=self.directory)
        self.assertNotEqual(0, response.returncode)
        self.assertIn("E3002", json.loads(response.stdout)["diagnostics"]["ids"])
        self.assertNotIn("DO-NOT-ECHO-AMBIENT-VALUE", response.stdout + response.stderr)
        recovered = self.command("validate", "--template", str(TEMPLATE), cwd=self.directory)
        self.assertEqual(0, recovered.returncode, recovered.stdout + recovered.stderr)
        self.assertEqual("us-east-1", json.loads(recovered.stdout)["region"])


if __name__ == "__main__":
    unittest.main()
