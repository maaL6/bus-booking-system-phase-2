# Independent security checks

The workflow checks out the test harness at the workflow revision and the target at the selected SHA. The legacy runtime adapter is designed for the backend-only Compose layout and HS256 configuration present in `cc0ac245`; other revisions require compatibility verification. The harness never treats a setup failure as a passing scan.

`independent_only` in Security CI runs the target's own Java tests, Semgrep fixtures and three Java rules, and ZAP passive and active scans on a disposable deployment. The HTTP assertions and rules come from the test harness; Java tests come from the target. ZAP imports the target OpenAPI and scans anonymously, as a disposable USER, and as a disposable ADMIN. Coverage records observed HTTP operations and statuses by actor; traffic does not establish functional correctness. A separate topology record notes the missing gateway and exposed ports. The suite does not prove every API workflow, every security risk, external infrastructure, or production configuration. A green run is not a claim of comprehensive security. Artifacts retain scanner findings and HTTP status evidence; setup failures and missing evidence must be investigated separately.

Choose the workflow from the `security` branch, specify the full target SHA and set `independent_only` to true. The target must be in the history of the security branch. For reproducibility record both the workflow SHA and target SHA, and retain the run's artifacts.

The [cc0ac245 baseline](baseline-cc0ac245.md) records a verified run, its scope, findings and remaining evidence gaps.
