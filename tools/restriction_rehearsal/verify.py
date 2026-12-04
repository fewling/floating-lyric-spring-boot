"""Exercise the synthetic CLI and HTTP entrypoint from one extracted Lambda ZIP.

Only standard-library, local-process and loopback operations are used. This is
not an AWS deployment, IAM test, paid-admission test or durability certification.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
import subprocess
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path


CLI = "com.floating.lyrics.core.restriction.LocalAiRestrictionCli"
HTTP = "com.floating.lyrics.core.CoreApplicationKt"
NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))
PROCESS_FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def digest(path: Path) -> dict:
    raw = path.read_bytes()
    return {"path": str(path), "bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}


def write_json(path: Path, value: object) -> None:
    with path.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def fixture(revision: str) -> bytes:
    return json.dumps(
        {
            "schemaVersion": 1,
            "revision": revision,
            "pollAfterSeconds": 60,
            "featureFlag": {
                "isAiTranslatorEnabled": True,
                "isLyricChoreographyEnabled": True,
                "aiTranslatorProviders": [
                    {
                        "isEnabled": True,
                        "displayName": "Synthetic provider; never invoked",
                        "translators": [
                            {
                                "isEnabled": True,
                                "displayName": "Synthetic model; never invoked",
                                "id": "synthetic-not-a-provider-model",
                                "family": "gemini",
                                "provider": "cloud_function",
                            }
                        ],
                    }
                ],
            },
        },
        separators=(",", ":"),
    ).encode("utf-8")


class Rehearsal:
    def __init__(self, java: Path, output: Path):
        self.java, self.output = java, output
        self.state, self.journal = output / "state", output / "journal"
        self.baseline = output / "baseline.json"
        self.classpath = str(output / "extracted" / "lib" / "*")
        self.commands: list[dict] = []
        self.reads: list[dict] = []
        self.servers: list[dict] = []
        self.server: subprocess.Popen | None = None
        self.server_log = None
        self.endpoint = ""
        self.expected_revision = "synthetic-baseline-v1"
        self.expected_restricted = False

    def invoke(self, label: str, command: str, extra: tuple[str, ...] = (), expected: int = 0) -> dict:
        argv = [
            str(self.java), "-cp", self.classpath, CLI, command,
            "--synthetic-local-only", "--state-directory", str(self.state),
            "--journal-directory", str(self.journal), *extra,
        ]
        started = time.monotonic()
        result = subprocess.run(argv, capture_output=True, timeout=30, check=False, creationflags=PROCESS_FLAGS)
        stdout, stderr = self.output / f"{label}.stdout.log", self.output / f"{label}.stderr.log"
        stdout.write_bytes(result.stdout)
        stderr.write_bytes(result.stderr)
        record = {
            "label": label, "argv": argv, "exitCode": result.returncode,
            "elapsedSeconds": round(time.monotonic() - started, 3),
            "stdout": digest(stdout), "stderr": digest(stderr),
        }
        self.commands.append(record)
        write_json(self.output / f"{label}.command.json", record)
        require(result.returncode == expected, f"{label}: unexpected exit code")
        require(not result.stderr, f"{label}: unexpected diagnostic output")
        body = json.loads(result.stdout)
        self.validate_response(body, extra, expected)
        for field, value in {
            "synthetic": True, "cloudDurabilityProven": False,
            "paidWorkAuthorized": False, "authorization": "NONE_LOCAL_REHEARSAL",
        }.items():
            require(body.get(field) == value, f"{label}: missing scope marker {field}")
        require(str(self.state) not in str(body) and str(self.journal) not in str(body), "Local path leaked")
        require("synthetic-incident" not in str(body), "Reason leaked")
        return body

    def validate_response(self, body: dict, extra: tuple[str, ...], expected: int) -> None:
        require(type(body) is dict, "CLI response must be one object")
        common = {"synthetic", "cloudDurabilityProven", "paidWorkAuthorized", "authorization", "outcome"}
        outcomes = {0: {"INITIALIZED_SYNTHETIC", "STATUS_LOCAL", "CONFIRMED_LOCAL"},
                    2: {"UNCONFIRMED"}, 3: {"OPERATION_CONFLICT"},
                    4: {"RESTRICTION_UNAVAILABLE"}, 64: {"INVALID_COMMAND"}}
        outcome = body.get("outcome")
        require(outcome in outcomes[expected] and common <= set(body), "CLI outcome/scope shape is wrong")
        if outcome in {"INITIALIZED_SYNTHETIC", "STATUS_LOCAL"}:
            required = common | {"restricted", "confirmedOperationCount", "unconfirmedOperationCount"}
            allowed = required | {"globalAiRestricted", "modelRestrictionCount"}
            for field in ["confirmedOperationCount", "unconfirmedOperationCount", "modelRestrictionCount"]:
                if field in body:
                    require(type(body[field]) is int and body[field] >= 0, "Invalid status count")
        elif outcome in {"CONFIRMED_LOCAL", "UNCONFIRMED"}:
            required = common | {"restricted", "operationId", "recordedAt"}
            if outcome == "CONFIRMED_LOCAL":
                required |= {"journalReceipt"}
            allowed = required
            require("--operation-id" in extra and body.get("operationId") == extra[extra.index("--operation-id") + 1], "Wrong acknowledged operation")
            at = body.get("recordedAt")
            require(isinstance(at, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z", at) is not None, "Invalid audit timestamp")
            datetime.datetime.fromisoformat(at)
            require(body.get("restricted") is True, "Disable acknowledgement is not restrictive")
            if outcome == "CONFIRMED_LOCAL":
                receipt = body["journalReceipt"]
                require(type(receipt) is dict and set(receipt) == {"sha256", "versionId"}, "Unknown journal receipt fields")
                require(isinstance(receipt["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", receipt["sha256"]) is not None,
                        "Invalid journal hash")
                require(receipt["versionId"] == receipt["sha256"], "Invalid local receipt identity")
        else:
            required = allowed = common
        require(required <= set(body) <= allowed, "Unknown or missing CLI response fields")
        for field in ["synthetic", "cloudDurabilityProven", "paidWorkAuthorized", "restricted", "globalAiRestricted"]:
            if field in body:
                require(type(body[field]) is bool, "Invalid boolean scope/status marker")

    def start(self, label: str) -> None:
        argv = [
            str(self.java), "-cp", self.classpath, HTTP,
            "--spring.profiles.active=local-fixture", "--server.address=127.0.0.1", "--server.port=0",
            f"--local.runtime-config-file={self.baseline}",
            f"--local.ai-restriction-state-directory={self.state}",
            f"--local.ai-restriction-journal-directory={self.journal}",
            "--spring.main.banner-mode=off",
        ]
        self.launch_server(label, argv)

    def launch_server(self, label: str, argv: list[str]) -> None:
        require(self.server is None, "A server is already running")
        log = self.output / f"{label}.server.log"
        self.server_log = log.open("xb")
        self.server = subprocess.Popen(argv, stdout=self.server_log, stderr=subprocess.STDOUT, creationflags=PROCESS_FLAGS)
        self.servers.append({"label": label, "pid": self.server.pid, "argv": argv, "log": str(log)})
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            require(self.server.poll() is None, f"{label}: server exited before readiness")
            match = re.search(r"Tomcat started on port (\d+)", log.read_text(encoding="utf-8", errors="replace"))
            if match:
                self.endpoint = f"http://127.0.0.1:{match.group(1)}/v1/config"
                return
            time.sleep(0.1)
        raise TimeoutError("Local HTTP entrypoint did not become ready")

    def stop(self) -> None:
        if self.server is None:
            return
        server = self.server
        if server.poll() is None:
            server.terminate()
            try:
                server.wait(timeout=15)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait(timeout=10)
        self.servers[-1]["exitCode"] = server.returncode
        self.servers[-1]["processExited"] = server.poll() is not None
        self.server = None
        self.server_log.close()
        self.server_log = None

    def read(self, label: str, expected: int, tag: str | None = None) -> tuple[dict | None, dict]:
        headers = {} if tag is None else {"If-None-Match": tag}
        request = urllib.request.Request(self.endpoint, headers=headers)
        try:
            response = NO_PROXY.open(request, timeout=10)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            code, raw = response.code, response.read()
            returned_headers = dict(response.headers)
        folded = {key.lower(): value for key, value in returned_headers.items()}
        body_file = self.output / f"{label}.body"
        body_file.write_bytes(raw)
        record = {"label": label, "status": code, "requestValidator": tag, "headers": returned_headers, "body": digest(body_file)}
        self.reads.append(record)
        write_json(self.output / f"{label}.http.json", record)
        require(code == expected, f"{label}: unexpected HTTP status")
        if code == 503:
            require(json.loads(raw) == {"code": "POLICY_UNAVAILABLE", "message": "Runtime configuration is unavailable."}, "Unsafe failure body")
            require(not {"etag", "configuration-refresh-after", "cache-control"}.intersection(folded), "Success header on unavailable policy")
        else:
            require(re.fullmatch(r'"[0-9a-f]{64}"', folded.get("etag", "")) is not None, "Missing strong ETag")
            require(folded.get("configuration-refresh-after") == "60", "Cadence changed")
            require(folded.get("cache-control") == "no-cache", "Cache control changed")
        if code == 304:
            require(raw == b"", "304 must be bodyless")
            require(tag is not None, "Unsolicited 304 has no owned validator")
            if tag.strip() != "*":
                require(folded["etag"] == tag.removeprefix("W/"), "304 returned a different validator")
            return None, folded
        body = json.loads(raw)
        if code == 200:
            require(body == self.expected_policy(), "Effective policy differs from the complete expected projection or leaked private metadata")
            require(hashlib.sha256(raw).hexdigest() == folded["etag"].strip('"'), "ETag does not bind exact policy bytes")
        return body, folded

    def expected_policy(self) -> dict:
        expected = json.loads(fixture(self.expected_revision))
        expected.pop("pollAfterSeconds")
        if self.expected_restricted:
            expected["featureFlag"]["isAiTranslatorEnabled"] = False
            expected["featureFlag"]["isLyricChoreographyEnabled"] = False
        return expected

    def verify_confirmation(self, response: dict, operation_id: str, event: dict, version: int) -> dict:
        require(response.get("outcome") == "CONFIRMED_LOCAL", "Disable not locally confirmed")
        require(response.get("operationId") == operation_id, "Operation identity missing or changed")
        recorded_at = response.get("recordedAt")
        require(isinstance(recorded_at, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z", recorded_at) is not None, "Missing canonical audit timestamp")
        datetime.datetime.fromisoformat(recorded_at)
        receipt = response.get("journalReceipt", {})
        require(set(receipt) == {"sha256", "versionId"}, "Missing journal receipt")
        require(re.fullmatch(r"[0-9a-f]{64}", receipt["sha256"]) is not None, "Invalid journal digest")
        matching = [path for path in self.journal.iterdir() if path.is_file() and digest(path)["sha256"] == receipt["sha256"]]
        require(len(matching) == 1, "Receipt does not identify one independent journal record")
        stored = json.loads(matching[0].read_bytes())
        marker = json.loads((self.journal / "journal-store.json").read_bytes())
        state = json.loads((self.state / "restriction-state.json").read_bytes())
        require(stored.get("storeId") == marker.get("storeId") == state.get("storeId"), "Journal receipt belongs to another store")
        expected_event = {"operationId": operation_id, "actor": "synthetic-local-operator", "recordedAt": recorded_at, **event}
        require(stored.get("event") == expected_event, "Stored event differs from acknowledged audit")
        require(stored.get("formatVersion") == version and stored.get("synthetic") is True, "Wrong journal format/scope")
        require(receipt["versionId"] == receipt["sha256"], "Unexpected local content identity")
        return digest(matching[0])

    def run(self) -> dict:
        initial = self.invoke("01-initialize", "initialize-synthetic")
        require(initial.get("restricted") is False, "Fresh synthetic state should not be restricted")
        self.baseline.write_bytes(fixture("synthetic-baseline-v1"))
        self.start("02-first")
        baseline, headers = self.read("03-enabled-baseline", 200)
        require(baseline["featureFlag"]["isAiTranslatorEnabled"] is True, "Initial translation flag not enabled")
        require(baseline["featureFlag"]["isLyricChoreographyEnabled"] is True, "Initial choreography flag not enabled")
        baseline_tag = headers["etag"]
        self.baseline.write_bytes(b"{unavailable-synthetic-baseline")
        self.read("04-normal-config-unavailable", 503, baseline_tag)
        request = ("--operation-id", "synthetic-disable-001", "--reason", "synthetic-incident")
        confirmed = self.invoke("05-independent-disable", "disable-ai", request)
        journal_binding = self.verify_confirmation(confirmed, "synthetic-disable-001", {"action": "DISABLE_AI", "reasonCode": "synthetic-incident"}, 1)
        status = self.invoke("06-independent-status", "status")
        require(status.get("restricted") is True, "Independent status did not retain disable")
        self.read("07-still-no-fabricated-baseline", 503, "*")
        self.expected_restricted = True
        self.baseline.write_bytes(fixture("synthetic-baseline-v1"))
        restricted, headers = self.read("08-effective-restriction", 200, baseline_tag)
        require(restricted["featureFlag"]["isAiTranslatorEnabled"] is False, "Translation still enabled")
        require(restricted["featureFlag"]["isLyricChoreographyEnabled"] is False, "Choreography still enabled")
        restricted_tag = headers["etag"]
        require(restricted_tag != baseline_tag, "Disable did not change ETag")
        self.read("09-restricted-conditional", 304, restricted_tag)
        self.expected_revision = "synthetic-baseline-v2"
        self.baseline.write_bytes(fixture("synthetic-baseline-v2"))
        rolled, _ = self.read("10-new-baseline-still-restricted", 200)
        require(rolled["featureFlag"] == restricted["featureFlag"], "New baseline erased restriction")
        self.expected_revision = "synthetic-baseline-v1"
        self.baseline.write_bytes(fixture("synthetic-baseline-v1"))
        self.read("11-baseline-rollback-retains-restriction", 304, restricted_tag)
        self.read("11b-rollback-policy-body", 200)
        self.stop()
        self.start("12-restart")
        self.read("13-restart-retains-restriction", 304, restricted_tag)
        self.read("13b-restart-policy-body", 200)
        retried = self.invoke("14-idempotent-retry", "disable-ai", request)
        require(retried.get("operationId") == confirmed["operationId"], "Retry changed operation identity")
        require(retried.get("recordedAt") == confirmed.get("recordedAt"), "Retry changed audit time")
        require(retried.get("journalReceipt") == confirmed.get("journalReceipt"), "Retry changed journal receipt")
        before = {str(p.relative_to(self.output)): digest(p) for root in [self.state, self.journal] for p in root.rglob("*") if p.is_file()}
        conflict = self.invoke("15-conflicting-retry", "disable-ai", request[:-1] + ("different-synthetic-incident",), 3)
        require(conflict.get("outcome") == "OPERATION_CONFLICT", "Conflict not exposed")
        invalid = self.invoke("16-clear-is-not-implemented", "clear", expected=64)
        require(invalid.get("outcome") == "INVALID_COMMAND", "Unsupported clear accepted")
        after = {str(p.relative_to(self.output)): digest(p) for root in [self.state, self.journal] for p in root.rglob("*") if p.is_file()}
        require(before == after, "Rejected command changed persistent storage")
        self.read("17-rejections-preserve-restriction", 304, restricted_tag)
        self.stop()
        require(all(item["processExited"] for item in self.servers), "Owned server still running")
        return {
            "scope": "Synthetic local CLI/HTTP from extracted ZIP; no IAM/cloud/paid/native acceptance",
            "synthetic": True, "cloudDurabilityProven": False, "paidWorkAuthorized": False,
            "commands": self.commands, "httpReads": self.reads, "servers": self.servers,
            "baselineValidator": baseline_tag, "restrictedValidator": restricted_tag,
            "confirmedJournalRecord": journal_binding,
            "rejectedCommandsPreservedStorage": True, "ownedServersExited": True,
        }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--zip", required=True, type=Path, dest="archive")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    execute(args.java, args.archive, args.output, Rehearsal, [Path(__file__).resolve()])


def execute(java: Path, archive: Path, output: Path, factory, sources: list[Path]) -> None:
    java, archive, output = java.resolve(strict=True), archive.resolve(strict=True), output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    archive_before = digest(archive)
    source_before = [digest(path) for path in sources]
    jars = extract_runtime(java, archive, output)
    rehearsal = factory(java, output)
    try:
        result = rehearsal.run()
    finally:
        rehearsal.stop()
        write_json(output / "execution-progress.json", {"commands": rehearsal.commands, "httpReads": rehearsal.reads, "servers": rehearsal.servers})
    require(digest(archive) == archive_before, "Input ZIP changed during rehearsal")
    require([digest(path) for path in sources] == source_before, "Rehearsal source changed during execution")
    require([digest(path) for path in sorted((output / "extracted/lib").glob("*.jar"))] == jars, "Executed JAR inventory changed")
    result.update({"zip": archive_before, "source": source_before[0], "sources": source_before, "runtimeJars": jars, "inputsStable": True})
    write_json(output / "receipt.json", result)
    print(json.dumps({"outcome": "PASSED_LOCAL_REHEARSAL", "commands": len(rehearsal.commands), "httpReads": len(rehearsal.reads), "receipt": str(output / "receipt.json"), "cloudDurabilityProven": False}))


def extract_runtime(java: Path, archive: Path, output: Path) -> list[dict]:
    version = subprocess.run([str(java), "-version"], capture_output=True, timeout=10, check=True, creationflags=PROCESS_FLAGS)
    (output / "java-version.stdout.log").write_bytes(version.stdout)
    (output / "java-version.stderr.log").write_bytes(version.stderr)
    require(re.search(rb'(?:openjdk|java) version "25(?:\.|\")', version.stderr) is not None, "JDK 25 required")
    extracted = output / "extracted"
    with zipfile.ZipFile(archive) as bundle:
        entries = bundle.infolist()
        names = [entry.filename for entry in entries]
        require(len(names) == len(set(names)) and len(names) <= 128, "Unexpected ZIP entries")
        require(sum(entry.file_size for entry in entries) <= 250_000_000, "ZIP exceeds local rehearsal limit")
        require(all(name == "lib/" or re.fullmatch(r"lib/[A-Za-z0-9._+-]+\.jar", name) for name in names), "Only flat lib/*.jar ZIP entries accepted")
        bundle.extractall(extracted)
    jars = [digest(path) for path in sorted((extracted / "lib").glob("*.jar"))]
    require(bool(jars), "ZIP has no runtime JARs")
    return jars


if __name__ == "__main__":
    main()
