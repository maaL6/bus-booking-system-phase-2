#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

case "${1:-}" in
    clean-1|clean-2|synthetic-failure|missing-evidence|missing-prerequisite) case_id=$1 ;;
    *) echo 'Usage: bash security/zap/run.sh {clean-1|clean-2|synthetic-failure|missing-evidence|missing-prerequisite} OUTPUT_DIR' >&2; exit 2 ;;
esac
output=${2:?Set a fresh evidence directory}
mkdir -p "$output"
if [[ -n "$(ls -A "$output")" ]]; then
    echo 'Use an empty evidence directory for each run.' >&2
    exit 2
fi

assignment=21295e66615bb613d4ea23ffb3b0a3e89374baa5
product_baseline=314b71c70e16f8c2a254fd98628fbe02159fbeee
submission=$(git rev-parse HEAD)
project=classroom-zap-$(openssl rand -hex 6)
credentials=$(mktemp -d)
phase=revision
last_completed=initialization
component=checkout
prerequisite=locked-assignment
synthetic_prerequisite=false
build_retried=
started=false

compose() {
    docker compose -p "$project" --env-file "$credentials/env" -f compose.yaml -f security/zap/compose.yaml "$@"
}

cleanup() {
    local status=$?
    set +e
    {
        printf 'exit_before_cleanup=%s\nphase=%s\ncomponent=%s\nprerequisite=%s\nlast_completed=%s\nsynthetic_prerequisite=%s\n' \
            "$status" "$phase" "$component" "$prerequisite" "$last_completed" "$synthetic_prerequisite"
        printf 'retried_image_build=%s\n' "$build_retried"
        if $started; then
            for service in postgres redis-edge mailpit backend gateway zap; do
                container=$(compose ps -a -q "$service" 2>/dev/null)
                printf '%s: ' "$service"
                if [[ -n "$container" ]]; then
                    docker inspect --format '{{.State.Status}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}}{{if .State.Health}} health={{.State.Health.Status}} failing_streak={{.State.Health.FailingStreak}}{{end}}' "$container" 2>/dev/null
                else
                    printf 'container unavailable\n'
                fi
            done
            if [[ -f "$credentials/readiness.log" ]]; then
                if grep -iq 'overlap\|fully subnetted' "$credentials/readiness.log"; then
                    printf 'readiness_hint=network allocation conflict\n'
                elif grep -iq 'unhealthy\|wait timeout\|deadline exceeded' "$credentials/readiness.log"; then
                    printf 'readiness_hint=service health window expired\n'
                elif grep -iq 'no space left' "$credentials/readiness.log"; then
                    printf 'readiness_hint=disk space exhausted\n'
                fi
            fi
        fi
    } > "$output/services.txt"
    if $started; then
        if ! compose down --volumes --remove-orphans --rmi local --timeout 10 > /dev/null 2>&1; then
            printf 'Project cleanup failed for %s\n' "$project" >> "$output/services.txt"
            status=2
            phase=teardown
            component=compose
            prerequisite=cleanup
            rm -f "$output/verdict.json"
        fi
    fi
    rm -rf "$credentials"
    if [[ ! -f "$output/verdict.json" ]]; then
        printf '{"assignment_sha":"%s","submission_sha":"%s","case":"%s","verdict":"invalid","reason":"phase:%s component:%s prerequisite:%s","synthetic_prerequisite":%s}\n' \
            "$assignment" "$submission" "$case_id" "$phase" "$component" "$prerequisite" "$synthetic_prerequisite" > "$output/verdict.json"
        status=2
    fi
    cat "$output/verdict.json"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 2' INT TERM

# Keep the assignment ancestry and lock application inputs to the location query fix.
# The submission may extend Java test code.
git merge-base --is-ancestor "$assignment" "$submission"
baseline_paths=(pom.xml mvnw .mvn .dockerignore Dockerfile compose.yaml docs/openapi.json src gateway
    ':(exclude)src/test/java' ':(exclude)gateway/src/test/java')
git diff --quiet "$product_baseline" -- "${baseline_paths[@]}"
git diff --cached --quiet "$product_baseline" -- "${baseline_paths[@]}"
last_completed=revision
phase=credentials
component=fixture
prerequisite=generated-credentials
umask 077
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
    | openssl pkcs8 -topk8 -nocrypt -outform DER -out "$credentials/jwt.der"
CLASSROOM_ZAP_KEY=$(openssl rand -hex 24)
cat > "$credentials/env" <<EOF
DB_PASSWORD=$(openssl rand -hex 24)
EMAIL_OTP_SECRET=$(openssl rand -base64 32)
JWT_PRIVATE_KEY=$(base64 < "$credentials/jwt.der" | tr -d '\n')
JWT_PUBLIC_KEY=$(openssl pkey -inform DER -in "$credentials/jwt.der" -pubout -outform DER | base64 | tr -d '\n')
JWT_ISSUER=busbooking
CORS_ALLOWED_ORIGINS=
REDIS_EDGE_PASSWORD=$(openssl rand -hex 24)
CLASSROOM_ZAP_KEY=$CLASSROOM_ZAP_KEY
EOF
set -a
# shellcheck disable=SC1091
source "$credentials/env"
set +a
last_completed=credentials

# Drive the stock Compose stack and restrict the classroom runtime to internal networks.
phase=build
prerequisite=image-build
started=true
for component in backend gateway; do
    if [[ "$case_id" == missing-prerequisite && "$component" == gateway ]]; then
        synthetic_prerequisite=true
        exit 2
    fi
    if ! compose build "$component"; then
        build_retried="${build_retried:+$build_retried,}$component"
        printf 'Retrying the %s image build after a failed attempt.\n' "$component"
        compose build "$component"
    fi
    last_completed="build-$component"
done
phase=readiness
component=compose
prerequisite=healthy-stack
compose up -d --no-build --wait --wait-timeout 150 > "$credentials/readiness.log" 2>&1
last_completed=readiness
phase=network-isolation
component=compose
prerequisite=internal-unpublished-networks
isolated=true
{
    for network in edge app data; do
        internal=$(docker network inspect --format '{{.Internal}}' "${project}_$network")
        printf '%s internal=%s\n' "$network" "$internal"
        [[ "$internal" == true ]] || isolated=false
    done
    for service in gateway backend postgres redis-edge mailpit zap; do
        container=$(compose ps -q "$service")
        if [[ -z "$container" ]]; then
            printf '%s container unavailable\n' "$service"
            isolated=false
            continue
        fi
        bindings=$(docker inspect --format '{{len .HostConfig.PortBindings}}' "$container")
        printf '%s host_port_bindings=%s\n' "$service" "$bindings"
        [[ "$bindings" == 0 ]] || isolated=false
    done
} > "$output/isolation.txt"
$isolated
last_completed=network-isolation
phase=forwarding-configuration
component=backend
prerequisite=trusted-gateway-only
gateway_container=$(compose ps -q gateway)
gateway_peer=$(docker inspect --format "{{(index .NetworkSettings.Networks \"${project}_app\").IPAddress}}" "$gateway_container")
forwarding=$(compose exec -T backend sh -c 'printf "%s\n%s" "$FORWARD_HEADERS_STRATEGY" "$TRUSTED_PROXY_REGEX"')
expected_forwarding=$(printf 'native\n%s' "${gateway_peer//./\\.}")
[[ -n "$gateway_peer" && "$forwarding" == "$expected_forwarding" ]]
printf 'gateway_peer_matches_backend_trusted_proxy=true\nforwarding_strategy=native\n' > "$output/forwarding.txt"
last_completed=forwarding-configuration
{
    printf 'Architecture: %s\n' "$(uname -m)"
    printf 'GitHub Actions run: %s attempt %s\n' "${GITHUB_RUN_ID:-local}" "${GITHUB_RUN_ATTEMPT:-local}"
    docker compose version
    docker version --format 'Docker server: {{.Server.Version}}'
    compose images --format json
} > "$output/runtime.txt"
phase=fixture
component=postgres
prerequisite=synthetic-trip
trip=$(compose exec -T postgres psql -XqAt -v ON_ERROR_STOP=1 -U busbooking_user -d busbooking_dev_fresh < security/zap/fixture.sql)
[[ "$trip" =~ ^[0-9]+$ ]]
last_completed=fixture

phase=evidence
component=zap
prerequisite=correlated-passive-transactions
python3 security/zap/suite.py "$project" "$credentials/env" "$assignment" "$submission" "$case_id" "$trip" "$output"
last_completed=evidence
