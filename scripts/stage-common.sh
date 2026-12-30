#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18235875766/zip > candidate.zip
echo '5ba2c05eadd29352fcdc2ff5af4dc0354798397c55d0a1b163f909feabd63eed  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '08cd2d1505aebf0cc0f1c281cb169d8fbb5eb9f4'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
90358fd812642eba8d8edf50c73373d7ac6c55d9579bfbb5bb90ba16e8a80828  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
