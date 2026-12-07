# Identity protection boundary (#322)

Plain Kotlin/JVM 25 domain module using the existing
`floating-lyric.kotlin-library` convention and its JUnit 5 dependencies. No Spring,
AWS/Firebase SDK, storage schema, credentials or new dependency is introduced.

## First TDD slice: observed RED then GREEN

The public seam is `PublicIssuerSignupGuard.decide`: a public signup may proceed
only on trusted catalogue and server alias-policy evidence. The first test asks
that a READY/current, version-matched, unreserved synthetic catalogue allow a fresh
signup without granting legacy ownership, a UUID or verification.

The root-owned runner established actual behavioral RED at
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i32/r01/terminal-receipt.json`,
SHA256 `651cd45f2965639dc61b78679efc69f050b518f05a40fa8ae8b4294ca53773c5`.
Its one test compiled and failed with `AssertionFailedError`: expected
`AllowFreshUnlinkedUnverified`, actual `Denied(AUTHORITY_NOT_ESTABLISHED)`.
The run recorded one failure, no errors/skips, original Gradle exit 1 and ordinary
Job-zero cleanup without force. This was a behavioral RED, not a build failure.

The root-owned GREEN run is recorded at
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i32/r02/terminal-receipt.json`,
SHA256 `f0604b52b6137b85f4d1aff8a7ef846b1d440aa135dd177052e550a24c3e5d18`.
It passed the original one test with zero failures/errors/skips, original Gradle
exit 0, ordinary Job-zero cleanup without force, closed evidence and stable
selected source/tool inputs. It proves this domain test, not configured-issuer
acceptance or a measured five-second hook deadline.

The implementation invokes the explicit server alias policy, binds its
nonempty version to trusted catalogue evidence and requires READY, nonempty
revision/watermarks, exact required-watermark equality and no retained owners.
Invalid/missing/unavailable evidence, any reserved/colliding owner set and ordinary
reader/policy exceptions return the same generic denial. Interrupted operations
restore the interrupt flag; JVM-fatal `Error` values are not caught or logged.
No alias/UID normalization is performed by the guard. The original behavioral
test body is retained, with new boundary controls added after the observed GREEN.
The r02/r03 production source was SHA256
`28918e8df085e7d151f37fa4111aedca5204cf6ed44be45621adbac695f8fe0f`.
Its guard predicates, policy invocation and exception handling are unchanged by
the subsequent defensive snapshot fix below.

## Additional controls: observed local pass

The additional tests check public decisions for reserved/colliding ownership,
unavailable/unpublished/incomplete or inconsistent trusted views, missing/invalid
aliases and policies, ordinary reader/policy exceptions, interrupt restoration
with test-thread cleanup in `finally`, and propagation of the same synthetic
VM-fatal error object. An independently keyed reader allows only a fixed expected
canonical alias/version pair; it is a decision control, not private call-count
verification. These are coverage controls for already implemented behavior, not
manufactured RED failures.

The root-owned r03 run compiled the module and passed all **27 test methods** with
zero failures/errors/skips, original Gradle exit 0 and Job zero, ordinary closure
without force, all original handles closed, closed evidence and stable selected
source/tool inputs. Its receipt is
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i32/r03/terminal-receipt.json`,
SHA256 `0b0d4f8c88427c9b0d8f0acbf1e27eca2a0fc4342444bdce26a5b0acd51571c3`.
The earlier one-test RED/GREEN runs are separate checkpoints, not additional
methods to add to this 27-method result. This is local domain evidence only.

## Immutable catalogue value: observed RED then GREEN

A reviewer identified that `CatalogueRead.Available` retained the caller's mutable
set reference. The added public-seam test creates a retained-owner view, clears
only the original backing set and requires signup still to be denied. Root's
r04 run compiled and executed all **28 tests**, with exactly one
`AssertionFailedError` in
`mutating a catalogue backing set cannot release a retained reservation()`:
expected `Denied(AUTHORITY_NOT_ESTABLISHED)`, actual
`AllowFreshUnlinkedUnverified`. The other 27 methods passed. Original Gradle exit
was 1 with ordinary Job-zero cleanup, no force, closed evidence and stable
selected source/tool inputs. The actual RED receipt is
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i32/r04/terminal-receipt.json`,
SHA256 `a0be17a3da7973e12be5a68e431a067c528848acfd6433efccccb0d2fc60b4d1`.

The fix makes `Available` a regular class with the same constructor
and property names. It owns a defensive `LinkedHashSet` copy and exposes it as a
JVM-standard-library unmodifiable set, with no data-class `copy` bypass. No guard,
policy, exception, dependency or storage-schema behavior is otherwise changed.
All 28 tests remain unchanged at SHA256
`d3e9fb03146a31d563b95ca455d8e45f5b98518c762a17511275dad415803200`.
The root-owned r05 run compiled and passed all **28 unique test methods**, with
zero failures/errors/skips, original Gradle exit 0 and Job zero, ordinary cleanup
without force, all original handles closed, closed evidence and stable selected
source/tool inputs. Receipt:
`artifacts/afdian-contract-discovery-338-20261204T172628Z/i32/r05/terminal-receipt.json`,
SHA256 `3201e1f777d51991039062e05b84f92f1973c85fa644812d69a061e42235f345`.
Current production source is SHA256
`8dc139c9519dbfaa81b542754d54a73349addce7cb65cbbd1b1c20d78012cd90`.
The earlier runs are separate checkpoints, not additional distinct methods.

This copy protects the value against backing-set mutation after construction.
It does not prove that a source read was atomic, complete, current or fenced
before construction, or that an issuer actually invokes this decision.

Target task (root controls the offline owned launcher/cache/toolchain):

```text
:libs:identity-protection:test --tests com.floating.lyrics.identity.protection.PublicIssuerSignupGuardTest --offline --no-daemon --max-workers=1 --console=plain
```

Use the repository's Gradle 9.5.1 distribution, pinned Java 25 toolchain and the
already provisioned Kotlin 2.3.21/JUnit cache. This module adds no external
dependencies. The recorded test runs use synthetic in-process catalogue/policy
implementations, not a live issuer, network or database.

## Authority and integration limits

`ReservationCatalogue` is a trusted read-only adapter boundary; its evidence must
never be constructed from signup metadata. Revision/readiness/watermark checks
establish only consistency of the supplied trusted view. Actual completeness,
freshness, atomic publication and writer fencing still require a real adapter;
matching test strings do not prove those operational properties. Revisions and
watermarks are opaque domain values, not a physical DynamoDB key/import format.
`LegacyUid` preserves the exact supplied string. The test's exact-spelling alias
policy is only a synthetic candidate; it is not an approved Cognito/production
canonicalization policy and does not define Unicode, case, Gmail-dot or
plus-address rules.

The result and collaborators expose no account/link/UUID/verification mutation.
The public request has no claimed UID, metadata exception flag or trusted-proof
constructor. This is a structural boundary, not a test of forged Cognito events,
retained-cohort/status import filtering or an installed issuer. Migration,
recovery and admin exception integration is explicitly pending; no
`allowMigration` shortcut or fabricated server grant is provided.

Explicit retained-cohort dispositions remain a later domain slice. Real DynamoDB,
Cognito handler/CFN, contract/codegen, authenticated operator and native callers
are separate aligned vertical phases, not completed by this initial decision
slice. No production catalogue or
configured issuer is wired. This is not whole-issue or real-issuer acceptance.
