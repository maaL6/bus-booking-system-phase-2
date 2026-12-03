#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

output=${1:?Set an evidence directory}
mkdir -p "$output"
tests=(BookingServiceTest BookingWindowTest RoleManagementServiceTest AuthRequestRateLimiterTest PagingTest SmtpEmailVerificationSenderTest
    'TripBookingIntegrationTest#bookingLifecyclePersistsValuesProtectsOwnershipAndRestoresSeats'
    'ProfileAndRolesIntegrationTest#readsAndUpdatesOwnProfileWithExistingJwtAndMatchingAuthMe+rejectsMissingInvalidAndPrivilegedFieldsWithoutChangingProfile+onlySuperAdminCanPromoteAndDemoteAndOldJwtSeesTheNewRole')
selectors=$(IFS=,; printf '%s' "${tests[*]}")

{
    git rev-parse HEAD
    ./mvnw -version
} > "$output/runtime.txt"

status=0
./mvnw -B -ntp "-Dtest=$selectors" clean test || status=$?
python3 - "$output" "$status" "${tests[@]}" <<'PY'
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

output, status, *selectors = sys.argv[1:]
expected = {suite: methods.split('+') if methods else []
            for suite, _, methods in map(lambda spec: spec.partition('#'), selectors)}
suites = {}
for path in Path('target/surefire-reports').glob('TEST-*.xml'):
    root = ET.parse(path).getroot()
    name = root.get('name', '').rsplit('.', 1)[-1]
    if name in expected:
        cases = {}
        for case in root.findall('testcase'):
            states = ('failure', 'error', 'skipped')
            cases[case.get('name')] = next((s for s in states if case.find(s) is not None), 'pass')
        suites[name] = cases
missing = [name for name in expected if not suites.get(name)]
missing_tests = [f'{suite}#{method}' for suite, methods in expected.items() for method in methods
                 if suites.get(suite, {}).get(method) in (None, 'skipped')]
data = {'maven_exit': int(status), 'suites': suites, 'missing_suites': missing, 'missing_tests': missing_tests}
(Path(output) / 'component-results.json').write_text(json.dumps(data, indent=2) + '\n')
raise SystemExit(2 if missing or missing_tests else 0)
PY
exit "$status"
