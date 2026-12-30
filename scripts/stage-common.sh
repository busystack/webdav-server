#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18239577266/zip > candidate.zip
echo '2531cba810f218d77680825d4fe7ead04f00c951c216ba0438a7b1c996a35c7f  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = 'fc24e955a303e48c3a2008c47210610f1415fbae'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
34be39a13592e547fc7bacc2255cd8c8109d040c0377d41fde8b6f757c4a6263  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
