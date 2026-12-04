# Packaged baseline-scoped clear rehearsal

Exercise one actual Lambda ZIP as separate local CLI processes and loopback HTTP
servers, with immutable artifacts built and independently verified by the
existing offline contract tool against real pinned Git blobs. This is synthetic
local evidence, not AWS/IAM, protected cloud retention, paid admission, a trusted
release signature, an active-pointer transaction, or #318 acceptance.

Prepare the contract repository's locked `tools/config_artifact` environment as
documented there. Then use JDK 25, uv, an already-built Lambda ZIP, committed
Spring fixture sources and the exact schema repository commit:

```powershell
$spring = 'D:/path/to/spring'
$contract = 'D:/path/to/openapi'
$sourceCommit = git -C $spring rev-parse HEAD
$schemaCommit = git -C $contract rev-parse HEAD
python tools/baseline_clear_rehearsal/verify.py `
  --java 'D:/path/to/jdk25/bin/java.exe' `
  --zip 'D:/path/to/frozen/core-local-lambda.zip' `
  --output 'D:/path/to/new-private-evidence-directory' `
  --uv (Get-Command uv).Source `
  --config-repo $spring --config-commit $sourceCommit `
  --schema-repo $contract --schema-commit $schemaCommit
```

The output directory must not exist. The tool uses no AWS/provider credentials,
network package resolution, paid calls or production mutation. It reads only
committed fixture blobs, not dirty worktree bytes. Supplied pins are explicit
local review inputs; this tool does not authenticate their Git origin. Run the
full offline build and freeze/hash its ZIP separately when claiming a source-to-
runtime binding; a caller-supplied ZIP is not itself proof of that binding.

The receipt records exact commands/exits, artifact builder and verifier output,
CLI audit receipts, full HTTP bodies/headers and validators, and owned-server
exit readbacks. It checks the input ZIP, executed JAR inventory, tool sources,
immutable artifacts and old/new journal records for changes. The shared base
runner is also a hashed input. A failure retains execution progress but does not
produce a passing receipt.

Optionally supply both `--legacy-zip` and its external `--legacy-zip-sha256` to
execute the actual earlier model-only binary: it must read its format-2 state
and reject format-3 clear state without mutation. Without those inputs, no
old-binary execution is claimed. Its ZIP and extracted JARs are hash-bound too.

Scenarios cover exact-baseline clear, receipt/time-preserving retry, effective
200/304 transitions with unconditional full-body checks, an unreadable serving
copy and repair, restart, a different enabled baseline remaining restricted,
an explicitly disabled baseline remaining disabled, stale reconciliation,
changed-proof conflict and an old clear retry after a newer independent disable.
Wrong external source-commit, schema and artifact pins must be rejected without
storage mutation. CLI and HTTP JSON are reparsed with unique-key/nonfinite
rejection and type-sensitive policy comparison. Each acknowledged operation must
match one exact atomic audit event as well as its independent journal record.
The JVM tests separately cover deterministic pending-journal failure/retry and
malformed state; this packaged tool does not claim to inject an OS/cloud fault.
