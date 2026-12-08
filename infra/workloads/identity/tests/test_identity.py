"""Pure-stdlib identity source/transition mutations; never run cfn-lint or AWS."""
import copy
import hashlib
import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

WORKLOAD = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(WORKLOAD))
import identity_policy as policy
import verify_identity as verifier

POOL = WORKLOAD / "pool.template.json"
GUARD = WORKLOAD / "guard.template.json"
SYNTHETIC_ALIAS = "arn:aws:lambda:us-east-1:000000000000:function:synthetic-guard:guard"


class IdentitySourceTests(unittest.TestCase):
    def setUp(self):
        self.pool = json.loads(POOL.read_text(encoding="utf-8"))
        self.guard = json.loads(GUARD.read_text(encoding="utf-8"))
        self.fixture_root = WORKLOAD / "build"
        self.fixture_root.mkdir(exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(prefix="source-policy-", dir=self.fixture_root)
        self.directory = Path(self.temporary.name)
        self.addCleanup(self.temporary.cleanup)

    def candidate(self, name, value):
        path = self.directory / name
        path.write_text(json.dumps(value), encoding="utf-8")
        return path

    def rejected_then_recovers(self, *, pool=None, guard=None):
        with self.assertRaises(ValueError):
            policy.require_supported(pool if pool is not None else self.pool,
                                     guard if guard is not None else self.guard)
        policy.require_supported(self.pool, self.guard)

    def invoke(self, *arguments):
        output, errors = io.StringIO(), io.StringIO()
        with redirect_stdout(output), redirect_stderr(errors):
            code = verifier.main(list(arguments))
        self.assertEqual(errors.getvalue(), "")
        value = json.loads(output.getvalue())
        self.assertFalse(value["deployment_authorized"])
        self.assertFalse(value["actual_issuer_acceptance"])
        self.assertFalse(value["five_second_hook_acceptance"])
        self.assertEqual(value["cost_gate"], "NO_GO")
        self.assertEqual(value["public_activation_admission"], "NO_GO_ALIAS_MUTATION_UNRESOLVED")
        self.assertIn("POST_SIGNUP_EMAIL_MUTATION_NOT_GUARDED", value["known_security_gaps"])
        return code, value, output.getvalue()

    def source_arguments(self, pool=POOL, guard=GUARD):
        return ["source-check", "--pool-template", str(pool), "--guard-template", str(guard)]

    @staticmethod
    def phase_values(phase):
        attached = phase != "bootstrap-admin-only"
        return {
            "Phase": phase, "CandidateCasePolicy": "CASE_SENSITIVE_CANDIDATE",
            "GuardAliasArn": SYNTHETIC_ALIAS if attached else "",
            "ReadinessReviewSha256": "a" * 64 if phase == "public-reviewed" else "",
            "CanonicalizationReviewSha256": "b" * 64 if phase == "public-reviewed" else "",
        }

    def state(self, phase):
        return {**self.phase_values(phase), "UserPoolId": "us-east-1_SyntheticPool",
                "PublicClientId": "syntheticClient1", "GuardVersion": "1" if phase != "bootstrap-admin-only" else ""}

    def actual_rules_accept(self, values):
        for rule in self.pool["Rules"].values():
            if "RuleCondition" in rule and not policy.evaluate_review_expression(rule["RuleCondition"], values):
                continue
            if not all(policy.evaluate_review_expression(item["Assert"], values) for item in rule["Assertions"]):
                return False
        return True

    def test_checked_in_profiles_and_both_resource_graphs_are_accepted(self):
        policy.require_supported(self.pool, self.guard)
        policy.require_acyclic(self.pool)
        policy.require_acyclic(self.guard)

    def test_actual_phase_rules_keep_self_signup_disabled_until_hook_and_both_reviews(self):
        for phase in policy.PHASES:
            values = self.phase_values(phase)
            self.assertTrue(self.actual_rules_accept(values))
            policy.require_pool_values(values)
            configuration = self.pool["Resources"]["IdentityPool"]["Properties"]["AdminCreateUserConfig"]
            admin_only = policy.evaluate_review_expression(configuration["AllowAdminCreateUserOnly"], values,
                                                          self.pool["Conditions"])
            self.assertEqual(admin_only, phase != "public-reviewed")
        for field in ("GuardAliasArn", "ReadinessReviewSha256", "CanonicalizationReviewSha256"):
            with self.subTest(missing_public_field=field):
                values = self.phase_values("public-reviewed")
                values[field] = ""
                self.assertFalse(self.actual_rules_accept(values))
                with self.assertRaises(ValueError):
                    policy.require_pool_values(values)

    def test_required_guard_cannot_be_omitted_while_public_signup_is_enabled(self):
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["LambdaConfig"] = {}
        self.rejected_then_recovers(pool=value)
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["AdminCreateUserConfig"]["AllowAdminCreateUserOnly"] = False
        self.rejected_then_recovers(pool=value)

    def test_guard_attachment_conditions_and_rules_cannot_be_weakened(self):
        for mutation in ("rule", "condition", "assertion"):
            with self.subTest(mutation=mutation):
                value = copy.deepcopy(self.pool)
                if mutation == "rule":
                    del value["Rules"]["AttachedPhasesRequireGuard"]
                elif mutation == "condition":
                    value["Conditions"]["AttachGuard"] = {"Fn::Equals": [{"Ref": "Phase"}, "attach-admin-only"]}
                else:
                    value["Rules"]["PublicRequiresReadinessReviews"]["Assertions"][0]["Assert"] = True
                self.rejected_then_recovers(pool=value)

    def test_public_client_cannot_gain_secret_oauth_federated_srp_admin_or_verified_write(self):
        mutations = {
            "GenerateSecret": True, "SupportedIdentityProviders": ["COGNITO", "Google"],
            "AllowedOAuthFlowsUserPoolClient": True, "ExplicitAuthFlows": ["ALLOW_ADMIN_USER_PASSWORD_AUTH"],
            "WriteAttributes": ["email", "email_verified"],
        }
        for field, replacement in mutations.items():
            with self.subTest(field=field):
                value = copy.deepcopy(self.pool)
                value["Resources"]["IdentityPublicClient"]["Properties"][field] = replacement
                self.rejected_then_recovers(pool=value)
        for flow in ("ALLOW_USER_SRP_AUTH", "ALLOW_CUSTOM_AUTH", "ALLOW_USER_AUTH"):
            value = copy.deepcopy(self.pool)
            value["Resources"]["IdentityPublicClient"]["Properties"]["ExplicitAuthFlows"].append(flow)
            self.rejected_then_recovers(pool=value)

    def test_pool_tier_case_choice_and_phase_have_no_silent_production_defaults(self):
        for field in ("CandidateCasePolicy", "Phase"):
            value = copy.deepcopy(self.pool)
            value["Parameters"][field]["Default"] = self.phase_values("public-reviewed")[field]
            self.rejected_then_recovers(pool=value)
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["UserPoolTier"] = "ESSENTIALS"
        self.rejected_then_recovers(pool=value)

    def test_bootstrap_alias_is_explicit_not_an_invalid_lambda_arn_default(self):
        self.assertNotIn("Default", self.pool["Parameters"]["GuardAliasArn"])
        bootstrap = self.phase_values("bootstrap-admin-only")
        self.assertEqual(bootstrap["GuardAliasArn"], "")
        self.assertTrue(self.actual_rules_accept(bootstrap))
        policy.require_pool_values(bootstrap)
        attached = self.phase_values("attach-admin-only")
        attached["GuardAliasArn"] = ""
        self.assertFalse(self.actual_rules_accept(attached))
        value = copy.deepcopy(self.pool)
        value["Parameters"]["GuardAliasArn"]["Default"] = ""
        self.rejected_then_recovers(pool=value)

    def test_runtime_source_cannot_enable_snapstart_or_erase_deliberate_opt_out(self):
        properties = self.guard["Resources"]["IdentityGuard"]["Properties"]
        self.assertEqual(properties.get("SnapStart"), {"ApplyOn": "None"})
        for replacement in (None, {"ApplyOn": "PublishedVersions"}):
            value = copy.deepcopy(self.guard)
            props = value["Resources"]["IdentityGuard"]["Properties"]
            if replacement is None:
                del props["SnapStart"]
            else:
                props["SnapStart"] = replacement
            self.rejected_then_recovers(guard=value)

    def test_source_profile_does_not_confuse_numeric_zero_with_false_without_schema_lint(self):
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPublicClient"]["Properties"]["GenerateSecret"] = 0
        self.rejected_then_recovers(pool=value)
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["AdminCreateUserConfig"]["AllowAdminCreateUserOnly"]["Fn::If"][2] = 1
        self.rejected_then_recovers(pool=value)

    def test_every_identity_resource_retains_deletion_and_replacement_state(self):
        for original, kind in ((self.pool, "pool"), (self.guard, "guard")):
            for name in original["Resources"]:
                for field in ("DeletionPolicy", "UpdateReplacePolicy"):
                    with self.subTest(template=kind, resource=name, field=field):
                        value = copy.deepcopy(original)
                        del value["Resources"][name][field]
                        self.rejected_then_recovers(**{kind: value})
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["DeletionProtection"] = "INACTIVE"
        self.rejected_then_recovers(pool=value)

    def test_runtime_role_is_boundary_constrained_logs_only_with_no_catalogue_schema_exemption(self):
        for field in ("PermissionsBoundary", "AssumeRolePolicyDocument"):
            value = copy.deepcopy(self.guard)
            del value["Resources"]["IdentityGuardRole"]["Properties"][field]
            self.rejected_then_recovers(guard=value)
        for action in ("dynamodb:GetItem", "dynamodb:Scan", "dynamodb:PutItem",
                       "cognito-idp:AdminCreateUser", "iam:PassRole", "logs:CreateLogGroup", "*"):
            with self.subTest(action=action):
                value = copy.deepcopy(self.guard)
                statement = value["Resources"]["IdentityGuardRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"][0]
                statement["Action"].append(action)
                self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuardRole"]["Properties"]["ManagedPolicyArns"] = ["*"]
        self.rejected_then_recovers(guard=value)

    def test_runtime_role_cannot_widen_trust_resource_or_transport(self):
        for field in ("Resource", "Condition"):
            value = copy.deepcopy(self.guard)
            statement = value["Resources"]["IdentityGuardRole"]["Properties"]["Policies"][0]["PolicyDocument"]["Statement"][0]
            statement[field] = "*" if field == "Resource" else {}
            self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuardRole"]["Properties"]["AssumeRolePolicyDocument"]["Statement"][0]["Principal"] = "*"
        self.rejected_then_recovers(guard=value)

    def test_cognito_invoke_cannot_lose_pool_account_principal_or_qualified_alias_scope(self):
        for field, replacement in (("SourceArn", "*"), ("SourceAccount", "*"),
                                   ("Principal", "*"), ("FunctionName", {"Ref": "IdentityGuard"})):
            with self.subTest(field=field):
                value = copy.deepcopy(self.guard)
                value["Resources"]["CognitoPreSignUpPermission"]["Properties"][field] = replacement
                self.rejected_then_recovers(guard=value)
        for field in ("SourceArn", "SourceAccount"):
            value = copy.deepcopy(self.guard)
            del value["Resources"]["CognitoPreSignUpPermission"]["Properties"][field]
            self.rejected_then_recovers(guard=value)

    def test_artifact_entrypoint_and_trusted_ids_are_explicit_not_the_injected_component_default(self):
        for parameter in ("ArtifactHandler", "ExpectedUserPoolId", "ExpectedPublicClientId"):
            value = copy.deepcopy(self.guard)
            value["Parameters"][parameter]["Default"] = "SYNTHETIC-NOT-APPROVED"
            self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuard"]["Properties"]["Handler"] = "com.floating.lyrics.identity.hooks.PreSignUpStreamHandler"
        self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuard"]["Properties"]["Environment"]["Variables"]["IDENTITY_EXPECTED_USER_POOL_ID"] = {"Ref": "ExpectedPublicClientId"}
        self.rejected_then_recovers(guard=value)

    def test_digest_version_and_alias_cannot_select_mutable_or_unversioned_code(self):
        for mutation in ("version", "digest", "latest", "routing", "inline"):
            with self.subTest(mutation=mutation):
                value = copy.deepcopy(self.guard)
                resources = value["Resources"]
                if mutation == "version":
                    del resources["IdentityGuard"]["Properties"]["Code"]["S3ObjectVersion"]
                elif mutation == "digest":
                    del resources["IdentityGuardVersion"]["Properties"]["CodeSha256"]
                elif mutation == "latest":
                    resources["IdentityGuardAlias"]["Properties"]["FunctionVersion"] = "$LATEST"
                elif mutation == "routing":
                    resources["IdentityGuardAlias"]["Properties"]["RoutingConfig"] = {"AdditionalVersionWeights": []}
                else:
                    resources["IdentityGuard"]["Properties"]["Code"] = {"ZipFile": "not executable code"}
                self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        del value["Rules"]["VersionedArtifactRequired"]
        self.rejected_then_recovers(guard=value)

    def test_guard_log_retention_is_parent_required_fourteen_days(self):
        self.assertEqual(
            self.guard["Resources"]["IdentityGuardLogGroup"]["Properties"]["RetentionInDays"],
            14,
        )

    def test_runtime_caps_logging_and_java_runtime_cannot_expand_silently(self):
        for field, replacement in (("Timeout", 30), ("MemorySize", 10240),
                                   ("ReservedConcurrentExecutions", 100), ("Runtime", "java21"),
                                   ("LoggingConfig", {})):
            value = copy.deepcopy(self.guard)
            value["Resources"]["IdentityGuard"]["Properties"][field] = replacement
            self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuardLogGroup"]["Properties"]["RetentionInDays"] = 3653
        self.rejected_then_recovers(guard=value)

    def test_no_implicit_catalogue_table_or_false_cost_and_readiness_claim(self):
        value = copy.deepcopy(self.guard)
        value["Resources"]["GuessedCatalogue"] = {"Type": "AWS::DynamoDB::Table", "Properties": {}}
        self.rejected_then_recovers(guard=value)
        for field, replacement in (("CostGate", "GO"), ("PhysicalCatalogueComposition", "READY"),
                                   ("PublicActivationAdmission", "GO")):
            value = copy.deepcopy(self.guard)
            value["Metadata"]["AWS299"][field] = replacement
            self.rejected_then_recovers(guard=value)

    def test_no_cross_stack_import_export_transform_or_resource_cycle(self):
        value = copy.deepcopy(self.pool)
        value["Outputs"]["UserPoolId"]["Export"] = {"Name": "synthetic"}
        self.rejected_then_recovers(pool=value)
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPool"]["Properties"]["LambdaConfig"] = {"Fn::ImportValue": "synthetic"}
        self.rejected_then_recovers(pool=value)
        value = copy.deepcopy(self.guard)
        value["Transform"] = "AWS::Serverless-2016-10-31"
        self.rejected_then_recovers(guard=value)
        value = copy.deepcopy(self.guard)
        value["Resources"]["IdentityGuard"]["Properties"]["Environment"]["Variables"]["CYCLE"] = {"Ref": "CognitoPreSignUpPermission"}
        with self.assertRaisesRegex(ValueError, "dependency cycle"):
            policy.require_acyclic(value)

    def test_declared_attach_activate_disable_reconfigure_sequence_is_accepted(self):
        bootstrap = self.state("bootstrap-admin-only")
        attached = self.state("attach-admin-only")
        public = self.state("public-reviewed")
        for previous, proposed in ((bootstrap, attached), (attached, public), (public, attached),
                                   (attached, bootstrap), (public, public)):
            policy.require_transition(previous, proposed)
        changed = copy.deepcopy(attached)
        changed["GuardVersion"] = "2"
        policy.require_transition(attached, changed)

    def test_declared_bootstrap_cannot_skip_attachment_and_readiness(self):
        with self.assertRaisesRegex(ValueError, "Attach/readiness"):
            policy.require_transition(self.state("bootstrap-admin-only"), self.state("public-reviewed"))

    def test_declared_public_cannot_detach_before_disable_and_propagation(self):
        with self.assertRaises(ValueError):
            policy.require_transition(self.state("public-reviewed"), self.state("bootstrap-admin-only"))

    def test_case_flip_or_pool_client_replacement_is_never_a_staging_or_alias_fix(self):
        for phase in policy.PHASES:
            for field, replacement in (("CandidateCasePolicy", "CASE_INSENSITIVE_CANDIDATE"),
                                       ("UserPoolId", "us-east-1_Replacement"), ("PublicClientId", "replacementClient")):
                with self.subTest(phase=phase, field=field):
                    previous = self.state(phase)
                    proposed = copy.deepcopy(previous)
                    proposed[field] = replacement
                    with self.assertRaisesRegex(ValueError, "Case flips or pool/client replacement"):
                        policy.require_transition(previous, proposed)

    def test_public_activation_disable_or_steady_state_cannot_switch_alias_or_version(self):
        for previous_phase, proposed_phase in (("attach-admin-only", "public-reviewed"),
                                               ("public-reviewed", "attach-admin-only"),
                                               ("public-reviewed", "public-reviewed")):
            for field, replacement in (("GuardAliasArn", SYNTHETIC_ALIAS.replace("synthetic-guard", "replacement")),
                                       ("GuardVersion", "2")):
                proposed = self.state(proposed_phase)
                proposed[field] = replacement
                with self.assertRaisesRegex(ValueError, "same attached guard version"):
                    policy.require_transition(self.state(previous_phase), proposed)

    def test_attached_state_cannot_omit_concrete_version_or_supply_unknown_fields(self):
        for field, replacement in (("GuardVersion", ""), ("GuardVersion", "$LATEST")):
            proposed = self.state("attach-admin-only")
            proposed[field] = replacement
            with self.assertRaises(ValueError):
                policy.require_transition(self.state("bootstrap-admin-only"), proposed)
        proposed = self.state("attach-admin-only")
        proposed["ClientMetadataApproval"] = True
        with self.assertRaises(ValueError):
            policy.require_transition(self.state("bootstrap-admin-only"), proposed)

    def test_source_only_command_explicitly_does_not_run_schema_or_authorize_execution(self):
        with patch.object(verifier, "lint", side_effect=AssertionError("Schema execution not authorized")) as linter:
            code, result, _ = self.invoke(*self.source_arguments())
        self.assertEqual(code, 0)
        linter.assert_not_called()
        self.assertEqual(result["schema_validation"], "not_run")
        self.assertIsNone(result["cfn_lint_version"])
        self.assertEqual(result["templates"]["pool"]["sha256"], hashlib.sha256(POOL.read_bytes()).hexdigest())
        self.assertEqual(result["templates"]["guard"]["sha256"], hashlib.sha256(GUARD.read_bytes()).hexdigest())
        for relative, digest in result["validation_source_sha256"].items():
            self.assertEqual(hashlib.sha256((verifier.ROOT / relative).read_bytes()).hexdigest(), digest)

    def test_source_command_rejects_mutation_then_accepts_repaired_checked_in_bytes(self):
        value = copy.deepcopy(self.pool)
        value["Resources"]["IdentityPublicClient"]["Properties"]["GenerateSecret"] = True
        self.assertEqual(self.invoke(*self.source_arguments(pool=self.candidate("pool.json", value)))[0], 1)
        self.assertEqual(self.invoke(*self.source_arguments())[0], 0)

    def test_strict_source_parser_rejects_duplicates_nonfinite_dynamic_refs_and_linter_controls(self):
        invalid = self.directory / "invalid.json"
        for raw in ('{"Resources":{},"Resources":{}}', '{"amount":NaN}', '{"amount":Infinity}'):
            invalid.write_text(raw, encoding="utf-8")
            self.assertEqual(self.invoke(*self.source_arguments(pool=invalid))[0], 1)
        for key, replacement in (("Description", "{{resolve:secretsmanager:synthetic:SecretString:value}}"),
                                  ("Metadata", {"cfn-lint": {"config": {"ignore_checks": ["E3002"]}}})):
            value = copy.deepcopy(self.pool)
            value[key] = replacement
            self.assertEqual(self.invoke(*self.source_arguments(pool=self.candidate("pool.json", value)))[0], 1)
        self.assertEqual(self.invoke(*self.source_arguments())[0], 0)

    def test_receipts_are_exact_and_cannot_be_overwritten(self):
        receipt = self.directory / "receipt.json"
        code, result, printed = self.invoke(*self.source_arguments(), "--output", str(receipt))
        self.assertEqual(code, 0)
        saved = receipt.read_bytes()
        self.assertEqual(saved.decode("utf-8"), printed)
        self.assertEqual(json.loads(saved), result)
        self.assertEqual(self.invoke(*self.source_arguments(), "--output", str(receipt))[0], 1)
        self.assertEqual(receipt.read_bytes(), saved)

    def test_unsupported_arguments_are_safe_and_do_not_offer_deploy_or_suppression(self):
        sentinel = "SYNTHETIC-ARG-NOT-TO-ECHO"
        for arguments in (["deploy", sentinel], self.source_arguments() + ["--ignore-checks", sentinel],
                          self.source_arguments() + ["--deploy", sentinel]):
            code, _, printed = self.invoke(*arguments)
            self.assertEqual(code, 1)
            self.assertNotIn(sentinel, printed)

    def test_declared_transition_command_binds_state_bytes_without_approving_review_or_history(self):
        previous = self.candidate("previous.json", self.state("attach-admin-only"))
        proposed = self.candidate("proposed.json", self.state("public-reviewed"))
        code, result, printed = self.invoke("check-transition", "--previous-state", str(previous),
                                           "--proposed-state", str(proposed))
        self.assertEqual(code, 0)
        self.assertEqual(result["declared_transition"], "structural_only")
        self.assertFalse(result["review_approval_verified"])
        self.assertFalse(result["observed_transition_history_verified"])
        self.assertEqual(result["states"]["proposed"]["sha256"], hashlib.sha256(proposed.read_bytes()).hexdigest())
        self.assertNotIn("syntheticClient1", printed)
        bad = self.state("public-reviewed")
        bad["ReadinessReviewSha256"] = ""
        self.assertEqual(self.invoke("check-transition", "--previous-state", str(previous),
                                    "--proposed-state", str(self.candidate("bad.json", bad)))[0], 1)


if __name__ == "__main__":
    unittest.main()
