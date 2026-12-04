"""Validate the reviewed bootstrap source locally; never authorize execution."""
import argparse
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import importlib.metadata
import io
import json
import logging
from pathlib import Path
import re
import sys

from offline_network import deny_network
from source_policy import reject_template_controls, require_supported

PINNED_LINTER = "1.61.0"
MAX_TEMPLATE_BYTES = 1_048_576


def strict_json(raw):
    def unique(pairs):
        value = {}
        for key, item in pairs:
            if key in value:
                raise ValueError("Duplicate property")
            value[key] = item
        return value

    def nonfinite(value):
        raise ValueError("Non-finite number")

    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=nonfinite)


def lint(raw):
    version = importlib.metadata.version("cfn-lint")
    if version != PINNED_LINTER:
        raise ValueError("Unexpected linter version")
    previous_logging = logging.root.manager.disable
    try:
        logging.disable(logging.CRITICAL)
        with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()), deny_network() as attempts:
            from cfnlint.api import lint as cfn_lint
            matches = list(cfn_lint(raw.decode("utf-8"), regions=["us-east-1"], config={
                "regions": ["us-east-1"], "include_checks": ["I"],
                "mandatory_checks": ["E", "W", "I"], "merge_configs": False,
                "config_file": str(Path(__file__).with_name("cfnlint-config.json")),
            }))
        if attempts:
            raise ValueError("Validation attempted network access")
    finally:
        logging.disable(previous_logging)
    diagnostics = {"errors": 0, "warnings": 0, "informational": 0, "ids": []}
    fields = {"E": "errors", "W": "warnings", "I": "informational"}
    for match in matches:
        identifier = match.rule.id
        if not re.fullmatch(r"[EWI][0-9]{4}", identifier):
            raise ValueError("Unexpected diagnostic identity")
        diagnostics[fields[identifier[0]]] += 1
        diagnostics["ids"].append(identifier)
    diagnostics["ids"] = sorted(set(diagnostics["ids"]))
    return version, diagnostics


def validate(path):
    with Path(path).open("rb") as source:
        raw = source.read(MAX_TEMPLATE_BYTES + 1)
    if len(raw) > MAX_TEMPLATE_BYTES:
        raise ValueError("Unsupported source size")
    value = strict_json(raw)
    if not isinstance(value, dict):
        raise ValueError("A template object is required")
    reject_template_controls(value)
    version, diagnostics = lint(raw)
    success = not any(diagnostics[key] for key in ("errors", "warnings", "informational"))
    if success:
        require_supported(value)
    result = {"scope": "offline-source-validation", "deployment_authorized": False,
              "region": "us-east-1", "template_sha256": hashlib.sha256(raw).hexdigest(),
              "template_bytes": len(raw), "cfn_lint_version": version,
              "network_attempts": 0, "diagnostics": diagnostics}
    return result, success


class SafeParser(argparse.ArgumentParser):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, allow_abbrev=False, **kwargs)

    def error(self, message):
        raise ValueError("Unsupported command arguments")


def main(argv=None):
    result = {"scope": "offline-source-validation", "deployment_authorized": False,
              "error": "BOOTSTRAP_SOURCE_REJECTED"}
    try:
        parser = SafeParser(description=__doc__)
        commands = parser.add_subparsers(dest="command", required=True, parser_class=SafeParser)
        command = commands.add_parser("validate")
        command.add_argument("--template", required=True)
        command.add_argument("--output")
        args = parser.parse_args(argv)
        result, success = validate(args.template)
        if not success:
            result["error"] = "BOOTSTRAP_SOURCE_REJECTED"
        encoded = json.dumps(result, sort_keys=True) + "\n"
        if args.output:
            with Path(args.output).open("x", encoding="utf-8", newline="\n") as output:
                output.write(encoded)
    except Exception:
        print(json.dumps({"scope": "offline-source-validation", "deployment_authorized": False,
                          "error": "BOOTSTRAP_SOURCE_REJECTED"}, sort_keys=True))
        return 1
    print(encoded, end="")
    return 0 if success else 1


if __name__ == "__main__":
    sys.exit(main())
