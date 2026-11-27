# Private response cache regression

This suite checks SEC-A06-03 on an authenticated user's profile and an owned booking.
[cases.json](cases.json) declares both response contracts. The runner builds this
checkout's backend and starts a disposable PostgreSQL database and Mailpit through
the repository's [fixture launcher](../run.py). It waits for readiness, creates a
verified fixture user, and uses a separate catalog and reservations for each run.
The request reads a known owned record on loopback. Identity and Cache-Control are
checked on the same application HTTP response.

## Run from a clean checkout

Use Python 3.13, JDK 21 and Docker. On macOS set
`export JAVA_HOME=$(/usr/libexec/java_home -v 21)` if necessary. The runner builds,
starts, seeds and stops the fixture as one operation. Each output directory must be new.

```sh
out=$(mktemp -d "${TMPDIR:-/tmp}/bus-pr-receipts.XXXXXX")
python3 tests/security/pr-regression/run.py --out "$out/both"
python3 tests/security/pr-regression/run.py --case profile-read --out "$out/profile"
python3 tests/security/pr-regression/run.py --case booking-read-owner --out "$out/booking"
python3 tests/security/pr-regression/run.py --verify "$out/both/receipt.json"
python3 tests/security/pr-regression/run.py --case profile-read --verify "$out/profile/receipt.json"
```

The fixture launcher stops its JVM and removes its own containers and volumes.
Ctrl-C requests cleanup and a receipt on an interrupted run. Inspect `cleanup.processes`
and `cleanup.containers` in the receipt to verify cleanup. The `--verify` command
requires a ready backend, completed cleanup and a PASS row with matched identity
and `no-store` for each requested case. The receipt records build
readiness, commit SHAs, case status, reason, identity-match result and normalized
Cache-Control directive names. It omits credentials, raw header values, raw JSON and
seed identifiers. A matched identity without `no-store` is `REGRESSION`. A wrong
status, media type or identity is `MISSING_EVIDENCE`. Fixture or execution failures
return `EXECUTION_ERROR`.

## Run on a new PR

Create your head branch from `codex/bus-booking-pr-suite` and open a PR against that
branch. The workflow uses the same two-case command and uploads the receipt on red
and green jobs. In the run, open the artifact for the current attempt and confirm
`revisions.baseSha`, `headSha`, `testedSha`, PR number and run ID before reviewing
the two case rows. `testedSha` is the synthetic PR merge commit checked out by the job.

The qualification draft records the healthy, missing directive, wrong response and
recovery controls as successive head commits. The suite branch is the reusable base.
