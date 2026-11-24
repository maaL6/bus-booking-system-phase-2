# Bus Booking P0 and P1 security acceptance

This review uses the 28 requirements and CWE mappings in the [assessment scope](security-assessment-scope.md), the executable assertions, evidence IDs and controls in the [suite manifest](../tests/security/scope.json), and product-native execution evidence. The broader objective catalogue supplies context for requirements outside this 28-objective scope. [Security objective catalogue](security-objectives.md)

The matrix records the disposition of each objective. PASS denotes acceptance within the documented product test scope. REVIEW denotes a specific decision or corroboration still required. MISSING denotes a required evidence lane without a result. The product release acceptance gate also evaluates passive baseline compatibility, alert triage, contract drift and authenticated Active DAST. The shared pilot results do not replace the product gate. [Runbook and verdict rules](security-runbook.md#cổng-nghiệm-thu-bảo-mật)

## Objective matrix

| Objective | CWE | Disposition | Evidence and remaining acceptance criteria |
| --- | --- | --- | --- |
| SEC-A01-01 | CWE-862 | PASS | MockMvc exercises the actual security chain. The HTTP matrix checks anonymous rejection, USER/ADMIN/SUPER_ADMIN decisions and persisted role changes. Reuse of a prior token after demotion proves that authorization uses the effective backend role. |
| SEC-A01-02 | CWE-639 | PASS | Independent owner and second USER cover detail, history and cancel. Both admin roles supply the permitted controls. The booking suite checks owner isolation and restored seats in persisted state. |
| SEC-A01-07 | CWE-276 | PASS | Registration defaults to USER and rejects privilege fields. Lower-privileged role changes and an unlisted method are denied. |
| SEC-A02-04 | CWE-260 | PASS | The checked production and development password properties resolve through environment variables. The test profile contains a fixture default. This source acceptance covers the repository configuration. |
| SEC-A02-05 | CWE-547 | REVIEW | JWT / OTP secrets are injected and rate properties are externally configurable. The limiter rejects invalid configuration. OTP TTL, resend cooldown and maximum attempts remain constants, and the BCrypt cost is governed by code. Record the accepted policy values and whether each must be operator-configurable for the deployed profile. |
| SEC-A03-01 | CWE-1329 | PASS | Maven-managed or explicit dependency versions and Docker image references can be replaced. The requirement evaluates updateability of the in-scope software components. |
| SEC-A04-05 | CWE-759 | PASS | The unit and runtime checks validate randomized BCrypt salts for equal passwords and successful hash verification. |
| SEC-A04-06 | CWE-916 | PASS | Runtime BCrypt hashes meet the work factor specified in the suite. The reviewed condition is the algorithm and cost configured for this application. |
| SEC-A05-01 | CWE-89 | REVIEW | The Spring Data annotations use fixed query text and bind named parameters. The role and OTP JDBC adapters bind positional placeholders. The catalog test covers optional filters and the location journey covers a name with a quote. Record a complete endpoint-input-to-query mapping, including which fields can affect query construction and pagination, before clearing the static review. |
| SEC-A05-04 | CWE-93 | PASS | Registration and resend reject CR/LF-containing recipient input. Mailpit records no delivery from these cases and verified registration supplies the successful control. |
| SEC-A06-01 | CWE-598 | PASS | Auth capture traces login and email verification fields in JSON and JWT in the Bearer header. The contract check finds no credential query parameter, and offline HAR reconciles the captured requests. |
| SEC-A06-03 | CWE-525 | MISSING | Login, authenticated profile and booking responses supply backend `no-store` evidence. Both product worktrees and the configured project sources lack a pinned frontend revision and startup instructions. The required browser record is missing. Exercise sensitive views through the product frontend and capture cache state plus revisit behavior after logout or back navigation. |
| SEC-A06-05 | CWE-602 | MISSING | The packaged backend and integration suite deny ineligible bookings and enforce seat, state and authorization invariants. The required browser run must drive the real booking path and correlate the rejected and permitted browser actions with backend decisions and persisted state. |
| SEC-A07-01 | CWE-613 | PASS | The product tests cover invalid Bearer input, valid identity and exact JWT expiry at the service boundary. Application-client expiry coverage is independent of scanner session expiry. |
| SEC-A07-03 | CWE-307 | PASS | Live login throttling and OTP single-use run with accepted-credential controls. Unit and HTTP regressions cover quota boundary, concurrency, reset, and forwarded-header handling. |
| SEC-A07-05 | CWE-259 | PASS | The bootstrap path uses an external password and explicit opt-in. Disabled bootstrap needs no credential. The active fixture tests successful bootstrap and failed password verification. |
| SEC-A08-02 | CWE-427 | REVIEW | The product Dockerfile resolves `java` through PATH. The JAR-based local CI fixture does not run that Dockerfile. Capture the built runtime image digest, effective UID, resolved binary, and ownership and writability of each effective PATH component under the deployment configuration. |
| SEC-A08-03 | CWE-502 | REVIEW | JWT verification restricts HS256 and validates key, issuer and claim types. The DTO tests reject extra profile fields and invalid enum values. Review the deployed Jackson type configuration and the profile's signing-key ownership, issuance and rotation lifecycle. |
| SEC-A08-05 | CWE-915 | PASS | Profile and role APIs reject unexpected or privileged fields. DB checks confirm rejected mutations leave state intact and allowed updates touch the intended fields. |
| SEC-A09-01 | CWE-117 | REVIEW | CR/LF rejection and the isolated log marker pass. The scoped application bootstrap logger uses fixed messages or an enum. Capture record framing for request-derived data at every configured sink and exception path. |
| SEC-A09-02 | CWE-532 | REVIEW | Runtime marker scan and redacted command/token representations pass. Review effective log levels, framework and connector error paths, and the scope of log ingestion before accepting that credentials, tokens, OTPs and PII stay out of logs. |
| SEC-A09-03 | CWE-778 | REVIEW | The HTTP operations exercise login, authorization denial, rate limiting and role changes. Runtime evidence misses the required named security events. Supply correlated, sanitized event records from the configured sink or add these event producers if the deployment lacks them. |
| SEC-A10-01 | CWE-252 | REVIEW | Role, OTP and booking status writes now require exactly one affected row. Seat adjustment already checks exactly one row. The new focused tests cover missing role and OTP writes and zero/multiple booking updates. Review the remaining static write/lock and rollback evidence in the deployment scope before clearing the manual gate. |
| SEC-A10-02 | CWE-478 | PASS | Error dispatch, quota mapping and unlisted methods have exercised defaults. Missing and invalid original status return the generic server response. |
| SEC-A10-03 | CWE-484 | PASS | Scoped dispatch uses arrow switch rules. Error routing, unknown methods and invalid fields exercise separate branches with their expected outcomes. |
| SEC-A10-04 | CWE-460 | PASS | The JWT filter clears its security context after a downstream exception. Integration controls verify rollback of seat reservations and an already flushed trip update. |
| SEC-A10-05 | CWE-215 | PASS | Production and development debug settings and redacted representations are checked. Runtime canaries locate no monitored fixture secrets in logs. |
| SEC-A10-06 | CWE-550 | PASS | MockMvc exercises infrastructure exceptions with generic output. The HTTP suite tests scoped conflict and validation errors, and production configuration excludes exception details. |

## Passive findings and baseline

- **10111, POST /api/auth/login, informational, confidence 3.** The JSON login request has the expected credential fields in the body. Treat it as a login identification observation and retain it in evidence. Review again if operation, risk or confidence changes. [ZAP rule 10111](https://www.zaproxy.org/docs/alerts/10111/)
- **10112, POST /api/auth/login, informational, confidence 2.** The login response issues a Bearer session token by design and the relevant responses locally assert `no-store`. Treat it as an expected session-management observation and retain it in evidence. The hosted artifact reported one instance, the fresh pre-change local run reported two and the post-change full run reported one. Instance variation requires review with a compatible baseline. [ZAP rule 10112](https://www.zaproxy.org/docs/alerts/10112/)
- **Passive baseline MISSING when explicitly supplied.** The earlier baseline carries recorded approval for its own ARM64 inputs. The fresh pre-change run matched its scope, manifest, plan, scanner and add-on-set identifiers, and its runtime OpenAPI digest differed. Keep compatibility strict. A candidate baseline must be captured against the intended revision and deployment, compared by operation, rule, count and confidence, and approved through the existing review process. [Existing reviewed baseline](../tests/security/baselines/full-arm64.json)

## API contract drift

All 12 entries stay in REVIEW. Runtime evidence substantiates the status observations. Resolution requires contract corrections or explicit decisions by the API owners after reviewing both the intended semantics and the client impact. The design, checked-in OpenAPI, runtime OpenAPI and observations remain traceable. [API design](04-api-design.md) · [Published OpenAPI](openapi.json) · [Contract drift entries](../tests/security/scope.json)

| Operation | Runtime evidence | Technical disposition |
| --- | --- | --- |
| GET /api/auth/me | 200, 401 | Declare the 200 current-subject response and the Bearer 401 response. Keep the login rate-limit discrepancy below separately tracked. |
| GET /api/users/me | 200, 401 | Declare the 200 current-profile response and 401. Keep the response schema tied to the caller's own profile. |
| POST /api/admin/locations | 201, 401, 403 | The create path returns 201. Correct the declared 200 success and document the role guard responses. |
| POST /api/admin/operators | 201, 401, 403 | The create path returns 201. Correct the declared 200 success and document the role guard responses. |
| POST /api/admin/routes | 201, 401, 403 | The create path returns 201. Correct the declared 200 success and document the role guard responses. |
| POST /api/admin/vehicles | 201, 401, 403 | The create path returns 201. Correct the declared 200 success and document the role guard responses. |
| POST /api/auth/login | 200, 401, 429 | Declare the 200 login response, including the intended access-token envelope, and confirm 401 and 429 on this route. |
| POST /api/bookings | 201, 400, 401, 403, 409 | Correct the declared 200 to 201. Document the validation, authentication, authorization and booking state conflict responses. |
| PUT /api/admin/users/{userId}/role | 200, 400, 401, 403 | Declare 200 and distinguish input errors from the authentication and higher-privilege role guards. |
| PUT /api/users/me | 200, 400, 401 | Declare the 200 updated profile and the 400/401 outcomes. Keep the documented write schema scoped to permitted fields. |
| GET /api/auth/me (declared 429) | 200, 401 | The class-level auth metadata implies throttling here. The runtime filter covers four auth POST routes. Scope 429 declarations to the filtered operations or document a separately verified deployment rate limit. |
| GET /api/admin/bookings (guard responses) | 200, 401, 403 | Add the verified unauthenticated and wrong-role responses. Check the guard response contract across the other protected operations before closing this group. |
