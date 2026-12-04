# Packaged exact-model restriction rehearsal

This standard-library Python command reuses the existing local HTTP/process
runner with a distinct exact-tuple catalog and full expected-policy projection.
It runs real JVM classes extracted from the selected ZIP, not test-classpath
copies. No dependency installation, AWS/provider API, UI or paid work is involved.

Build with the pinned JDK 25, then choose a **new** output directory:

```powershell
.\gradlew.bat :services:core:lambdaZip --offline --console=plain --no-daemon
python tools/model_restriction_rehearsal/verify.py `
  --java '<JDK25>/bin/java.exe' `
  --zip services/core/build/distributions/core-local-lambda.zip `
  --output '<new-absolute-evidence-directory>' `
  --legacy-zip '<verified-old-format1-lambda.zip>'
```

The optional old ZIP must be a known real old runtime. Without it, the receipt
explicitly records that old-binary execution was not performed. The source-owned
format-1 fixture files are copied to fresh cohorts; no original fixture/store,
archive or unrelated process is deleted or overwritten.

The runner checks model-only disable during normal-source outage, full-policy
equality across duplicate tuples/colliding IDs, absent/reappearing targets,
conditional ETags, restart, same-operation retry, cross-action conflict, mixed
global/model restrictions, old immutable journal preservation, and optional
actual old-binary read/rejection. Each CLI exit is checked, including expected
denials; not every command is a success response. Both owned HTTP processes are
stopped in `finally`; commands, bodies/headers, JAR/source/fixture hashes and
receipt are retained. Both Python sources must remain unchanged during the run.

Run the original `tools/restriction_rehearsal/verify.py` separately to retain its
global-only packaged scenarios. Neither runner proves IAM/cloud durability,
protected audit access, clear/reconciliation, disaster restore, transactional
dispatch, paid provider/native acceptance or collision-safe Flutter selector UI.
