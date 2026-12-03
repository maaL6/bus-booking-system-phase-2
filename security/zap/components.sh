#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

output=${1:?Set an evidence directory}
mkdir -p "$output"
names=(BookingServiceTest BookingWindowTest RoleManagementServiceTest AuthRequestRateLimiterTest PagingTest SmtpEmailVerificationSenderTest)
selectors=$(IFS=,; printf '%s' "${names[*]}")

{
    git rev-parse HEAD
    ./mvnw -version
} > "$output/runtime.txt"

status=0
./mvnw -B -ntp "-Dtest=$selectors" clean test || status=$?
python3 - "$output" "$status" "${names[@]}" <<'PY'
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

output, status, *expected = sys.argv[1:]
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
data = {'maven_exit': int(status), 'suites': suites, 'missing_suites': missing}
(Path(output) / 'component-results.json').write_text(json.dumps(data, indent=2) + '\n')
raise SystemExit(2 if missing else 0)
PY
exit "$status"
