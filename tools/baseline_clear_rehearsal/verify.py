"""Offline real-Git artifact -> packaged local clear CLI -> loopback policy proof.

No AWS, provider, credentials, paid admission or production release is exercised.
"""

from __future__ import annotations

import argparse
import base64
import datetime
import importlib.util
import json
import re
import shutil
import subprocess
import time
from pathlib import Path


BASE_SOURCE = Path(__file__).resolve().parents[1] / "restriction_rehearsal/verify.py"
SPEC = importlib.util.spec_from_file_location("local_clear_rehearsal_base", BASE_SOURCE)
base = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(base)
TARGET = {"provider": "cloud_function", "family": "gemini", "id": "synthetic-clear-model"}
BASELINES = {name: f"services/core/src/test/resources/restriction/clear/baseline-{name}.json"
             for name in ["enabled", "disabled", "next"]}


def inventory(directory: Path) -> dict:
    return {path.relative_to(directory).as_posix(): {key: value for key, value in base.digest(path).items() if key != "path"}
            for path in sorted(directory.rglob("*")) if path.is_file()}


def strict_json(raw: bytes):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            base.require(key not in result, "Duplicate JSON key")
            result[key] = value
        return result

    def reject_constant(value):
        raise ValueError(f"Nonfinite JSON number: {value}")

    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=reject_constant)


def typed_equal(actual, expected) -> bool:
    return json.dumps(actual, sort_keys=True, ensure_ascii=True, allow_nan=False) == json.dumps(
        expected, sort_keys=True, ensure_ascii=True, allow_nan=False)


class ClearRehearsal(base.Rehearsal):
    def __init__(self, java: Path, output: Path, args):
        super().__init__(java, output)
        self.args = args
        self.artifacts = {}
        self.artifact_commands = []
        self.context = "enabled"
        self.model_restricted = False
        self.global_restricted = False
        self.serving = output / "serving-artifact.json"
        self.legacy_runtime = None
        self.legacy_probes = []

    def old_binary(self, label: str, expected: int) -> None:
        if self.args.legacy_zip is None:
            return
        if self.legacy_runtime is None:
            archive = self.args.legacy_zip.resolve(strict=True)
            archive_ref = base.digest(archive)
            base.require(archive_ref["sha256"] == self.args.legacy_zip_sha256, "Old binary differs from explicit external ZIP pin")
            directory = self.output / "old-runtime"
            directory.mkdir()
            jars = base.extract_runtime(self.java, archive, directory)
            self.legacy_runtime = {"zip": archive_ref, "runtimeJars": jars, "classpath": str(directory / "extracted/lib/*")}
        previous = self.classpath
        before = self.storage()
        try:
            self.classpath = self.legacy_runtime["classpath"]
            response = self.invoke(label, "status", expected=expected)
            if expected == 0:
                base.require(response["globalAiRestricted"] is False and response["modelRestrictionCount"] == 1,
                             "Old binary did not read its model-only restriction")
        finally:
            self.classpath = previous
        base.require(self.storage() == before, "Old binary read mutated restriction history")
        self.legacy_probes.append({"label": label, "exitCode": expected, "storagePreserved": True})

    def artifact_command(self, label: str, arguments: list[str]) -> dict:
        project = self.args.schema_repo / "tools/config_artifact"
        argv = [str(self.args.uv), "run", "--project", str(project), "--frozen", "--offline", "python",
                str(project / "config_artifact.py"), *arguments]
        started = time.monotonic()
        result = subprocess.run(argv, cwd=self.args.schema_repo, capture_output=True, timeout=60,
                                check=False, creationflags=base.PROCESS_FLAGS)
        stdout, stderr = self.output / f"{label}.stdout.log", self.output / f"{label}.stderr.log"
        stdout.write_bytes(result.stdout)
        stderr.write_bytes(result.stderr)
        record = {"label": label, "argv": argv, "exitCode": result.returncode,
                  "elapsedSeconds": round(time.monotonic() - started, 3),
                  "stdout": base.digest(stdout), "stderr": base.digest(stderr)}
        self.artifact_commands.append(record)
        base.write_json(self.output / f"{label}.command.json", record)
        base.require(result.returncode == 0 and not result.stderr, f"{label}: offline artifact command failed")
        return strict_json(result.stdout)

    def build_baselines(self) -> None:
        for name, source_path in BASELINES.items():
            built = self.artifact_command(f"artifact-{name}-build", [
                "build", "--config-repo", str(self.args.config_repo), "--config-commit", self.args.config_commit,
                "--config-path", source_path, "--schema-repo", str(self.args.schema_repo),
                "--schema-commit", self.args.schema_commit, "--output-dir", str(self.output / "artifacts")])
            verified = self.artifact_command(f"artifact-{name}-verify", [
                "verify", "--artifact", built["artifact"], "--expected-sha256", built["sha256"],
                "--expected-schema-sha256", built["schemaSha256"], "--config-repo", str(self.args.config_repo),
                "--schema-repo", str(self.args.schema_repo)])
            base.require(verified == built, "Build and independent real-Git verification disagree")
            base.require(built["source"]["commit"] == self.args.config_commit
                         and built["source"]["path"] == source_path
                         and built["schema"]["commit"] == self.args.schema_commit, "Artifact pin differs from requested Git input")
            artifact = Path(built["artifact"])
            base.require(base.digest(artifact)["sha256"] == built["sha256"], "Built artifact hash differs")
            envelope = strict_json(artifact.read_bytes())
            raw = base64.b64decode(envelope["configurationBase64"], validate=True)
            self.artifacts[name] = {"build": built, "file": base.digest(artifact), "configuration": strict_json(raw)}

    def pins(self, name: str | None = None) -> dict:
        built = self.artifacts[name or self.context]["build"]
        return {"artifactSha256": built["sha256"], "schemaSha256": built["schemaSha256"],
                "sourceCommit": built["source"]["commit"]}

    def baseline_options(self, name: str | None = None) -> tuple[str, ...]:
        artifact = self.artifacts[name or self.context]["build"]
        return ("--baseline-artifact", artifact["artifact"], "--baseline-artifact-sha256", artifact["sha256"],
                "--baseline-schema-sha256", artifact["schemaSha256"],
                "--baseline-source-commit", artifact["source"]["commit"])

    def validate_response(self, body: dict, extra: tuple[str, ...], expected: int) -> None:
        base.require(type(body) is dict, "CLI response must be one object")
        clearing = "--disable-operation-id" in extra
        if expected not in {0, 2} or body.get("outcome") not in {"RECONCILED_LOCAL", "CONFIRMED_LOCAL", "UNCONFIRMED"}:
            return super().validate_response(body, extra, expected)
        if body["outcome"] in {"CONFIRMED_LOCAL", "UNCONFIRMED"} and not clearing:
            return super().validate_response(body, extra, expected)
        base.require((expected == 0 and body["outcome"] in {"RECONCILED_LOCAL", "CONFIRMED_LOCAL"})
                     or (expected == 2 and body["outcome"] == "UNCONFIRMED"), "Wrong clear/reconcile outcome")
        common = {"synthetic", "cloudDurabilityProven", "paidWorkAuthorized", "authorization", "outcome", "baseline"}
        baseline = body.get("baseline")
        base.require(type(baseline) is dict and set(baseline) == {"artifactSha256", "schemaSha256", "sourceCommit"},
                     "Unexpected baseline receipt shape")
        expected_pins = {field: extra[extra.index(option) + 1] for field, option in [
            ("artifactSha256", "--baseline-artifact-sha256"), ("schemaSha256", "--baseline-schema-sha256"),
            ("sourceCommit", "--baseline-source-commit")]}
        base.require(baseline == expected_pins, "Acknowledged baseline differs from external pins")
        if body["outcome"] == "RECONCILED_LOCAL":
            required = common | {"stateSha256", "restricted", "globalAiRestricted", "modelRestrictionCount",
                                 "confirmedOperationCount", "unconfirmedOperationCount"}
            base.require(set(body) == required and re.fullmatch(r"[0-9a-f]{64}", body["stateSha256"]) is not None,
                         "Invalid reconciliation shape/watermark")
            for field in ["confirmedOperationCount", "unconfirmedOperationCount", "modelRestrictionCount"]:
                base.require(type(body[field]) is int and body[field] >= 0, "Invalid reconciliation count")
            base.require(body["unconfirmedOperationCount"] == 0, "Reconciliation accepted pending operations")
            for field in ["restricted", "globalAiRestricted"]:
                base.require(type(body[field]) is bool, "Invalid effective status")
        else:
            required = common | {"action", "operationId", "recordedAt", "disableOperationId"}
            if expected == 0:
                required |= {"journalReceipt"}
            base.require(set(body) == required and body["action"] == "CLEAR_FOR_BASELINE", "Invalid clear receipt shape")
            for field, option in [("operationId", "--operation-id"), ("disableOperationId", "--disable-operation-id")]:
                base.require(body[field] == extra[extra.index(option) + 1], "Acknowledged operation changed")
            at = body["recordedAt"]
            base.require(isinstance(at, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z", at) is not None,
                         "Invalid clear audit time")
            datetime.datetime.fromisoformat(at)
            if expected == 0:
                receipt = body["journalReceipt"]
                base.require(type(receipt) is dict and set(receipt) == {"versionId", "sha256"}
                             and isinstance(receipt["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", receipt["sha256"]) is not None
                             and receipt["versionId"] == receipt["sha256"], "Invalid independent clear receipt")
        for field in ["synthetic", "cloudDurabilityProven", "paidWorkAuthorized"]:
            base.require(type(body[field]) is bool, "Invalid scope marker type")

    def invoke(self, label: str, command: str, extra: tuple[str, ...] = (), expected: int = 0) -> dict:
        body = super().invoke(label, command, extra, expected)
        raw_body = strict_json((self.output / f"{label}.stdout.log").read_bytes())
        base.require(typed_equal(body, raw_body), "CLI evidence changed after decoding")
        return body

    def read(self, label: str, expected: int, tag: str | None = None) -> tuple[dict | None, dict]:
        body, headers = super().read(label, expected, tag)
        if expected != 304:
            decoded = strict_json((self.output / f"{label}.body").read_bytes())
            expected_body = self.expected_policy() if expected == 200 else {
                "code": "POLICY_UNAVAILABLE", "message": "Runtime configuration is unavailable."}
            base.require(typed_equal(decoded, expected_body), "HTTP policy has wrong field types or values")
        return body, headers

    def verify_confirmation(self, response: dict, operation_id: str, event: dict, version: int) -> dict:
        record = super().verify_confirmation(response, operation_id, event, version)
        journal = strict_json(Path(record["path"]).read_bytes())
        state = strict_json((self.state / "restriction-state.json").read_bytes())
        marker = strict_json((self.journal / "journal-store.json").read_bytes())
        base.require(set(journal) == {"formatVersion", "synthetic", "storeId", "event"}
                     and type(journal["formatVersion"]) is int and journal["formatVersion"] == version
                     and journal["synthetic"] is True, "Unexpected journal envelope")
        base.require(set(marker) == {"formatVersion", "synthetic", "storeId"}
                     and type(marker["formatVersion"]) is int and marker["formatVersion"] == 1
                     and marker["synthetic"] is True, "Identity marker was rewritten or extended")
        base.require(set(state) == {"formatVersion", "synthetic", "storeId", "events"}
                     and type(state["formatVersion"]) is int and state["synthetic"] is True
                     and type(state["events"]) is list, "Unexpected atomic state envelope")
        matching = [entry for entry in state["events"] if entry.get("operationId") == operation_id]
        expected_event = {"operationId": operation_id, "actor": "synthetic-local-operator",
                          "recordedAt": response["recordedAt"], **event}
        base.require(len(matching) == 1 and typed_equal(matching[0], expected_event)
                     and typed_equal(journal["event"], expected_event), "Journal receipt differs from unique atomic audit event")
        expected_version = 3 if any(e["action"] == "CLEAR_FOR_BASELINE" for e in state["events"]) else (
            2 if any(e["action"] == "DISABLE_MODEL" for e in state["events"]) else 1)
        base.require(state["formatVersion"] == expected_version, "State version is not canonical for its events")
        return record

    def start(self, label: str) -> None:
        base.require(self.server is None, "A server is already running")
        artifact = self.artifacts[self.context]["build"]
        shutil.copyfile(artifact["artifact"], self.serving)
        log = self.output / f"{label}.server.log"
        self.server_log = log.open("xb")
        argv = [str(self.java), "-cp", self.classpath, base.HTTP, "--spring.profiles.active=local-fixture",
                "--server.address=127.0.0.1", "--server.port=0", "--spring.main.banner-mode=off",
                f"--local.runtime-config-artifact={self.serving}",
                f"--local.runtime-config-artifact-sha256={artifact['sha256']}",
                f"--local.runtime-config-schema-sha256={artifact['schemaSha256']}",
                f"--local.ai-restriction-state-directory={self.state}",
                f"--local.ai-restriction-journal-directory={self.journal}"]
        self.server = subprocess.Popen(argv, stdout=self.server_log, stderr=subprocess.STDOUT, creationflags=base.PROCESS_FLAGS)
        self.servers.append({"label": label, "pid": self.server.pid, "argv": argv, "log": str(log)})
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            base.require(self.server.poll() is None, f"{label}: server exited before readiness")
            match = re.search(r"Tomcat started on port (\d+)", log.read_text(encoding="utf-8", errors="replace"))
            if match:
                self.endpoint = f"http://127.0.0.1:{match.group(1)}/v1/config"
                return
            time.sleep(0.1)
        raise TimeoutError("Local artifact HTTP entrypoint did not become ready")

    def expected_policy(self) -> dict:
        expected = json.loads(json.dumps(self.artifacts[self.context]["configuration"]))
        expected.pop("pollAfterSeconds")
        if self.model_restricted and self.context != "disabled":
            # Literal fixture witness positions, not a copy of production tuple matching.
            positions = [(0, 0), (1, 0)] if self.context == "enabled" else [(0, 0)]
            for group, entry in positions:
                expected["featureFlag"]["aiTranslatorProviders"][group]["translators"][entry]["isEnabled"] = False
        if self.global_restricted:
            expected["featureFlag"]["isAiTranslatorEnabled"] = False
            expected["featureFlag"]["isLyricChoreographyEnabled"] = False
        return expected

    def storage(self) -> dict:
        return {"state": inventory(self.state), "journal": inventory(self.journal)}

    def reconcile(self, label: str, *, global_ai: bool, models: int, name: str | None = None) -> dict:
        before = self.storage()
        result = self.invoke(label, "reconcile", self.baseline_options(name))
        base.require(result["stateSha256"] == base.digest(self.state / "restriction-state.json")["sha256"],
                     "Reconciliation watermark does not bind parsed state bytes")
        base.require(result["globalAiRestricted"] is global_ai and result["modelRestrictionCount"] == models
                     and result["restricted"] is (global_ai or models > 0), "Reconciled effective status differs")
        base.require(self.storage() == before, "Reconciliation mutated history")
        return result

    def clear(self, label: str, operation: str, disable: str, watermark: str, name: str | None = None) -> tuple[dict, tuple[str, ...], dict]:
        extra = self.baseline_options(name) + ("--operation-id", operation, "--reason", "synthetic-review",
                 "--proof", "synthetic-offline-git-verified", "--disable-operation-id", disable,
                 "--expected-state-sha256", watermark)
        response = self.invoke(label, "clear-for-baseline", extra)
        receipt = self.verify_confirmation(response, operation, {
            "action": "CLEAR_FOR_BASELINE", "reasonCode": "synthetic-review", "proofCode": "synthetic-offline-git-verified",
            "disableOperationId": disable, "expectedStateSha256": watermark, "baseline": self.pins(name)}, 3)
        return response, extra, receipt

    def run(self) -> dict:
        self.build_baselines()
        immutable_artifacts = [entry["file"] for entry in self.artifacts.values()]
        self.invoke("01-initialize", "initialize-synthetic")
        self.start("02-enabled-artifact-server")
        _, headers = self.read("03-enabled-baseline", 200)
        enabled_tag = headers["etag"]
        request = ("--operation-id", "synthetic-disable-001", "--reason", "synthetic-incident",
                   "--provider", TARGET["provider"], "--family", TARGET["family"], "--model-id", TARGET["id"])
        disabled = self.invoke("04-independent-disable", "disable-model", request)
        old_receipt = self.verify_confirmation(disabled, "synthetic-disable-001", {
            "action": "DISABLE_MODEL", "reasonCode": "synthetic-incident", "target": TARGET}, 2)
        self.old_binary("04a-old-binary-reads-format2", 0)
        self.model_restricted = True
        _, headers = self.read("05-model-disabled", 200, enabled_tag)
        restricted_tag = headers["etag"]
        self.read("06-model-disabled-conditional", 304, restricted_tag)
        reviewed = self.reconcile("07-review-state", global_ai=False, models=1)
        pin_rejection_inventory = self.storage()
        for label, option, wrong in [
            ("07a-wrong-source-pin", "--baseline-source-commit", "0" * 40),
            ("07b-wrong-schema-pin", "--baseline-schema-sha256", "0" * 64),
            ("07c-wrong-artifact-pin", "--baseline-artifact-sha256", "0" * 64),
        ]:
            options = list(self.baseline_options())
            options[options.index(option) + 1] = wrong
            self.invoke(label, "reconcile", tuple(options), expected=4)
            base.require(self.storage() == pin_rejection_inventory, "Rejected baseline pin mutated storage")
        cleared, clear_args, clear_receipt = self.clear("08-clear-exact-baseline", "synthetic-clear-001",
                                                      "synthetic-disable-001", reviewed["stateSha256"])
        self.old_binary("08a-old-binary-rejects-format3", 4)
        self.model_restricted = False
        self.read("09-clear-restores-baseline-body", 200, restricted_tag)
        self.read("10-clear-conditional", 304, enabled_tag)
        before_retry = self.storage()
        base.require(self.invoke("11-clear-idempotent-retry", "clear-for-baseline", clear_args) == cleared,
                     "Clear retry changed operation/time/receipt")
        base.require(self.storage() == before_retry, "Clear retry changed storage")
        self.reconcile("12-review-cleared-state", global_ai=False, models=0)
        original = self.serving.read_bytes()
        self.serving.write_bytes(b"{synthetic-artifact-outage")
        self.read("13-unreadable-artifact-fails-closed", 503, enabled_tag)
        self.serving.write_bytes(original)
        self.read("14-repaired-artifact-body", 200)
        self.stop()
        self.start("15-restarted-cleared-server")
        self.read("16-restart-retains-clear", 304, enabled_tag)
        self.read("17-restart-policy-body", 200)
        self.stop()
        self.context, self.model_restricted = "next", True
        self.start("18-different-artifact-server")
        self.read("19-clear-does-not-apply-to-next-baseline", 200)
        self.reconcile("20-next-context-still-restricted", global_ai=False, models=1)
        self.stop()
        self.context, self.model_restricted = "disabled", False
        before = self.reconcile("21-disabled-baseline-review", global_ai=False, models=1)
        _, _, disabled_clear_receipt = self.clear("22-clear-for-disabled-baseline", "synthetic-clear-disabled-001",
                                                 "synthetic-disable-001", before["stateSha256"])
        self.start("23-disabled-baseline-server")
        self.read("24-clear-cannot-enable-disabled-baseline", 200)
        self.stop()
        self.context = "enabled"
        stale = self.reconcile("25-review-before-new-disable", global_ai=False, models=0)
        global_result = self.invoke("26-later-global-disable", "disable-ai", (
            "--operation-id", "synthetic-global-002", "--reason", "synthetic-incident"))
        global_receipt = self.verify_confirmation(global_result, "synthetic-global-002", {
            "action": "DISABLE_AI", "reasonCode": "synthetic-incident"}, 1)
        stale_args = self.baseline_options() + ("--operation-id", "synthetic-stale-clear", "--reason", "synthetic-review",
                     "--proof", "synthetic-offline-git-verified", "--disable-operation-id", "synthetic-global-002",
                     "--expected-state-sha256", stale["stateSha256"])
        rejection_inventory = self.storage()
        self.invoke("27-stale-review-rejected", "clear-for-baseline", stale_args, expected=3)
        changed = list(clear_args)
        changed[changed.index("--proof") + 1] = "different-proof"
        self.invoke("28-clear-id-reuse-conflicts", "clear-for-baseline", tuple(changed), expected=3)
        base.require(self.storage() == rejection_inventory, "Rejected clear mutated state/audit/journal")
        base.require(self.invoke("29-old-clear-retry-after-later-disable", "clear-for-baseline", clear_args) == cleared,
                     "Retry altered or widened the earlier clear")
        base.require(self.storage() == rejection_inventory, "Old clear retry changed later history")
        self.global_restricted = True
        self.start("30-later-disable-server")
        self.read("31-new-global-disable-stays-active", 200)
        self.reconcile("32-review-retains-later-global-disable", global_ai=True, models=0)
        conservative = self.invoke("33-status-without-baseline", "status")
        base.require(conservative["globalAiRestricted"] is True and conservative["modelRestrictionCount"] == 1,
                     "Context-free status incorrectly benefited from a baseline clear")
        self.stop()
        for record in immutable_artifacts + [old_receipt, clear_receipt, disabled_clear_receipt, global_receipt]:
            base.require(base.digest(Path(record["path"])) == record, "Immutable artifact or receipt was rewritten")
        if self.legacy_runtime is not None:
            old_zip = self.legacy_runtime["zip"]
            base.require(base.digest(Path(old_zip["path"])) == old_zip, "Old binary ZIP changed")
            old_jars = [base.digest(path) for path in sorted((self.output / "old-runtime/extracted/lib").glob("*.jar"))]
            base.require(old_jars == self.legacy_runtime["runtimeJars"], "Old executed JAR inventory changed")
        return {"scope": "SYNTHETIC_LOCAL_BASELINE_CLEAR_ONLY", "cloudDurabilityProven": False,
                "paidWorkAuthorized": False, "gitAuthenticationProven": False, "activePointerCasProven": False,
                "artifactCommands": self.artifact_commands, "artifacts": immutable_artifacts,
                "configCommit": self.args.config_commit, "schemaCommit": self.args.schema_commit,
                "commands": self.commands, "httpReads": self.reads, "servers": self.servers,
                "ownedServersExited": all(server.get("processExited") for server in self.servers),
                "rejectedCommandsPreservedStorage": True, "retryPreservedStorage": True,
                "oldBinaryCompatibility": {"executed": self.legacy_runtime is not None,
                                           "runtime": self.legacy_runtime, "probes": self.legacy_probes},
                "legacyModelReceiptPreserved": old_receipt, "clearJournalRecord": clear_receipt,
                "disabledBaselineClearRecord": disabled_clear_receipt, "laterGlobalRecord": global_receipt}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ["java", "zip", "output", "uv", "config-repo", "schema-repo"]:
        parser.add_argument("--" + name, required=True, type=Path, dest="archive" if name == "zip" else name.replace("-", "_"))
    for name in ["config-commit", "schema-commit"]:
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--legacy-zip", type=Path, help="Optional actual model-only binary for format2-read/format3-rejection proof")
    parser.add_argument("--legacy-zip-sha256", help="Required external digest when --legacy-zip is supplied")
    args = parser.parse_args()
    for value in [args.config_commit, args.schema_commit]:
        base.require(re.fullmatch(r"(?:[0-9a-f]{40}|[0-9a-f]{64})", value) is not None, "Full lowercase Git pin required")
    base.require((args.legacy_zip is None) == (args.legacy_zip_sha256 is None), "Both old-binary path and external digest are required")
    if args.legacy_zip_sha256 is not None:
        base.require(re.fullmatch(r"[0-9a-f]{64}", args.legacy_zip_sha256) is not None, "Invalid old-binary ZIP digest")
    args.uv = args.uv.resolve(strict=True)
    args.config_repo, args.schema_repo = args.config_repo.resolve(strict=True), args.schema_repo.resolve(strict=True)
    sources = [Path(__file__).resolve(), BASE_SOURCE] + [args.schema_repo / "tools/config_artifact" / name
              for name in ["config_artifact.py", "schema_export.py", "pyproject.toml", "uv.lock"]]
    base.execute(args.java, args.archive, args.output, lambda java, output: ClearRehearsal(java, output, args), sources)


if __name__ == "__main__":
    main()
