"""Validate the supporter workload draft offline; never authorize deployment."""
import argparse
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools" / "bootstrap_validation"))
from verify_bootstrap import MAX_TEMPLATE_BYTES, lint, strict_json  # noqa: E402
from source_policy import reject_template_controls  # noqa: E402
from workload_policy import require_supported  # noqa: E402

SCOPE = "offline-supporter-workload-source-validation"


def validate(path):
    with Path(path).open("rb") as source:
        raw = source.read(MAX_TEMPLATE_BYTES + 1)
    if len(raw) > MAX_TEMPLATE_BYTES:
        raise ValueError("Unsupported source size")
    value = strict_json(raw)
    if not isinstance(value, dict):
        raise ValueError("Template object required")
    reject_template_controls(value)
    version, diagnostics = lint(raw)
    success = not any(diagnostics[key] for key in ("errors", "warnings", "informational"))
    if success:
        require_supported(value)
    result = {
        "scope": SCOPE, "deployment_authorized": False, "cost_gate": "NO_GO",
        "region": "us-east-1", "template_sha256": hashlib.sha256(raw).hexdigest(),
        "template_bytes": len(raw), "cfn_lint_version": version,
        "network_attempts": 0, "diagnostics": diagnostics,
        "source_policy": "accepted" if success else "not_evaluated",
    }
    sources = [
        Path(__file__).resolve(), Path(__file__).with_name("workload_policy.py").resolve(),
        Path(__file__).with_name("tests") / "test_workload.py",
        *(ROOT / "tools" / "bootstrap_validation" / name for name in (
            "verify_bootstrap.py", "source_policy.py", "offline_network.py", "cfnlint-config.json",
            "pyproject.toml", "uv.lock",
        )),
    ]
    result["validation_source_sha256"] = {
        str(source.relative_to(ROOT)).replace("\\", "/"): hashlib.sha256(source.read_bytes()).hexdigest()
        for source in sources
    }
    return result, success


class SafeParser(argparse.ArgumentParser):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, allow_abbrev=False, **kwargs)

    def error(self, message):
        raise ValueError("Unsupported arguments")


def main(argv=None):
    try:
        parser = SafeParser(description=__doc__)
        commands = parser.add_subparsers(dest="command", required=True, parser_class=SafeParser)
        command = commands.add_parser("validate")
        command.add_argument("--template", required=True)
        command.add_argument("--output")
        args = parser.parse_args(argv)
        result, success = validate(args.template)
        if not success:
            result["error"] = "SUPPORTER_WORKLOAD_SOURCE_REJECTED"
        encoded = json.dumps(result, sort_keys=True) + "\n"
        if args.output:
            with Path(args.output).open("x", encoding="utf-8", newline="\n") as output:
                output.write(encoded)
    except Exception:
        print(json.dumps({"scope": SCOPE, "deployment_authorized": False,
                          "cost_gate": "NO_GO", "error": "SUPPORTER_WORKLOAD_SOURCE_REJECTED"},
                         sort_keys=True))
        return 1
    print(encoded, end="")
    return 0 if success else 1


if __name__ == "__main__":
    sys.exit(main())
