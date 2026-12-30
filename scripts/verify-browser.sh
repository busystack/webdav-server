#!/usr/bin/env bash
set -euo pipefail
umask 077
source_root=$PWD
browser="local/webdav-browser:${GITHUB_RUN_ID:?}"
docker build -t "$browser" qualification/browser
dir=$(mktemp -d)
python3 scripts/candidate.py --extract "$dir"
cd "$dir"
sha256sum -c SHA256SUMS
set -a
source image.env
set +a
test "$(docker inspect --format '{{.Id}}' "$BUSYSTACK_APPLICATION_IMAGE")" = "$(cat image.id)"
export COMPOSE_PROJECT_NAME="webdavbrowser${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
export COMPOSE_FILE=compose.yaml:tls.yaml
export BUSYSTACK_HTTP_PORT=18442
export BUSYSTACK_PUBLIC_BASE_URL="https://localhost:$BUSYSTACK_HTTP_PORT/team"
export BUSYSTACK_ISSUER="$BUSYSTACK_PUBLIC_BASE_URL"
export BUSYSTACK_DATABASE_PASSWORD_FILE="$dir/service" BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE="$dir/admin"
export FIXTURE_PASSWORD
FIXTURE_PASSWORD=$(openssl rand -hex 24)
cleanup() {
  if test -e server-password; then docker compose down -v --remove-orphans; fi
  rm -rf -- "$dir"
}
trap cleanup EXIT
openssl rand -hex 32 > service
openssl rand -hex 32 > admin
mkdir fixture handoff
openssl rand -hex 24 > fixture/local-link
openssl rand -hex 24 > fixture/local-outage
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Disposable qualification CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -addext 'subjectKeyIdentifier=hash' -keyout ca.key -out fixture/ca.pem 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr 2>/dev/null
printf '%s\n' 'subjectAltName=DNS:localhost,IP:127.0.0.1' 'extendedKeyUsage=serverAuth' 'basicConstraints=critical,CA:FALSE' \
  'keyUsage=critical,digitalSignature,keyEncipherment' 'authorityKeyIdentifier=keyid' 'subjectKeyIdentifier=hash' > server.ext
openssl x509 -req -days 2 -in server.csr -CA fixture/ca.pem -CAkey ca.key -CAcreateserial -extfile server.ext -out server.crt
openssl verify -x509_strict -purpose sslserver -verify_hostname localhost -CAfile fixture/ca.pem server.crt
openssl pkcs12 -export -in server.crt -inkey server.key -certfile fixture/ca.pem -name tomcat \
  -passout env:FIXTURE_PASSWORD -out server.p12
chmod 0444 service admin server.p12 fixture/ca.pem
chmod 0755 scripts/init-db.sh
export BUSYSTACK_TLS_KEY_STORE="$dir/server.p12" BUSYSTACK_TLS_CA="$dir/fixture/ca.pem"
export BUSYSTACK_TLS_PASSWORD_FILE="$dir/server-password" BUSYSTACK_DAV_DIGEST_ENABLED=true
printf '%s' "$FIXTURE_PASSWORD" > server-password
chmod 0444 server-password
docker compose up -d --wait --wait-timeout 180 database
bash scripts/initialize.sh | tail -n 1 > fixture/code
grep -qEx '[a-zA-Z0-9_-]{43}' fixture/code
tls_start() {
  if docker compose up -d --wait --wait-timeout 180 "$@" application; then return 0; fi
  # Diagnostic output never includes the environment, full logs or private key material.
  docker compose exec -T application bash -ec '
    command -v openssl
    for f in /tls/ca.pem /tls/server.p12 /run/secrets/server.ssl.key-store-password; do
      if test -r "$f"; then echo "$f readable"; else echo "$f unreadable"; fi
    done
    openssl s_client -brief -connect 127.0.0.1:8080 -servername localhost -verify_return_error \
      -verify_hostname localhost -CAfile /tls/ca.pem </dev/null
  ' || true
  docker compose logs --no-log-prefix application |
    grep -Eo '([[:alnum:]_]+\.)+[[:alnum:]_]+(Exception|Error)' | sort -u | head -n 20 || true
  curl --cacert fixture/ca.pem --silent --show-error --max-time 5 -o /dev/null \
    --write-out 'Trusted readiness status %{http_code}\n' "$BUSYSTACK_PUBLIC_BASE_URL/actuator/health/readiness" || true
  return 1
}
tls_start
curl --cacert fixture/ca.pem --silent --show-error --fail --max-time 4 --retry 50 \
  --retry-all-errors --retry-delay 2 "$BUSYSTACK_PUBLIC_BASE_URL/actuator/health/readiness" |
  python3 -c 'import json,sys; assert json.load(sys.stdin)["status"]=="UP"'
docker run --network host --rm -v "$dir/fixture:/fixture:ro" -v "$dir/handoff:/handoff" \
  -e BUSYSTACK_BROWSER_CA_FILE=/fixture/ca.pem -e NODE_EXTRA_CA_CERTS=/fixture/ca.pem \
  -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" "$browser"

# The host reads only the ephemeral Basic pair through a pipe, never an argument or a log.
replica_status=0
docker run --rm -v "$dir/handoff:/handoff:ro" --entrypoint cat "$browser" /handoff/replicas |
  python3 "$source_root/qualification/storage/replicas.py" || replica_status=$?

litmus="local/webdav-litmus:${GITHUB_RUN_ID:?}"
docker build -t "$litmus" "$source_root/qualification/litmus"
litmus_status=0
docker run --network host --rm -v "$dir/fixture/ca.pem:/fixture/ca.pem:ro" \
  -v "$dir/handoff/device:/fixture/device:ro" \
  -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" "$litmus" || litmus_status=$?
# Run only after the no-provider installation has completed the entire local flow.
docker compose stop application
docker build -t busystack-keycloak-browser:26.8.4 "$source_root/qualification/keycloak"
openssl req -newkey rsa:2048 -nodes -subj '/CN=idp.identity.test' -keyout server.key -out idp.csr 2>/dev/null
printf '%s\n' 'subjectAltName=DNS:idp.identity.test' 'extendedKeyUsage=serverAuth' 'basicConstraints=critical,CA:FALSE' \
  'keyUsage=critical,digitalSignature,keyEncipherment' 'authorityKeyIdentifier=keyid' 'subjectKeyIdentifier=hash' > idp.ext
openssl x509 -req -days 2 -in idp.csr -CA fixture/ca.pem -CAkey ca.key -CAcreateserial -extfile idp.ext -out server.pem
# The application's private key remains in its independent PKCS#12 file.
chmod 0444 server.key server.pem
cp fixture/ca.pem ca.pem
chmod 0444 ca.pem
issuer=$(python3 "$source_root/qualification/keycloak/configure.py")
port=${issuer#https://idp.identity.test:}
port=${port%%/*}
[[ "$port" =~ ^[0-9]+$ ]]
export COMPOSE_FILE=compose.yaml:tls.yaml:oidc.override.json
docker compose up -d upstream
curl --silent --show-error --fail --noproxy '*' --cacert fixture/ca.pem \
  --resolve "idp.identity.test:$port:127.0.0.1" --retry 60 --retry-all-errors --retry-delay 2 --max-time 5 \
  "$issuer/.well-known/openid-configuration" |
  python3 -c 'import sys,json; assert json.load(sys.stdin)["issuer"]==sys.argv[1]' "$issuer"
scenario(){
  docker run --network host --rm --add-host idp.identity.test:127.0.0.1 \
    -v "$dir/fixture:/fixture:ro" -v "$dir/handoff:/handoff" \
    -e BUSYSTACK_BROWSER_CA_FILE=/fixture/ca.pem -e NODE_EXTRA_CA_CERTS=/fixture/ca.pem \
    -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" -e SCENARIO="$1" "$browser"
}
start_service(){
  tls_start --no-deps
  curl --cacert fixture/ca.pem --silent --show-error --fail --max-time 4 --retry 50 \
    --retry-all-errors --retry-delay 2 "$BUSYSTACK_PUBLIC_BASE_URL/actuator/health/readiness" |
    python3 -c 'import json,sys; assert json.load(sys.stdin)["status"]=="UP"'
}
start_service
sql(){
  docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack -c "$1"
}
before=$(sql "SELECT id FROM public.accounts WHERE username='link-me'")
test -n "$before"
scenario federation
test "$(sql "SELECT a.id FROM public.accounts a JOIN public.external_identities e ON e.account_id=a.id WHERE a.username='link-me' AND a.password_hash IS NULL AND e.source='LINKED'")" = "$before"
test "$(sql "SELECT count(*) FROM public.accounts a JOIN public.external_identities e ON e.account_id=a.id WHERE a.username='federated-browser' AND NOT a.administrator AND e.source='ALLOWLIST'")" = 1
docker compose stop application upstream
start_service
scenario outage
# Advance only the disposable login timestamp past the configured freshness window.
sql "UPDATE public.external_identities SET last_verified_at=now()-interval '6 minutes'"
scenario expired
if (( replica_status )); then exit "$replica_status"; fi
exit "$litmus_status"
