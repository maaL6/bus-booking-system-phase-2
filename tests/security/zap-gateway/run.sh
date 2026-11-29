#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo "Usage from a clean Bus Booking checkout: bash path/to/run.sh NEW_OUTPUT_DIRECTORY" >&2
    exit 2
fi

suite=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(git rev-parse --show-toplevel)
revision=$(git -C "$root" rev-parse HEAD)
if [[ -n "$(git -C "$root" status --porcelain)" ]]; then
    echo "Run against a clean product checkout so the receipt identifies the tested source." >&2
    exit 2
fi
mkdir -- "$1"
out=$(cd -- "$1" && pwd)
work=$(mktemp -d)
project="bb-zap-$(openssl rand -hex 8)"
stage=fixture
started=false

compose() {
    docker compose --env-file /dev/null -p "$project" -f "$root/compose.yaml" \
        -f "$root/compose.tls.yaml" -f "$suite/compose.ci.yaml" "$@"
}

finish() {
    local code=$?
    trap - EXIT
    if $started; then
        if ! compose down -v --remove-orphans --rmi local --timeout 10 >"$work/cleanup.log" 2>&1; then
            stage=cleanup
            code=2
        fi
    fi
    if [[ "$stage" == cleanup || ! -s "$out/receipt.json" || ! -s "$out/summary.md" ]]; then
        code=2
        if [[ "$stage" != cleanup || ! -s "$out/receipt.json" || ! -s "$out/summary.md" ]]; then
            printf '{"productRevision":"%s","status":"ERROR","stage":"%s"}\n' "$revision" "$stage" > "$out/receipt.json"
            printf '# Bus Booking passive ZAP\n\nExecution failed during **%s**.\n' "$stage" > "$out/summary.md"
        else
            python3 - "$out/receipt.json" <<'PY'
import json
from pathlib import Path
import sys

path = Path(sys.argv[1])
receipt = json.loads(path.read_text())
receipt.update(status="ERROR", stage="cleanup")
path.write_text(json.dumps(receipt, indent=2) + "\n")
PY
            printf '\nFixture cleanup failed.\n' >> "$out/summary.md"
        fi
    fi
    rm -rf -- "$work"
    cat "$out/summary.md"
    if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
        cat "$out/summary.md" >> "$GITHUB_STEP_SUMMARY"
    fi
    exit "$code"
}
trap finish EXIT
trap 'exit 2' INT TERM
umask 077

export DB_PASSWORD=$(openssl rand -hex 24)
export EMAIL_OTP_SECRET=$(openssl rand -base64 32)
export REDIS_EDGE_PASSWORD=$(openssl rand -hex 24)
export BOOTSTRAP_SUPER_ADMIN_PASSWORD="Fixture-$(openssl rand -hex 16)!"
export GATEWAY_TLS_KEYSTORE_PASSWORD=$(openssl rand -hex 24)
export GATEWAY_TLS_KEYSTORE_FILE="$work/gateway.p12"
export GATEWAY_HSTS_MAX_AGE_SECONDS=300
export CORS_ALLOWED_ORIGINS=https://frontend.example.test
# Keep the same fixed-gateway trust boundary on a project-specific subnet.
BB_ZAP_APP_PREFIX=$(python3 - <<'PYTHON'
import ipaddress
import json
import subprocess

ids = subprocess.check_output(["docker", "network", "ls", "-q"], text=True).split()
networks = json.loads(subprocess.check_output(["docker", "network", "inspect", *ids], text=True))
used = [ipaddress.ip_network(config["Subnet"]) for network in networks
        for config in network["IPAM"].get("Config") or [] if "Subnet" in config]
for number in range(1, 255):
    candidate = ipaddress.ip_network(f"10.214.{number}.0/24")
    if all(not candidate.overlaps(network) for network in used):
        print(f"10.214.{number}")
        break
else:
    raise SystemExit("No free fixture app subnet")
PYTHON
)
export BB_ZAP_APP_PREFIX
BB_ZAP_PROXY_REGEX=$(printf '%s.10' "$BB_ZAP_APP_PREFIX" | sed 's/\./\\./g')
export BB_ZAP_PROXY_REGEX

openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>"$work/openssl.log" |
    openssl pkcs8 -topk8 -nocrypt -outform DER -out "$work/jwt.der"
export JWT_PRIVATE_KEY=$(base64 < "$work/jwt.der" | tr -d '\n')
export JWT_PUBLIC_KEY=$(openssl pkey -inform DER -in "$work/jwt.der" -pubout -outform DER | base64 | tr -d '\n')
rm -- "$work/jwt.der"
keytool -genkeypair -alias gateway -keyalg RSA -keysize 2048 -validity 2 -dname CN=localhost \
    -ext 'san=dns:localhost,ip:127.0.0.1' -storetype PKCS12 -keystore "$GATEWAY_TLS_KEYSTORE_FILE" \
    -storepass:env GATEWAY_TLS_KEYSTORE_PASSWORD >"$work/keytool.log" 2>&1
keytool -exportcert -rfc -alias gateway -keystore "$GATEWAY_TLS_KEYSTORE_FILE" \
    -storepass:env GATEWAY_TLS_KEYSTORE_PASSWORD -file "$work/gateway.pem" >>"$work/keytool.log" 2>&1
chmod 644 "$GATEWAY_TLS_KEYSTORE_FILE"

stage=compose-build
started=true
compose build >"$work/build.log" 2>&1
stage=compose-start
compose up --no-build -d --wait --wait-timeout 180 >"$work/compose.log" 2>&1
gateway=$(compose port gateway 8443)
backend=$(compose ps -q backend)
[[ "$gateway" =~ ^127\.0\.0\.1:[0-9]+$ && "$backend" =~ ^[a-f0-9]{64}$ ]]

stage=passive
python3 "$suite/gate.py" --revision "$revision" --openapi "$root/docs/openapi.json" \
    --gateway-port "${gateway##*:}" --backend-container "$backend" \
    --scratch "$work" --output "$out" </dev/null
