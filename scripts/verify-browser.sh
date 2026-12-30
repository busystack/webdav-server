#!/usr/bin/env bash
set -euo pipefail
umask 077
browser="local/webdav-browser:${GITHUB_RUN_ID:?}"
docker build -t "$browser" qualification/browser
dir=$(mktemp -d)
cp -R target/distribution/. "$dir"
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
  if test -e tls.yaml; then docker compose down -v --remove-orphans; fi
  rm -rf -- "$dir"
}
trap cleanup EXIT
openssl rand -hex 32 > service
openssl rand -hex 32 > admin
mkdir fixture
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Disposable qualification CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -keyout ca.key -out fixture/ca.pem 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr 2>/dev/null
printf '%s\n' 'subjectAltName=DNS:localhost,IP:127.0.0.1' 'extendedKeyUsage=serverAuth' 'basicConstraints=critical,CA:FALSE' > server.ext
openssl x509 -req -days 2 -in server.csr -CA fixture/ca.pem -CAkey ca.key -CAcreateserial -extfile server.ext -out server.crt
openssl pkcs12 -export -in server.crt -inkey server.key -certfile fixture/ca.pem -name tomcat \
  -passout env:FIXTURE_PASSWORD -out server.p12
chmod 0444 service admin server.p12
chmod 0755 scripts/init-db.sh
cat > tls.yaml <<'YAML'
services:
  application:
    environment:
      SERVER_SSL_ENABLED: 'true'
      SERVER_SSL_KEY_STORE: file:/tls/server.p12
      SERVER_SSL_KEY_STORE_PASSWORD: ${FIXTURE_PASSWORD:?}
      BUSYSTACK_DAV_DIGEST_ENABLED: 'true'
    volumes:
      - ./server.p12:/tls/server.p12:ro
    # The HTTP socket probe in compose.yaml is replaced by the verified HTTPS probe below.
    healthcheck:
      test: ["NONE"]
YAML
docker compose up -d --wait --wait-timeout 180 database
bash scripts/initialize.sh | tail -n 1 > fixture/code
grep -qEx '[a-zA-Z0-9_-]{43}' fixture/code
docker compose up -d application
curl --cacert fixture/ca.pem --silent --show-error --fail --max-time 4 --retry 50 \
  --retry-all-errors --retry-delay 2 "$BUSYSTACK_PUBLIC_BASE_URL/actuator/health/readiness" |
  python3 -c 'import json,sys; assert json.load(sys.stdin)["status"]=="UP"'
docker run --network host --rm -v "$dir/fixture:/fixture:ro" \
  -e BUSYSTACK_BROWSER_CA_FILE=/fixture/ca.pem -e NODE_EXTRA_CA_CERTS=/fixture/ca.pem \
  -e BUSYSTACK_BROWSER_URL="$BUSYSTACK_PUBLIC_BASE_URL" "$browser"
