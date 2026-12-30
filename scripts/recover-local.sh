#!/usr/bin/env bash
# Offline local recovery only. The replacement password never enters argv or Compose environment.
set -euo pipefail
umask 077
if [[ $# != 1 || -z $1 || -t 0 ]]; then
  echo 'Usage: bash scripts/recover-local.sh ACCOUNT < PRIVATE_PASSWORD_FILE' >&2
  exit 2
fi
running=$(docker compose ps --status running --services </dev/null)
if grep -Fxq application <<< "$running"; then
  echo 'Stop every application instance and job before account recovery.' >&2
  exit 2
fi
# Compose must not consume the stdin stream used for the new password during the preflight.
docker compose run --rm --no-deps -T --entrypoint /bin/bash initialization -ec '
  set -eu
  umask 077
  password=$(mktemp /tmp/recovery.XXXXXXXX)
  trap '\''rm -f -- "$password"'\'' EXIT
  head -c 1025 > "$password"
  test -s "$password" && test "$(wc -c < "$password")" -le 1024 || exit 2
  java -XX:MaxRAMPercentage=40.0 -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp \
    -jar /opt/busystack/application.jar --spring.main.web-application-type=none \
    --spring.main.banner-mode=off --logging.level.root=OFF --busystack.recover-account=true \
    --busystack.recovery-username="$1" --busystack.recovery-password-file="$password"
' recover-local "$1"
