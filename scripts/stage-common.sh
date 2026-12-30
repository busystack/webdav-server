#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18237427402/zip > candidate.zip
echo '595a3595d0954975b5328bae70cacfbcab9dfeaadbdfc077ee905f214fb0a652  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '619d011e06ba789a35774a3176ab887a40a6330a'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
7d540737cff06e7f477b97491697cc06df8f5d2ded7a3bd9c7fbfa83e91b0e6d  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
