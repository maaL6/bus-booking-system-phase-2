#!/usr/bin/env bash
# Generates a self-signed PKCS12 keystore for running the gateway over TLS on a development machine
# (profile "tls"). The result is .certs/gateway.p12 in the repository root; .certs/ is git-ignored.
#
#   export GATEWAY_TLS_KEYSTORE_PASSWORD='choose-a-password'   # required, at least 6 characters
#   scripts/ops/generate-dev-cert.sh [--force] [--container-readable]
#
#   --force               replace an existing keystore (refused otherwise)
#   --container-readable  make the keystore world-readable (mode 0644) instead of 0600. Development
#                         only: needed when the file is bind-mounted into the gateway container, which
#                         runs as UID 10001 and is not the owner of the file on the host.
#
# RSA 2048, valid for 30 days, CN=localhost, SAN dns:localhost and ip:127.0.0.1. Never use it outside
# development. The password is read from the environment by keytool and is never printed or passed on
# a command line.
set -euo pipefail

usage() {
  echo "Usage: GATEWAY_TLS_KEYSTORE_PASSWORD=... $0 [--force] [--container-readable]" >&2
}

force=false
mode=600
for arg in "$@"; do
  case "$arg" in
    --force) force=true ;;
    --container-readable) mode=644 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $arg" >&2; usage; exit 2 ;;
  esac
done

if [[ -z "${GATEWAY_TLS_KEYSTORE_PASSWORD:-}" ]]; then
  echo "GATEWAY_TLS_KEYSTORE_PASSWORD is not set (or empty). Export it first; the keystore is protected with it." >&2
  exit 1
fi
if (( ${#GATEWAY_TLS_KEYSTORE_PASSWORD} < 6 )); then
  echo "GATEWAY_TLS_KEYSTORE_PASSWORD must have at least 6 characters (a keytool requirement)." >&2
  exit 1
fi
export GATEWAY_TLS_KEYSTORE_PASSWORD

if command -v keytool >/dev/null 2>&1; then
  keytool_bin=keytool
elif [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/keytool" ]]; then
  keytool_bin="${JAVA_HOME}/bin/keytool"
else
  echo "keytool not found: install a JDK or set JAVA_HOME." >&2
  exit 1
fi

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
certs_dir="${repo_root}/.certs"
keystore="${certs_dir}/gateway.p12"

if [[ -e "$keystore" && "$force" != true ]]; then
  echo "${keystore} already exists; pass --force to replace it." >&2
  exit 1
fi

umask 077
mkdir -p "$certs_dir"

# Written to a temporary file first so that a failure never leaves a half-made keystore behind.
tmp_keystore="$(mktemp -u "${certs_dir}/gateway.p12.XXXXXX")"
trap 'rm -f "$tmp_keystore"' EXIT

"$keytool_bin" -genkeypair \
  -alias gateway \
  -keyalg RSA -keysize 2048 \
  -validity 30 \
  -dname "CN=localhost" \
  -ext "san=dns:localhost,ip:127.0.0.1" \
  -storetype PKCS12 \
  -keystore "$tmp_keystore" \
  -storepass:env GATEWAY_TLS_KEYSTORE_PASSWORD

mv -f "$tmp_keystore" "$keystore"
chmod "$mode" "$keystore"

echo "Wrote ${keystore} (valid for 30 days)."
echo "Run the gateway with:"
echo "  SPRING_PROFILES_ACTIVE=tls GATEWAY_TLS_KEYSTORE=${keystore} GATEWAY_TLS_KEYSTORE_PASSWORD=... java -jar gateway/target/busbooking-gateway-0.0.1-SNAPSHOT.jar"
