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
python3 scripts/image-config.py --verify "$BUSYSTACK_APPLICATION_IMAGE"
export COMPOSE_PROJECT_NAME="webdavbrowser${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
export COMPOSE_FILE=compose.yaml:tls.yaml
public_port=18442
export BUSYSTACK_HTTP_PORT=$public_port
mode=${1:-direct}
prefix=/team
edge=
case "$mode" in
  root) prefix= ;;
  proxy) export BUSYSTACK_HTTP_PORT=$(( public_port + 100 )) ;;
  direct) ;;
  *) echo "Expected direct, root or proxy" >&2; exit 2 ;;
esac
export BUSYSTACK_PUBLIC_BASE_URL="https://localhost:$public_port$prefix"
readiness="https://localhost:$BUSYSTACK_HTTP_PORT$prefix/actuator/health/readiness"
export BUSYSTACK_ISSUER="$BUSYSTACK_PUBLIC_BASE_URL"
export BUSYSTACK_DATABASE_PASSWORD_FILE="$dir/service" BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE="$dir/admin"
export FIXTURE_PASSWORD
FIXTURE_PASSWORD=$(openssl rand -hex 24)
cleanup() {
  if test -n "$edge"; then docker rm -f "$edge"; fi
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
    --write-out 'Trusted readiness status %{http_code}\n' "$readiness" || true
  return 1
}
tls_start
curl --cacert fixture/ca.pem --silent --show-error --fail --max-time 4 --retry 50 \
  --retry-all-errors --retry-delay 2 "$readiness" |
  python3 -c 'import json,sys; assert json.load(sys.stdin)["status"]=="UP"'
if [[ $mode == proxy ]]; then
  mkdir edge
  cp server.crt edge/edge.crt
  cp server.key edge/edge.key
  cp fixture/ca.pem edge/ca.pem
  sed -e "s/@@PORT@@/$public_port/g" -e "s/@@BACKEND@@/$BUSYSTACK_HTTP_PORT/g" \
    "$source_root/qualification/browser/nginx.conf.template" > edge/nginx.conf
  edge=$(docker run --detach --network host --read-only --tmpfs /tmp:rw,nosuid,nodev,noexec \
    --user "$(id -u):$(id -g)" --cap-drop=ALL --security-opt no-new-privileges:true \
    -v "$dir/edge:/tls:ro" --entrypoint nginx \
    nginx:1.30.6-alpine@sha256:47928bf67eb62a1863cb08d9ecb52d3e704304ba614eaee17884204677702951 \
    -c /tls/nginx.conf -g 'daemon off;')
fi
if [[ $mode != direct ]]; then
  origin="https://localhost:$public_port"
  probe=(curl --cacert fixture/ca.pem --silent --show-error --max-time 5 --retry 8 --retry-connrefused)
  "${probe[@]}" --fail "$origin/.well-known/oauth-authorization-server$prefix" |
    python3 -c 'import json,sys
metadata=json.load(sys.stdin)
base=sys.argv[1]
assert metadata["issuer"]==base
assert metadata["authorization_endpoint"]==base+"/oauth2/authorize"
assert metadata["token_endpoint"]==base+"/oauth2/token"
assert "S256" in metadata["code_challenge_methods_supported"]' "$BUSYSTACK_PUBLIC_BASE_URL"
  if [[ $mode == proxy ]]; then
    for path in /team /team/actuator/health/readiness /team/login; do
      "${probe[@]}" -D edge/headers -o /dev/null "$origin$path"
      tr -d '\r' <edge/headers >edge/normalized
      test "$(grep -icx 'Strict-Transport-Security: max-age=31536000; includeSubDomains' edge/normalized)" = 1
      test "$(grep -icx 'X-Content-Type-Options: nosniff' edge/normalized)" = 1
      test "$(grep -icx 'Referrer-Policy: no-referrer' edge/normalized)" = 1
      test "$(grep -iFxc "Content-Security-Policy: default-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'" edge/normalized)" = 1
    done
    # Compare the normal chunked and known-length HTTP/1.1 request paths.
    # Neither request contains credentials or can create a resource.
    for framing in 'Transfer-Encoding: chunked' 'Content-Length: 2'; do
      test "$("${probe[@]}" --http1.1 --retry 0 -H "$framing" -H 'Content-Type: application/xml' \
        --data-binary '  ' -X PROPFIND -o /dev/null -w '%{http_code}' "$origin/team/dav/")" = 401
    done
    test "$("${probe[@]}" -o /dev/null -w '%{http_code}' "$origin/team/actuator/health/readiness")" = 404
    test "$("${probe[@]}" -o /dev/null -w '%{http_code} %{redirect_url}' "$origin/team")" = "308 $origin/team/"
  fi
  # WebDAV has no service well-known URI.
  echo "Passed $mode deployment metadata and discovery"
fi
docker run --network host --rm -v "$dir/fixture:/fixture:ro" -v "$dir/handoff:/handoff" \
  -e BUSYSTACK_BROWSER_CA_FILE=/fixture/ca.pem -e NODE_EXTRA_CA_CERTS=/fixture/ca.pem \
  -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" "$browser"

replica_status=0
litmus_status=0
if [[ $mode == direct ]]; then
# The host reads only the ephemeral Basic pair through a pipe, never an argument or a log.
docker run --rm -v "$dir/handoff:/handoff:ro" --entrypoint cat "$browser" /handoff/replicas |
  python3 "$source_root/qualification/storage/replicas.py" || replica_status=$?

litmus="local/webdav-litmus:${GITHUB_RUN_ID:?}"
docker build -t "$litmus" "$source_root/qualification/litmus"
docker run --network host --rm -v "$dir/fixture/ca.pem:/fixture/ca.pem:ro" \
  -v "$dir/handoff/device:/fixture/device:ro" \
  -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" "$litmus" || litmus_status=$?
fi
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
    -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" -e SCENARIO="$1" -e PUBLICATION_TEST="$mode" "$browser"
}
start_service(){
  tls_start --no-deps
  curl --cacert fixture/ca.pem --silent --show-error --fail --max-time 4 --retry 50 \
    --retry-all-errors --retry-delay 2 "$readiness" |
    python3 -c 'import json,sys; assert json.load(sys.stdin)["status"]=="UP"'
}
start_service
sql(){
  docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack -c "$1"
}
before=$(sql "SELECT id FROM public.accounts WHERE username='link-me'")
test -n "$before"
scenario federation
if [[ $mode == direct ]]; then
  docker run --rm -v "$dir/handoff:/handoff:ro" --entrypoint cat "$browser" /handoff/writer.json |
    python3 "$source_root/qualification/storage/freshness.py"
fi
test "$(sql "SELECT a.id FROM public.accounts a JOIN public.external_identities e ON e.account_id=a.id WHERE a.username='link-me' AND a.password_hash IS NULL AND e.source='LINKED'")" = "$before"
test "$(sql "SELECT count(*) FROM public.accounts a JOIN public.external_identities e ON e.account_id=a.id WHERE a.username='federated-browser' AND NOT a.administrator AND e.source='ALLOWLIST'")" = 1
docker compose stop application upstream
start_service
scenario outage
# Advance only the disposable login timestamp past the configured freshness window.
sql "UPDATE public.external_identities SET last_verified_at=now()-interval '6 minutes'"
scenario expired
# Restore the real client-created resources into fresh private volumes. Keep the
# same external issuer, account subject and HTTPS origin, and stop the source UI.
if [[ $mode == root ]]; then
  docker compose stop application
  source_identity=$(sql "SELECT id FROM public.accounts WHERE username='outage-user'")
  source_epoch=$(sql "SELECT recovery_epoch FROM public.system_state")
  test -n "$source_identity"
  test -n "$source_epoch"
  test "$(sql "SELECT count(*) FROM public.user_credentials")" -gt 0
  test "$(sql "SELECT count(*) FROM public.dav_credentials")" -gt 0
  bash scripts/backup.sh "$dir/browser.dump"
  docker compose start upstream
  provider=$(docker compose ps -q upstream)
  test -n "$provider"
  (
    export COMPOSE_PROJECT_NAME="$COMPOSE_PROJECT_NAME-recovery"
    network="${COMPOSE_PROJECT_NAME}_default"
    connected=false
    finish_recovery() {
      if $connected; then docker network disconnect "$network" "$provider"; fi
      docker compose down -v --remove-orphans
    }
    trap finish_recovery EXIT
    docker compose up -d --wait --wait-timeout 180 database
    docker network connect --alias idp.identity.test "$network" "$provider"
    connected=true
    bash scripts/restore.sh "$dir/browser.dump"
    test "$(sql 'SELECT recovery_epoch FROM public.system_state')" != "$source_epoch"
    test "$(sql 'SELECT count(*) FROM public.accounts WHERE enabled')" = 0
    for relation in dav_credentials user_credentials spring_session oauth2_authorization; do
      test "$(sql "SELECT count(*) FROM public.$relation")" = 0
    done
    echo "Restored into fresh volumes and verified access invalidation"
    openssl rand -hex 32 > fixture/recovered
    bash scripts/recover-local.sh outage-user < fixture/recovered
    echo "Reactivated only the verified local identity using the packaged recovery command"
    # This is the fixture's original stable subject, recorded independently of the restored database.
    docker compose run --rm --no-deps -T initialization \
      --spring.main.web-application-type=none --spring.main.banner-mode=off --logging.level.root=OFF \
      --busystack.recover-external-account=true --busystack.recovery-username=federated-browser \
      --busystack.recovery-issuer="$issuer" --busystack.recovery-subject=d0880a2f-bb8e-4f40-84dd-f0707fe08c77
    test "$(sql "SELECT id FROM public.accounts WHERE enabled AND username='outage-user'")" = "$source_identity"
    test "$(sql "SELECT count(*) FROM public.accounts WHERE enabled AND username='federated-browser' AND password_hash IS NULL")" = 1
    test "$(sql 'SELECT count(*) FROM public.accounts WHERE enabled')" = 2
    curl --silent --show-error --fail --noproxy '*' --cacert fixture/ca.pem \
      --resolve "idp.identity.test:$port:127.0.0.1" --retry 50 --retry-all-errors --retry-delay 2 --max-time 5 \
      "$issuer/.well-known/openid-configuration" |
      python3 -c 'import sys,json; assert json.load(sys.stdin)["issuer"]==sys.argv[1]' "$issuer"
    echo "Verified the restored provider subject and identity separation"
    start_service
    scenario recovered
    test "$(sql 'SELECT count(*) FROM public.user_credentials')" = 2
    test "$(sql 'SELECT count(*) FROM public.accounts WHERE enabled')" = 2
  )
fi
if (( replica_status )); then exit "$replica_status"; fi
exit "$litmus_status"
