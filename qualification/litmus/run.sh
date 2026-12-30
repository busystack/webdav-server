#!/usr/bin/env bash
set -euo pipefail
umask 077
install -m 0644 /fixture/ca.pem /usr/local/share/ca-certificates/busystack.crt
update-ca-certificates >/dev/null
mapfile -t pair < /fixture/device
test "${#pair[@]}" = 2
[[ "$BUSYSTACK_BROWSER_URL" =~ ^https://localhost:[0-9]+/team$ ]]
export TESTROOT=. TESTS='basic copymove props locks http'
# Network traces may contain authorization headers. Never export them from this container.
result=0
./litmus --keep-going "$BUSYSTACK_BROWSER_URL/dav/" "${pair[0]}" "${pair[1]}" > /tmp/results 2>&1 || result=$?
# The ordinary suite output may include request data. Export test names, outcome and counts only.
awk '/^-> running |^<- |^[[:space:]]*[0-9]+\./ {print substr($0,1,140)}' /tmp/results
if grep -Eiq 'SKIPPED|^.*:[[:space:]]*SKIP( |$)' /tmp/results; then
  echo 'Ordinary interoperability checks skipped a case' >&2
  exit 1
fi
if [[ "$result" != 0 ]]; then
  grep -E 'FAIL|WARNING|WARNING:|FAILED|^ERROR:' /tmp/results | cut -c1-180 || true
  exit "$result"
fi
echo 'All ordinary litmus suites completed.'
