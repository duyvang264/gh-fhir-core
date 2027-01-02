#!/usr/bin/env bash
# Run on a fresh runner with the sibling checkout and unpacked Keycloak distribution.
set -euo pipefail
phase=setup
trap 'echo "::error::Patient integration failed at $phase"' ERR
umask 077
cd "$(dirname "$0")/../.."
: "${GH_KEYCLOAK_TEST_DIR:?}" "${PG17_BIN:?}" "${TMPDIR:?}"
[[ "$GH_KEYCLOAK_TEST_DIR" == "$PWD/target/kcdev" && ! -e "$GH_KEYCLOAK_TEST_DIR/admin.secret" ]]
[[ -d "$TMPDIR" && ! -e "$TMPDIR/gh-spike" ]]
services=()
cleanup() {
  for pid in "${services[@]}"; do
    kill -TERM -- "-$pid" 2>/dev/null || true
  done
  wait || true
}
trap cleanup EXIT
check() {
  local label=$1
  phase=$label
  shift
  if ! "$@" > "$TMPDIR/$label.log" 2>&1; then
    echo "$label failed" >&2
    # Export only source locations and HTTP status numbers, never raw fixture logs.
    python3 - "$TMPDIR/$label.log" <<'PY'
from pathlib import Path
import re, sys
log = Path(sys.argv[1]).read_text(errors='replace')
locations = re.findall(r'File "(?:.*?/)?(keycloak|live-http|live-accounts)\.py", line (\d+)', log)
statuses = re.findall(r'HTTP Error (\d{3})', log)
errors = re.findall(r'^(?:[\w.]+\.)?([A-Za-z]+(?:Error|Exception)):', log, re.M)
if errors:
    print(f'::error::Exception type {errors[-1]}')
if locations:
    print('::error::Fixture locations ' + ' > '.join(f'{name}.py:{line}' for name, line in locations[-4:]))
if statuses:
    print(f'::error::HTTP status {statuses[-1]}')
PY
    return 1
  fi
  echo "$label passed"
  grep -E '^\[INFO\] Tests run: [0-9]+, Failures: 0, Errors: 0, Skipped: 0$|^  [0-9]+ passed ' "$TMPDIR/$label.log" || true
}
ready() {
  for attempt in {1..120}; do
    if "$@" >/dev/null 2>&1; then return; fi
    sleep 1
  done
  return 1
}
echo "Backend $(git rev-parse HEAD) / frontend $(git -C ../gh-app rev-parse HEAD)"
"$PG17_BIN/postgres" --version
java -version
node --version
echo "HAPI 8.2.0 / Keycloak 26.8.4"
check package mvn -B package
phase=keycloak-start
setsid sh src/test/keycloak-dev.sh > "$TMPDIR/keycloak.log" 2>&1 &
services+=("$!")
ready curl -fsS --cacert "$GH_KEYCLOAK_TEST_DIR/tls.crt" https://127.0.0.1:8443/realms/master
check provision python3 -B src/test/keycloak.py "$GH_KEYCLOAK_TEST_DIR" provision
check storage sh src/test/pg17.sh -o
for mode in schema-owners durable-search tenant-security patient-audit keycloak live; do
  check "$mode" sh src/test/pg17.sh "--$mode" -o
done
phase=backend-start
setsid sh src/test/pg17.sh --serve -o > "$TMPDIR/server.log" 2>&1 &
services+=("$!")
ready grep -q 'Local integration available' "$TMPDIR/server.log"
cd ../gh-app
phase=proxy-start
setsid npm run dev:live > "$TMPDIR/proxy.log" 2>&1 &
services+=("$!")
ready curl -fsS http://127.0.0.1:5173/
phase=browser-database
clusters=("$TMPDIR"/gh-spike.????????)
[[ ${#clusters[@]} -eq 1 && -f "${clusters[0]}/data/postmaster.pid" ]]
export GH_FE04_PG_WORK="${clusters[0]}"
check browser npm run test:live
