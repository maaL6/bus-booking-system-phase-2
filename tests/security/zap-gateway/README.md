# Bus Booking gateway passive ZAP

The [GitHub Actions workflow](../../../.github/workflows/bus-booking-zap-passive.yml)
runs on pull requests into `main` and on demand. It builds the checked-out backend
and gateway with the project's Compose files. The test overlay starts disposable
PostgreSQL, Mailpit and Redis, binds the gateway to a random loopback port, keeps Mailpit on the internal data network,
and enables a throwaway bootstrap account. HTTPS is verified with the fixture
certificate. The CORS checks use a configured fixture origin.

The test client records registration, login, user identity, profile, catalogue,
booking, cancellation and role-management traffic from the HTTPS gateway.
Assertions cover two independent USER identities, ADMIN and SUPER_ADMIN, denial
paths, CORS, HSTS, no-store on selected private responses, and ownership and seat
state by API readback. A receipt records the expected and actual status of each
case. Every business method–path pair in `docs/openapi.json` must have at least
one response reconciled with ZAP history. The denominator is restricted to
`/api/`; preflights are included as additional cases.

ZAP runs in its own container with networking disabled. It imports the captured
HAR without resending requests, drains the passive queue, and exports history and
the native report. Unique gateway request IDs distinguish otherwise identical
transactions. A synthetic HTML response provides an independent detector control.
Alerts are counted at operation level, since ZAP can coalesce findings across
cases on the same URL. Raw traffic, request IDs, OTPs, tokens and logs remain in
temporary storage. CI publishes only the filtered receipt and summary.

The gate fails for a missing business operation, a failed HTTP assertion or a
High passive alert. Medium, Low and Informational alerts appear in the summary
for triage. A failed fixture, detector control, history check or teardown is an
execution error. Scope is the Compose gateway and backend with test data. A full
deployment and frontend E2E assessment requires its own evidence.

To run locally with JDK 21, Python 3.13, OpenSSL, Docker and Docker Compose 2.24.4+
from a clean checkout, pass a fresh output directory outside the repository.

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests/security/zap-gateway
bash tests/security/zap-gateway/run.sh /tmp/bus-booking-zap-result
```
