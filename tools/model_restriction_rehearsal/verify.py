"""Synthetic model-only CLI/HTTP and optional real old-binary compatibility proof."""

from __future__ import annotations

import argparse
import base64
import importlib.util
import json
import shutil
from pathlib import Path


BASE_SOURCE = Path(__file__).resolve().parents[1] / "restriction_rehearsal" / "verify.py"
SPEC = importlib.util.spec_from_file_location("local_restriction_rehearsal", BASE_SOURCE)
base = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(base)
TARGET = {"provider": "cloud_function", "family": "gemini", "id": "synthetic-shared"}
UNICODE_TARGET = {"provider": "cloud_function", "family": "gemini", "id": "\u6a21\u578b \U0001f3b5"}
FIXTURES = Path(__file__).resolve().parents[2] / "services/core/src/test/resources/restriction/v1"
PROVENANCE = FIXTURES.parent / "v1-provenance.json"


def model(identifier: str, provider: str = "cloud_function", family: str = "gemini", enabled: bool = True) -> dict:
    return {"id": identifier, "provider": provider, "family": family,
            "isEnabled": enabled, "displayName": "Synthetic model; never invoked"}


def fixture(revision: str, present: bool) -> bytes:
    target_id = TARGET["id"] if present else "synthetic-other-baseline"
    providers = [
        {"isEnabled": True, "displayName": "Synthetic group A", "translators": [
            model(target_id), model(TARGET["id"], provider="ai_logic"),
            model(TARGET["id"], family="deepseek"), model("Synthetic-shared"),
            model("synthetic-baseline-disabled", enabled=False),
            model(UNICODE_TARGET["id"]),
        ]},
        {"isEnabled": True, "displayName": "Synthetic group B", "translators": [model(target_id)]},
        {"isEnabled": False, "displayName": "Synthetic disabled group", "translators": [model(target_id)]},
    ]
    return json.dumps({"schemaVersion": 1, "revision": revision, "pollAfterSeconds": 60,
                       "featureFlag": {"isAiTranslatorEnabled": True, "isLyricChoreographyEnabled": True,
                                       "aiTranslatorProviders": providers}}, separators=(",", ":")).encode()


def inventory(directory: Path) -> dict:
    return {p.relative_to(directory).as_posix(): {"bytes": p.stat().st_size, "sha256": base.digest(p)["sha256"]}
            for p in sorted(directory.rglob("*")) if p.is_file()}


class ModelRehearsal(base.Rehearsal):
    def __init__(self, java: Path, output: Path, legacy_zip: Path | None):
        super().__init__(java, output)
        self.legacy_zip = legacy_zip
        self.present = True
        self.model_restricted = False
        self.global_restricted = False
        self.unicode_restricted = False
        self.expected_revision = "synthetic-model-baseline-v1"
        self.provenance_before = base.digest(PROVENANCE)
        base.require(self.provenance_before["sha256"] == "9e72ae3c157748e56c070e6d7298568fcbe800e77e1c78a29abfb72aca1e710b",
                     "Fixture manifest differs from its generated seal")
        self.provenance = json.loads(PROVENANCE.read_bytes())
        base.require(set(self.provenance) == {"formatVersion", "sourceCommit", "sourceZipSha256", "generationReceiptSha256", "files"}
                     and self.provenance["formatVersion"] == 1, "Unexpected fixture provenance format")
        base.require(self.provenance["sourceCommit"] == "1096420b749358d0714354e67a86f9331a7c44d0"
                     and self.provenance["sourceZipSha256"] == "378d3f8790e587bff4e8b153ab6d8fd5fcf32ed1bfbfae367c72b8f0bc0ebbc7"
                     and self.provenance["generationReceiptSha256"] == "e248d0b1b45a06a8b6a99a4b3c3667b67d25affd28e6a394bacaa1a598d60c70",
                     "Fixture provenance differs from actual old-binary generation")
        base.require(inventory(FIXTURES) == self.provenance["files"], "Fixture paths/bytes/hashes differ from generated provenance")
        self.fixture_before = [base.digest(path) for path in sorted(FIXTURES.rglob("*")) if path.is_file()]
        base.require(len(self.fixture_before) == 7, "Expected seven generated old-binary storage fixtures")
        shutil.copytree(FIXTURES / "empty/state", self.state)
        shutil.copytree(FIXTURES / "empty/journal", self.journal)

    def expected_policy(self) -> dict:
        expected = json.loads(fixture(self.expected_revision, self.present))
        expected.pop("pollAfterSeconds")
        flags = expected["featureFlag"]
        if self.model_restricted and self.present:
            # Known witness positions, not a reimplementation of tuple matching.
            for group, entry in [(0, 0), (1, 0), (2, 0)]:
                flags["aiTranslatorProviders"][group]["translators"][entry]["isEnabled"] = False
        if self.global_restricted:
            flags["isAiTranslatorEnabled"] = flags["isLyricChoreographyEnabled"] = False
        if self.unicode_restricted:
            flags["aiTranslatorProviders"][0]["translators"][5]["isEnabled"] = False
        return expected

    def model_request(self, operation_id: str) -> tuple[str, ...]:
        return ("--operation-id", operation_id, "--reason", "synthetic-incident", "--provider", TARGET["provider"],
                "--family", TARGET["family"], "--model-id", TARGET["id"])

    def status_is(self, label: str, *, global_ai: bool, model_count: int) -> dict:
        status = self.invoke(label, "status")
        base.require(status.get("globalAiRestricted") is global_ai, "Global restriction status is wrong")
        base.require(status.get("modelRestrictionCount") == model_count, "Model restriction count is wrong")
        base.require(status.get("restricted") is (global_ai or model_count > 0), "Any-restriction status is wrong")
        base.require(TARGET["id"] not in json.dumps(status), "Target echoed in operator response")
        return status

    def old_binary(self, primary_state: Path, primary_journal: Path) -> dict:
        if self.legacy_zip is None:
            return {"executed": False, "scope": "No actual old-binary claim without --legacy-zip"}
        archive = self.legacy_zip.resolve(strict=True)
        before = base.digest(archive)
        base.require(before["sha256"] == self.provenance["sourceZipSha256"], "Selected old ZIP is not the generated-fixture runtime")
        runtime = self.output / "old-runtime"
        runtime.mkdir()
        jars = base.extract_runtime(self.java, archive, runtime)
        old_classpath, old_state, old_journal = self.classpath, self.state, self.journal
        try:
            self.classpath = str(runtime / "extracted/lib/*")
            self.state, self.journal = self.output / "old-readable/state", self.output / "old-readable/journal"
            shutil.copytree(FIXTURES / "global/state", self.state)
            shutil.copytree(FIXTURES / "global/journal", self.journal)
            original = inventory(self.state.parent)
            accepted = self.invoke("25-old-binary-reads-format1", "status")
            base.require(accepted.get("restricted") is True, "Old binary could not read its format-1 restriction")
            base.require(inventory(self.state.parent) == original, "Old read mutated format-1 storage")
            self.state, self.journal = primary_state, primary_journal
            original = {"state": inventory(self.state), "journal": inventory(self.journal)}
            rejected = self.invoke("26-old-binary-rejects-format2", "status", expected=4)
            base.require(rejected.get("outcome") == "RESTRICTION_UNAVAILABLE" and "restricted" not in rejected,
                         "Old binary ignored or misrepresented format-2 authority")
            base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == original,
                         "Old binary mutated mixed-format storage")
        finally:
            self.classpath, self.state, self.journal = old_classpath, old_state, old_journal
        base.require(base.digest(archive) == before, "Old ZIP changed")
        base.require([base.digest(path) for path in sorted((runtime / "extracted/lib").glob("*.jar"))] == jars,
                     "Old executed JAR inventory changed")
        return {"executed": True, "zip": before, "runtimeJars": jars,
                "format1ReadExit": 0, "format2ReadExit": 4, "readsPreservedStorage": True}

    def run(self) -> dict:
        initial_inventory = {"state": inventory(self.state), "journal": inventory(self.journal)}
        self.status_is("01-read-legacy-empty", global_ai=False, model_count=0)
        base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == initial_inventory,
                     "Read silently migrated legacy storage")
        self.baseline.write_bytes(fixture(self.expected_revision, True))
        original_baseline = self.baseline.read_bytes()
        self.start("02-model-server")
        _, headers = self.read("03-original-catalog", 200)
        baseline_tag = headers["etag"]
        self.baseline.write_bytes(b"{synthetic-normal-source-outage")
        self.read("04-source-outage", 503, baseline_tag)
        request = self.model_request("synthetic-model-disable-001")
        confirmed = self.invoke("05-independent-model-disable", "disable-model", request)
        model_receipt = self.verify_confirmation(confirmed, "synthetic-model-disable-001",
                                                 {"action": "DISABLE_MODEL", "reasonCode": "synthetic-incident", "target": TARGET}, 2)
        base.require(TARGET["id"] not in json.dumps(confirmed), "Model target echoed in CLI response")
        self.status_is("06-model-only-status", global_ai=False, model_count=1)
        self.read("07-outage-remains-unavailable", 503, "*")
        self.model_restricted = True
        self.baseline.write_bytes(original_baseline)
        _, headers = self.read("08-exact-tuples-only", 200, baseline_tag)
        model_tag = headers["etag"]
        base.require(model_tag != baseline_tag, "Model disable did not change effective ETag")
        base.require(self.baseline.read_bytes() == original_baseline, "Projection modified baseline")
        self.read("09-model-conditional", 304, model_tag)
        self.present = False
        self.baseline.write_bytes(fixture(self.expected_revision, False))
        self.read("10-absent-target-is-noop", 200)
        self.present = True
        self.baseline.write_bytes(original_baseline)
        self.read("11-reappearing-target-still-disabled", 304, model_tag)
        self.read("11b-reappearing-target-policy-body", 200)
        self.stop()
        self.start("12-restarted-model-server")
        self.read("13-restart-retains-model-target", 304, model_tag)
        self.read("13b-restart-model-policy-body", 200)
        before_retry = {"state": inventory(self.state), "journal": inventory(self.journal)}
        retry = self.invoke("14-model-retry", "disable-model", request)
        base.require(retry == confirmed, "Model retry changed confirmation/identity/time")
        base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == before_retry, "Retry mutated state or journal")
        base.require(base.digest(Path(model_receipt["path"])) == model_receipt, "Retry changed independent model record")
        before = {"state": inventory(self.state), "journal": inventory(self.journal)}
        conflict = self.invoke("15-cross-action-conflict", "disable-ai", request[:4], 3)
        base.require(conflict.get("outcome") == "OPERATION_CONFLICT", "Cross-action collision not rejected")
        base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == before, "Conflict mutated storage")
        encoded = base64.b64encode(UNICODE_TARGET["id"].encode("utf-8")).decode("ascii")
        unicode_result = self.invoke("15b-encoded-unicode-disable", "disable-model",
                                     ("--operation-id", "synthetic-unicode-model", "--reason", "synthetic-incident",
                                      "--provider", "cloud_function", "--family", "gemini", "--model-id-base64", encoded))
        unicode_receipt = self.verify_confirmation(unicode_result, "synthetic-unicode-model",
                                                   {"action": "DISABLE_MODEL", "reasonCode": "synthetic-incident", "target": UNICODE_TARGET}, 2)
        self.unicode_restricted = True
        self.status_is("15c-encoded-unicode-status", global_ai=False, model_count=2)
        self.read("15d-exact-unicode-policy-body", 200)
        global_result = self.invoke("16-global-after-model", "disable-ai",
                                    ("--operation-id", "synthetic-global-after-model", "--reason", "synthetic-incident"))
        global_receipt = self.verify_confirmation(global_result, "synthetic-global-after-model",
                                                  {"action": "DISABLE_AI", "reasonCode": "synthetic-incident"}, 1)
        self.global_restricted = True
        self.status_is("17-mixed-status", global_ai=True, model_count=2)
        self.read("18-global-and-model-intersection", 200, model_tag)
        base.require(self.baseline.read_bytes() == original_baseline, "Later Unicode/global projection modified baseline")
        self.stop()
        primary_state, primary_journal = self.state, self.journal
        self.state, self.journal = self.output / "legacy-global/state", self.output / "legacy-global/journal"
        shutil.copytree(FIXTURES / "global/state", self.state)
        shutil.copytree(FIXTURES / "global/journal", self.journal)
        before = {"state": inventory(self.state), "journal": inventory(self.journal)}
        self.status_is("19-read-legacy-global", global_ai=True, model_count=0)
        base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == before, "Global legacy read mutated storage")
        event = next(p for p in self.journal.iterdir() if p.name.startswith("event-"))
        legacy_record = base.digest(event)
        original_event = json.loads(event.read_bytes())["event"]
        original_state_events = json.loads((self.state / "restriction-state.json").read_bytes())["events"]
        before_retry = {"state": inventory(self.state), "journal": inventory(self.journal)}
        prior_response = self.invoke("20-legacy-global-retry", "disable-ai",
                                      ("--operation-id", original_event["operationId"], "--reason", original_event["reasonCode"]))
        base.require(prior_response.get("recordedAt") == original_event["recordedAt"], "Legacy retry changed time")
        base.require(prior_response.get("journalReceipt") == {"sha256": legacy_record["sha256"], "versionId": legacy_record["sha256"]}, "Legacy receipt relabelled")
        base.require({"state": inventory(self.state), "journal": inventory(self.journal)} == before_retry, "Legacy retry mutated storage")
        upgraded_response = self.invoke("21-model-after-legacy-global", "disable-model", self.model_request("synthetic-model-after-global"))
        upgraded_journal = self.verify_confirmation(upgraded_response, "synthetic-model-after-global",
                                                     {"action": "DISABLE_MODEL", "reasonCode": "synthetic-incident", "target": TARGET}, 2)
        self.status_is("22-upgraded-mixed-status", global_ai=True, model_count=1)
        base.require(base.digest(event) == legacy_record, "Model append rewrote old immutable event")
        marker = "journal-store.json"
        base.require(inventory(self.journal)[marker] == before["journal"][marker], "Model append rewrote old marker")
        base.require(json.loads((self.state / "restriction-state.json").read_bytes())["formatVersion"] == 2, "Model append did not select format2")
        upgraded_events = json.loads((self.state / "restriction-state.json").read_bytes())["events"]
        expected_new_event = {"operationId": "synthetic-model-after-global", "action": "DISABLE_MODEL",
                              "actor": "synthetic-local-operator", "recordedAt": upgraded_response["recordedAt"],
                              "reasonCode": "synthetic-incident", "target": TARGET}
        base.require(upgraded_events == original_state_events + [expected_new_event],
                     "Model append changed old audit events or appended a different event")
        self.state, self.journal = primary_state, primary_journal
        compatibility = self.old_binary(primary_state, primary_journal)
        base.require([base.digest(Path(item["path"])) for item in self.fixture_before] == self.fixture_before, "Source fixtures changed")
        base.require(inventory(FIXTURES) == self.provenance["files"], "Fixture inventory changed or gained files")
        base.require(base.digest(PROVENANCE) == self.provenance_before, "Fixture provenance changed")
        base.require(all(s["processExited"] for s in self.servers), "Owned server still running")
        return {"scope": "Synthetic exact-tuple model/global CLI+HTTP; not IAM/cloud/paid/native or selector-collision acceptance",
                "synthetic": True, "cloudDurabilityProven": False, "paidWorkAuthorized": False,
                "commands": self.commands, "httpReads": self.reads, "servers": self.servers,
                "ownedServersExited": True, "rejectedCommandsPreservedStorage": True,
                "baselineValidator": baseline_tag, "modelValidator": model_tag,
                "modelJournalRecord": model_receipt, "globalJournalRecord": global_receipt,
                "encodedUnicodeJournalRecord": unicode_receipt,
                "legacyGlobalRecordPreserved": legacy_record, "legacyFixtureInputs": self.fixture_before,
                "legacyUpgradeModelJournalRecord": upgraded_journal,
                "legacyFixtureProvenance": self.provenance_before,
                "oldBinaryCompatibility": compatibility}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--zip", required=True, type=Path, dest="archive")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--legacy-zip", type=Path, help="Optional known old format-1 ZIP for actual binary read/rejection proof")
    args = parser.parse_args()
    base.execute(args.java, args.archive, args.output, lambda java, output: ModelRehearsal(java, output, args.legacy_zip),
                 [Path(__file__).resolve(), BASE_SOURCE])


if __name__ == "__main__":
    main()
