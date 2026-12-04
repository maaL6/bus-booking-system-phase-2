# Bus Booking API Semgrep classroom suite

The assignment baseline is `82c2d32a42cdb037eb8f2451c284e52fd4c8cf56`. The suite uses Semgrep CE 1.176.0 and local, versioned rules. The candidate scan covers all tracked Java production files from the backend and gateway and both gateway application YAML profiles. It scans full files with no diff filter, disables inline suppression, and checks the actual scanned targets against the baseline inventory. The backend properties and Compose configuration inform the source review. The scan makes no claims about resolved deployment overrides or arbitrary call paths.

The candidate also runs selected existing Java 21 Maven component tests with in-memory or mocked dependencies. Review the source anchors below against the assignment SHA. Run all scenarios with the same workflow revision and use the two candidate checks for the candidate verdict. Treat fixture jobs as synthetic controls.

## Coverage and expectations

- **API1:2023 — Broken Object Level Authorization. Applicable.** Booking get/cancel/history and admin booking queries are material. `BookingController` delegates to `BookingService`. `BookingServiceTest` expects owner access and denial for another user. The cancellation denial must leave seats unchanged at the component boundary. Scope excludes executed persistence and gateway-path evidence.
- **API2:2023 — Broken Authentication. Applicable.** `SecurityConfig`, backend `JwtService`, and gateway `EdgeJwtVerifier` are distinct decision points. `AuthServiceTest` expects no token for inactive, unverified, or wrong-password cases. The suite does not establish integrated token agreement between ingress and backend.
- **API3:2023 — Broken Object Property Level Authorization. Applicable.** `UpdateProfileRequest` and `UserResponse` define the profile input/output boundaries. `UserServiceTest` expects only profile data to use the dedicated update port and avoids reactivation of an account changed concurrently. Serialization and the persisted field set remain unverified.
- **API4:2023 — Unrestricted Resource Consumption. Applicable.** `PagingTest` expects page size limits and safe offsets. The gateway `application.yaml` defines request size/rate limits. This suite leaves effective edge limit enforcement and Redis failure behavior unverified.
- **API5:2023 — Broken Function Level Authorization. Applicable.** The candidate source must not match either public Spring access policy rule. These patterns cover the default-public fallback and the exact broad admin matcher. `RoleManagementServiceTest` expects only permitted super-admin role changes. Other matcher overloads, equivalent configurations, route rewrites, and the persisted outcome through the gateway are outside this evidence.
- **API6:2023 — Unrestricted Access to Sensitive Business Flows. Applicable.** `BookingService` controls reservation cutoff and idempotency. `BookingServiceTest` expects no new reserve operation on a replay with the same intent and refuses unavailable seats. Effective duplicate/precondition behavior under gateway and database integration remains unverified.
- **API7:2023 — Server Side Request Forgery. Not applicable to the inspected request-to-outbound-destination paths.** Gateway routes in `gateway/src/main/resources/application.yaml` use the deployment-configured backend URI. Email delivery uses a configured SMTP service in `EmailVerificationConfig` and `SmtpEmailVerificationSender`. This decision depends on the checked-in routes and integrations at the assignment SHA.
- **API8:2023 — Security Misconfiguration. Applicable.** The gateway health management defaults are in `gateway/src/main/resources/application.yaml`. The literal wildcard exposure rule must produce no candidate finding. It covers the literal YAML shape and leaves runtime exposure and alternate forms unverified.
- **API9:2023 — Improper Inventory Management. Applicable.** Compare `docs/openapi.json`, gateway route predicates, registered Spring controllers, and the documentation enable flags in `SecurityConfig` and gateway YAML. The suite does not execute an inventory reconciliation or verify staging profile exposure.
- **API10:2023 — Unsafe Consumption of APIs. Applicable to the configured external email integration.** `SmtpEmailVerificationSenderTest` uses a fake mail transport and expects a delivery failure without raw transport details crossing the application boundary. The edge-to-backend transport and live dependency timeout behavior remain unverified.

The checked source patterns use CWE-862 for a missing authorization gate where the matcher establishes that cause. Actual product findings require individual source triage. A CWE is undetermined when the evidence leaves the cause open.

## Reproduce and inspect

From a clean checkout of the submission with assignment history, install Java 21, Python 3.12, and Semgrep 1.176.0. Run this command with a fresh output directory for each attempt.

```sh
python3 -m pip install semgrep==1.176.0
python3 security/semgrep/run.py --scenario candidate --output /tmp/bus-semgrep-candidate
```

Repeat with `reference`, `blocking`, and `missing-evidence` as needed. The reference is a harmless static fixture. The blocking fixture contains the public fallback source pattern. The missing-evidence fixture omits one required rule-test record. A valid policy or assertion failure exits 1. Unusable or missing evidence exits 2. Both block their own job. Compare corresponding candidate or reference JSON records by revision, rule digests, targets, findings, component cases, and verdict. Each CI job uploads its sanitized `verdict.json`, including diagnostics on a blocked gate. Synthetic control jobs can make the workflow red by design. Use the two jobs named `Semgrep gate (candidate-1)` and `Semgrep gate (candidate-2)` to assess the candidate.
