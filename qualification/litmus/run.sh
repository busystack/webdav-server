#!/usr/bin/env bash
set -euo pipefail
umask 077
install -m 0644 /fixture/ca.pem /usr/local/share/ca-certificates/busystack.crt
update-ca-certificates >/dev/null
mapfile -t pair < /fixture/device
test "${#pair[@]}" = 2
[[ "$BUSYSTACK_BROWSER_URL" =~ ^https://localhost:[0-9]+/team$ ]]
export TESTROOT=. TESTS='basic copymove props locks'
# Network traces may contain authorization headers. Never export them from this container.
result=0
./litmus --keep-going "$BUSYSTACK_BROWSER_URL/dav/" "${pair[0]}" "${pair[1]}" > /tmp/results 2>&1 || result=$?
# litmus's raw HTTP test cannot create its own TLS socket. Run the complete
# http suite through a loopback-only byte relay with authenticated upstream TLS.
TESTS=http python3 /http_tls.py >> /tmp/results 2>&1 || result=$?
# The ordinary suite output may include request data. Export test names, outcome and counts only.
tr '\r' '\n' < /tmp/results > /tmp/normalized
mv /tmp/normalized /tmp/results
awk '/^ERROR:|^-> running |^<- |^[[:space:]]*[0-9]+\./ {print substr($0,1,140)}' /tmp/results
if [[ $(grep -c '^<- summary for ' /tmp/results) != 5 ]] || ! grep -Eq 'expect100[. ]+pass' /tmp/results; then
  echo 'Missing ordinary suite or Expect/100 case' >&2
  exit 1
fi
if grep -Eiq 'SKIPPED|^.*:[[:space:]]*SKIP( |$)' /tmp/results; then
  echo 'Ordinary interoperability checks skipped a case' >&2
  exit 1
fi
if [[ "$result" != 0 ]]; then
  # Keep failures diagnosable without dumping headers, bodies or the device.
  awk '/FAIL|^ERROR:/ {print substr($0,1,300)}' /tmp/results || true
  exit "$result"
fi
echo 'All ordinary litmus suites completed.'
