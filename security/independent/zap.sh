#!/usr/bin/env bash
set -euo pipefail
mkdir -p independent-evidence
api='http://127.0.0.1:8090'
call() { curl -fsSG "$api/$1" "${@:2}"; }
docker run -d --name independent-zap --network host ghcr.io/zaproxy/zaproxy:2.17.1 zap.sh -daemon -host 127.0.0.1 -port 8090 -config api.disablekey=true >/dev/null
for i in $(seq 1 90); do curl -fsS "$api/JSON/core/view/version/" >/dev/null && break; sleep 2; done
curl -fsS "$api/JSON/core/view/version/" > independent-evidence/zap-version.json
curl -fsS http://localhost:8086/v3/api-docs > independent-evidence/openapi.json
python3 -c 'import json; d=json.load(open("independent-evidence/openapi.json")); assert d.get("paths"), "OpenAPI has no operations"'
call JSON/openapi/action/importUrl/ --data-urlencode 'url=http://localhost:8086/v3/api-docs' > independent-evidence/import.json
python3 -c 'import json; d=json.load(open("independent-evidence/import.json")); assert "importUrl" in d, d'
checks=0
python3 "$SUITE_DIR/security/independent/http-checks.py" || checks=$?
# Active scan runs only against the isolated test deployment, never against a remote system.
run_active() {
  local label="$1" scan status='0' i
  scan=$(call JSON/ascan/action/scan/ --data-urlencode 'url=http://localhost:8086' --data-urlencode 'recurse=true' | python3 -c 'import json,sys; print(json.load(sys.stdin)["scan"])')
  for i in $(seq 1 90); do
    status=$(call JSON/ascan/view/status/ --data-urlencode "scanId=$scan" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])')
    echo "$label active scan: $status%"
    [[ "$status" == 100 ]] && break
    sleep 10
  done
  [[ "$status" == 100 ]]
}
python3 "$SUITE_DIR/security/independent/authenticated.py" prepare
run_active anonymous
python3 "$SUITE_DIR/security/independent/authenticated.py" user
run_active user
python3 "$SUITE_DIR/security/independent/authenticated.py" admin
run_active admin
for i in $(seq 1 60); do
  remaining=$(call JSON/pscan/view/recordsToScan/ | python3 -c 'import json,sys; print(json.load(sys.stdin)["recordsToScan"])')
  [[ "$remaining" == 0 ]] && break
  sleep 2
done
[[ "$remaining" == 0 ]]
python3 "$SUITE_DIR/security/independent/coverage.py"
call JSON/core/view/alerts/ --data-urlencode 'baseurl=http://localhost:8086' --data-urlencode 'start=0' --data-urlencode 'count=10000' > independent-evidence/zap-alerts.json
call JSON/ascan/view/scans/ > independent-evidence/zap-scans.json
python3 "$SUITE_DIR/security/independent/investigate.py"
python3 - "$checks" <<'PY'
import collections, json, sys
alerts = json.load(open('independent-evidence/zap-alerts.json'))['alerts']
counts = collections.Counter(a['risk'] for a in alerts)
print('ZAP alert counts:', dict(counts))
print('Scope: anonymous, USER and ADMIN OpenAPI-imported paths plus explicit HTTP role checks')
if int(sys.argv[1]):
    sys.exit('HTTP checks failed')
if counts.get('High', 0):
    sys.exit('High-risk alerts detected')
PY
