# Identity hook stream boundary (#322)

This is a minimal JVM module, not the old Spring HTTP/auth container and not an
AWS deployment. It uses the existing plain Kotlin-library convention (Java 25,
Kotlin 2.3.21/JUnit) and the shared identity-protection domain.

## Stream seam: observed initial RED then GREEN

`PreSignUpStreamHandler` implements the actual Lambda Java `RequestStreamHandler`
interface. Its only constructor requires trusted server configuration and an
injected domain guard. There is deliberately **no no-argument AWS bootstrap**,
default empty catalogue, environment-selected test policy or deployable ZIP task.
Root owns settings inclusion and later real adapter/bootstrap wiring. Do not
publish a working AWS entrypoint until that wiring exists and has been reviewed.

The one test invokes real input/output byte streams and an implementation of the
actual Lambda `Context` interface. A trusted synthetic pool/client, a test-only
server alias policy and READY/current empty catalogue should return the entire
Cognito event with all confirmation/verification flags false. The email alias is
in `request.userAttributes.email`; the fixture's opaque `userName` is deliberately
different. A bounded additive field must survive. There is no API Gateway/HTTP
status-code envelope or invented SDK success.

Root's actual stream RED is recorded at
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i33/r02/terminal-receipt.json`,
SHA256 `680efb8fd45e8df85b34d73e7544ec1a2770c0cec345b35c0431fd25870d80bc`.
The single test compiled and failed with the intended `AssertionFailedError`:
the fresh-case no-throw expectation encountered the baseline's generic
`SignupDeniedException`. The run recorded original Gradle exit 1, one failure,
zero errors/skips, ordinary Job-zero closure without force and stable selected
source/tool inputs. This is behavioral RED, not a build/configuration failure.

Root's initial GREEN is recorded at
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i33/r03/terminal-receipt.json`,
SHA256 `93f9484171b87e66c7c9c7aebf228dd103e24b3dc6a6059a337cc1357978d715`.
It compiled and passed the original one test with zero failures/errors/skips,
original Gradle exit 0, ordinary Job-zero closure without force, closed handles
and stable selected source/tool inputs. That test file was SHA256
`9334e39a08b4a78c6d5d9a2bf45b96bb128259c80093e4c2d0a10d4af72a44f8`.
This establishes that stream scenario, not whole-issue or real issuer acceptance.

## Unicode regression: observed RED then GREEN

Strict UTF-8 byte decoding alone did not reject a JSON-escaped unpaired UTF-16
surrogate. The one added test sends a literal ASCII JSON escape as the email
alias, with a READY empty catalogue and exact synthetic policy, and expects safe
denial. Root's actual two-test r04 run had exactly one `AssertionFailedError` in
`escaped unpaired surrogate cannot establish a signup alias()`; the original
fresh-stream test passed. Receipt
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i33/r04/terminal-receipt.json`
has SHA256 `36414d10a9cfe5d7bbc8ed11eb1fb118f5bd3d9b8a9b05077514a20b866f4fe3`.
Original Gradle exit was 1 with ordinary Job-zero closure, no force, closed
handles and stable selected source/tool inputs. This was an actual behavioral
RED; no compiler failure or fake issuer response is substituted for it.

The minimal fix traverses the bounded parsed tree before the guard decision,
checking every object key and string value, including nested arrays and unknown
additive fields. It rejects lone high/low surrogates and preserves valid astral
pairs without normalization, canonicalization or rewriting. The traversal is
iterative, bounded by the existing parse constraints and charged to the same
non-resetting invocation admission. All other handler/guard logic is unchanged.

The two-test checkpoint used SHA256
`72dad6f79559307b99ee67325de642e480e2046c18662bcea5b2eea936e8b90a`.
Root's actual r05 GREEN passed both methods with zero failures/errors/skips,
original Gradle exit 0, ordinary Job-zero closure without force, closed original
handles/evidence and stable selected source/tool inputs. Its receipt is
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i33/r05/terminal-receipt.json`,
SHA256 `2f0361d86f7647be31288b9ab119af33f3ea338793ac6d65836ce473a5dec321`.
These earlier runs are separate checkpoints, not extra methods to sum into the
next result. No compiler/test/runtime was run by this worker.

## Broader public-seam controls: 39 methods passed locally

The current test file retains the original two methods and Context fixture and
adds 37 controls for already implemented behavior, with production main frozen at
SHA256 `5401b728512f6dff4466e4bc459cd3fb0a4b23a22dde44dd787220a53252ff6b`.
No additional RED is manufactured for behavior already correct.

Executed coverage includes valid astral alias/metadata preservation; retained,
colliding and unavailable authority; metadata/validation-data exception forgery;
wrong pool/client/source/version and malformed JSON types; duplicate/trailing,
nonobject/null, malformed UTF-8, large/deep and invalid decoded-Unicode events;
known grant-flag resetting/type denial; repeat rejection followed by legitimate
fresh flow; and concurrent reserved/mixed fresh requests on the same component.
Failure controls exercise input/output/flush IO, interruption restoration with
thread-flag cleanup in `finally`, synthetic VM-fatal error propagation and safe
generic denials without causes, suppressed payloads or Context logger output.

The deadline controls use scripted Context reports and stream read signals,
including initially expired, decreasing, and later increasing reports. Public
stream counters establish no payload read under an initially expired admission.
They do not fake a production clock, sleep, assert exact elapsed latency, or prove
that a rising Context report widens/does not widen the real five-second clock cap.
The frozen source's initial cap and real bootstrap deadline remain separate
qualification concerns. A fatal-error sentinel is deliberately thrown in-process;
it is not a claim to have induced an actual JVM resource failure.

Parallel tests use four workers, a start barrier, result collection and teardown
within one shared five-second test-coordination envelope. They add no per-request
service/queue allowance or helper wait extension. They exercise component reuse,
not Cognito retries, distributed saga uniqueness, DynamoDB publication/fencing or
real issuer concurrency. No mutation/publication interface is added. Output-stream
failure denial is not claimed to undo bytes already accepted by a failing stream.

Root's actual r06 run passed **39 tests, zero failures/errors/skips** with original
Gradle exit 0, ordinary Job-zero cleanup, no force, all original handles closed,
closed evidence and stable selected source/tool inputs. The raw terminal receipt
SHA256 is `d645b9c4f0a2e41d783b97743a5d5f28c63534b8cd0fb426ce0c24b3a1a37698`.
[The derived local summary](verification/local-stream-checks.json) preserves the
actual method results and tested code/build hashes; it is not fabricated issuer
output or a substitute for the retained original process receipt. This README
and that summary were updated after the run; no tested code or dependency changed.

These checks do not qualify production alias policy, retained cohort/status imports,
configured issuer, cost, real SDK timing, hard preemption or cold/warm p99.

Target task under root's owned offline launcher (do not use `--write-locks`):

```text
:services:identity-hooks:test --rerun --tests com.floating.lyrics.identity.hooks.PreSignUpStreamHandlerTest --offline --no-daemon --max-workers=1 --console=plain -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.daemon.useFallbackStrategy=false
```

## Inspected build/API basis

Exact existing cached pins are Lambda Java core 1.4.0, tools Jackson
databind/core 3.1.4 and Jackson annotations **2.21**. The latter is the actual
core lock and Jackson 3.1.4 module-metadata requirement; annotations 2.22.0 was
not present and is not silently substituted/downloaded. Direct dependency
versions are strict; all configurations have dependency locking enabled. The
root-generated hook lock is 4,776 bytes, SHA256
`1b6f8e09a6465402955e4a5edba97beeaedb20bfcc5215c7069a02933e4f7867`,
and is unchanged by this source slice. The failed original resolution and the
separate prepared-state readback are not retroactively called successful runs.
No dependency lock or generated wire model is hand-authored here.

Read-only inspection of the actual cached class files confirmed the stream
handler signature, Context/Logger methods and Jackson tree-reading APIs. The
fixture uses the same `JsonMapper.builder().build()` pattern as existing core
tests. No Java/Gradle/runtime process was launched for that inspection.

## Implemented guards and remaining authority limits

The component requires event version `1`, nonblank common context strings,
exact trusted pool/client and the fixed `PreSignUp_SignUp` source. It reads the
email attribute, not the opaque `userName`, for the domain decision. It accepts
no metadata/validation-data/claimed-UID or input-verification exception. Unsupported
migration/admin/federation sources stay denied until real server-proof integration.

Input is capped at 256 KiB and decoded with strict UTF-8; decoded keys and string
values must also contain valid Unicode scalars. Jackson rejects duplicate
keys and trailing tokens and caps depth at 32, token count at 16,384, field names
at 1,024 characters, strings at 32,768 and numbers at 128 characters. These are
component resource limits, not a production alias policy or physical data schema.
Compatible bounded additive fields remain in the raw JSON tree; security context,
request/attribute/response objects, email text and known grant-flag types are
checked rather than projected into a public closed DTO. Big-number tree options
avoid silently rounding additive numeric data. Output is capped at 256 KiB plus
1 KiB. All three known auto-confirm/auto-verify flags are set false; malformed
flag types deny. No alias is moved or verification/UUID/link allocated by this
component. All ordinary exceptions become a fresh generic denial without cause,
payload or event logging; interruption is preserved and VM-fatal `Error` escapes.

One non-resetting admission starts on method entry and takes the smaller of five
seconds and the initial Lambda Context remaining time. The same admission is
checked throughout input, JSON initialization/parsing, context validation, domain
lookup, serialization, chunked output and final flush; observed late completion
is rejected. JSON initialization is lazy inside admission, with publication
semantics rather than a separate initialization queue allowance. There is no
separate service/queue budget or test clock override.

These are cooperative checks, not a mechanism to forcibly preempt an arbitrary
blocking stream/adapter. The real bootstrap/adapter still needs deadline-aware SDK
timeouts and inclusive initialization accounting. Already-injected dependency
construction, JVM/class initialization, real SDK/issuer cold/warm behavior and
identity-hook p99 remain **unqualified**. The first test cannot establish them.

The catalogue view is synthetic test evidence, not proof of actual completeness,
freshness, atomic publication or writer fencing. No physical key/import schema,
public DTO/API, app token issuer, UUID/link/verification allocation, production
catalogue or public catalogue-enumeration endpoint is introduced. This module
does not complete #322, #299, trusted recovery/provider migration, CFN wiring,
real issuer acceptance or the cost gate.

Parent DAT-001 blocks physical schema/import implementation before authoritative
all-source inventory; synthetic fixtures are not an exemption. Production
DynamoDB composition/bootstrap and production alias-policy selection remain
NO_GO. A CFN source candidate may require an externally supplied reviewed guard
artifact/readiness gate, but this injected class alone is not such an artifact.

## Primary contract references

- [Lambda Java handler interface](https://docs.aws.amazon.com/lambda/latest/dg/java-handler.html):
  the stream interface owns byte parsing/serialization, with no HTTP response DTO.
- [Cognito pre-sign-up](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-pre-sign-up.html):
  attributes are request data; automatic verification can move an existing alias.
- [Trigger lifecycle and common event](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-working-with-lambda-triggers.html):
  return the whole event; the synchronous five-second deadline is fixed, and
  additive fields may appear. Error text must remain safe for callers.

The parent issue and the source-only
`staging/afdian-native-ui-27/identity-protection-322-seam-audit.md` remain the
integration authority, not AWS examples that automatically verify client input.
