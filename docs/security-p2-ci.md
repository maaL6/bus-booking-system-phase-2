# Bus Booking security CI

Push a product commit to the integration or default branch, or open a pull request against `main`. The **Security regression** workflow checks out the event commit. For pull requests the event commit is GitHub's proposed merge revision. The workflow checks out the public shared framework in a separate directory at `FRAMEWORK_REVISION`, a full commit SHA in the workflow. It needs only repository read permissions.

Product-owned scope and journeys live under `tests/security/`. The shared pilot specifications, fixtures and authorization matrix live under `tests/security/suites/bus_booking/` in the pinned framework checkout. Update the pin in a reviewed product change after comparing the relevant qualification receipts. The product API inventory check catches a pilot matrix that has drifted from the product OpenAPI contract.

## Run from a product checkout

Run the native suite from a clean checkout with Python 3.13.2, Java 21, Docker and the Maven wrapper. For repeatable dependency identities, seed the Docker image aliases from the immutable references in the workflow.

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 tests/security/run.py --validate
python3 tests/security/run.py --mode full --output target/security/local-full
```

Use `--mode long` for temporal and concurrency coverage. Use `--require-acceptance` to make unresolved product release decisions fail the command. A manual workflow dispatch exposes these two choices when the workflow is available on the default branch.

## Read the assessment

Open the **Security regression** run for the product SHA. The job summary shows the native assessment. Download the `bus-booking-security-<mode>-<attempt>` artifact to inspect `runtime.json`, the original filtered native result and manifest, v2 receipts, pilot comparison and teardown. The v2 receipt names each source artifact by SHA-256. The native execution exit gates the job by default. A separate opt-in acceptance gate can withhold release approval even after successful execution.
