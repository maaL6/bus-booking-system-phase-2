# Baseline: cc0ac245

- Target: `cc0ac2451227971367de9c7f9153f908c0c8d315`.
- Harness: `a5dac0c80896a33aa4ee64e42649f7170c311d82`.
- [GitHub Actions run](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/48511555739). Results use isolated GitHub-hosted runners with the target's development Compose deployment and synthetic accounts, not production.
- [Test artifacts](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/48511555739): `independent-regression`, `independent-sast`, `independent-dast`.

## Results

- Target Java suite: 282 tests passed; zero failed, errored or skipped.
- Semgrep: three Java rules scanned 194 files. One rule flagged `SpringDataLocationRepository.search`: the native locations query has no limit. Gate failed. This is evidence of an unbounded query, not a measured denial-of-service impact.
- ZAP: anonymous, USER and ADMIN scans completed; 39/39 OpenAPI operations were observed in traffic for each role. An observed request does not establish successful access or behavioral coverage. Operations with at least one 2xx response were 3/39 anonymous, 5/39 USER and 12/39 ADMIN. Five explicit anonymous checks passed; USER received 403 and ADMIN 200 for `GET /api/admin/bookings`.
- ZAP raised one High/Low-confidence Path Traversal alert on `POST /api/admin/locations`, `address`, with no file-content evidence. The location controller and service normalize the address and pass it to the location repository. This alert is unconfirmed, not a proven exploit; independently reproduce or dismiss it before treating it as a confirmed vulnerability. 662 informational alerts were also recorded.
- ZAP traffic also observed HTTP 500s on six GET operations. Fuzzing can cause malformed requests; the triggering requests and causes have not been independently classified. Follow up rather than treating the counts as proven vulnerabilities.

## Missing gateway and deployment risks

The target contains no `gateway` module. Its `compose.yaml` publishes backend `8086:8085`, PostgreSQL `5435:5432`, and Mailpit `8026:8025`, and runs the backend with the `dev` profile. The checked-in backend settings do not establish a TLS listener. Without external TLS termination and network restrictions, these exposed ports can transmit credentials over HTTP or expose database/mail services. This is a repository-configuration risk, not proof that any real deployment was publicly exposed; external infrastructure was not examined. The backend itself does contain auth endpoint rate limiting and deny-by-default authorization.

## Coverage limits

This baseline is for the specified commit and harness version. It is not a claim of complete security coverage. The independent DAST exercises ZAP's generated requests, not every product workflow; ADMIN and USER success checks cover only selected paths. The three SAST rules are the backend-applicable rules from the legacy Semgrep gate, not an exhaustive rule set. The old component, passive ZAP and staging suites were not all ported or executed: they include fixed-baseline checks and tests relying on later application/gateway internals.

A local comparison of the target's Surefire XML from the earlier equivalent Java run against the legacy Semgrep gate found 22/34 backend selectors by class/method name, and 0/28 gateway selectors. The missing selectors have no matching testcase in that evidence, and matching names do not prove matching assertions. `inventory.py` regenerates this comparison for future runs; wildcard selectors count one class, so these are selector counts, not counts of test cases.
