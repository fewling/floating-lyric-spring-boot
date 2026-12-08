"""Offline identity source and declared-transition checks; never authorize deployment."""
import argparse
import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools" / "bootstrap_validation"))
from identity_policy import require_supported, require_transition
from source_policy import reject_template_controls
from verify_bootstrap import MAX_TEMPLATE_BYTES, lint, strict_json

SCOPE = "offline-identity-workload-source-validation"


def read_document(path):
    with Path(path).open("rb") as source:
        raw = source.read(MAX_TEMPLATE_BYTES + 1)
    if len(raw) > MAX_TEMPLATE_BYTES:
        raise ValueError("Unsupported source size")
    value = strict_json(raw)
    if not isinstance(value, dict):
        raise TypeError("JSON object required")
    reject_template_controls(value)
    return raw, value


def binding(raw):
    return {"sha256": hashlib.sha256(raw).hexdigest(), "bytes": len(raw)}


def evidence_limits():
    return {
        "scope": SCOPE, "deployment_authorized": False, "cost_gate": "NO_GO",
        "actual_issuer_acceptance": False, "five_second_hook_acceptance": False,
        "physical_catalogue_composition": "BLOCKED_DAT_001",
        "review_approval_verified": False, "observed_transition_history_verified": False,
        "public_activation_admission": "NO_GO_ALIAS_MUTATION_UNRESOLVED",
        "known_security_gaps": ["POST_SIGNUP_EMAIL_MUTATION_NOT_GUARDED"],
    }


def validation_sources():
    sources = [
        Path(__file__).resolve(), Path(__file__).with_name("identity_policy.py"),
        Path(__file__).with_name("tests") / "test_identity.py",
        *(ROOT / "tools" / "bootstrap_validation" / name for name in (
            "verify_bootstrap.py", "source_policy.py", "offline_network.py",
            "cfnlint-config.json", "pyproject.toml", "uv.lock",
        )),
    ]
    return {str(path.relative_to(ROOT)).replace("\\", "/"): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in sources}


def validate(pool_path, guard_path, *, schema):
    pool_raw, pool = read_document(pool_path)
    guard_raw, guard = read_document(guard_path)
    require_supported(pool, guard)
    result = {
        **evidence_limits(), "templates": {"pool": binding(pool_raw), "guard": binding(guard_raw)},
        "source_policy": "accepted", "resource_graphs": "acyclic", "region": "us-east-1",
        "schema_validation": "not_run", "cfn_lint_version": None, "network_attempts": 0,
        "validation_source_sha256": validation_sources(),
    }
    success = True
    if schema:
        diagnostics = {}
        for name, raw in (("pool", pool_raw), ("guard", guard_raw)):
            version, diagnostics[name] = lint(raw)
            success = success and not any(diagnostics[name][key] for key in (
                "errors", "warnings", "informational",
            ))
        result.update(schema_validation="pinned-offline-cfn-lint", cfn_lint_version=version,
                      diagnostics=diagnostics)
    return result, success


def check_transition(previous_path, proposed_path):
    previous_raw, previous = read_document(previous_path)
    proposed_raw, proposed = read_document(proposed_path)
    require_transition(previous, proposed)
    return {
        **evidence_limits(), "declared_transition": "structural_only",
        "schema_validation": "not_run", "network_attempts": 0,
        "states": {"previous": binding(previous_raw), "proposed": binding(proposed_raw)},
        "validation_source_sha256": validation_sources(),
    }


class SafeParser(argparse.ArgumentParser):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, allow_abbrev=False, **kwargs)

    def error(self, message):
        raise ValueError("Unsupported arguments")


def main(argv=None):
    try:
        parser = SafeParser(description=__doc__)
        commands = parser.add_subparsers(dest="command", required=True, parser_class=SafeParser)
        for name in ("source-check", "validate"):
            command = commands.add_parser(name)
            command.add_argument("--pool-template", required=True)
            command.add_argument("--guard-template", required=True)
            command.add_argument("--output")
        transition = commands.add_parser("check-transition")
        transition.add_argument("--previous-state", required=True)
        transition.add_argument("--proposed-state", required=True)
        transition.add_argument("--output")
        args = parser.parse_args(argv)
        if args.command == "check-transition":
            result = check_transition(args.previous_state, args.proposed_state)
            success = True
        else:
            result, success = validate(args.pool_template, args.guard_template, schema=args.command == "validate")
        if not success:
            result["error"] = "IDENTITY_WORKLOAD_SOURCE_REJECTED"
        encoded = json.dumps(result, sort_keys=True) + "\n"
        if args.output:
            with Path(args.output).open("x", encoding="utf-8", newline="\n") as output:
                output.write(encoded)
    except Exception:  # noqa: BLE001 - public CLI privacy boundary must not echo rejected input or library diagnostics
        print(json.dumps({**evidence_limits(), "error": "IDENTITY_WORKLOAD_SOURCE_REJECTED"}, sort_keys=True))
        return 1
    print(encoded, end="")
    return 0 if success else 1


if __name__ == "__main__":
    sys.exit(main())
