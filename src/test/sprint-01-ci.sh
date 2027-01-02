#!/usr/bin/env bash
# Run on a fresh runner with the sibling checkout and unpacked Keycloak distribution.
set -euo pipefail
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
  shift
  if ! "$@" > "$TMPDIR/$label.log" 2>&1; then
    echo "$label failed" >&2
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
setsid sh src/test/keycloak-dev.sh > "$TMPDIR/keycloak.log" 2>&1 &
services+=("$!")
ready curl -fsS --cacert "$GH_KEYCLOAK_TEST_DIR/tls.crt" https://127.0.0.1:8443/realms/master
check provision python3 -B src/test/keycloak.py "$GH_KEYCLOAK_TEST_DIR" provision
check storage sh src/test/pg17.sh -o
for mode in schema-owners durable-search tenant-security patient-audit keycloak live; do
  check "$mode" sh src/test/pg17.sh "--$mode" -o
done
setsid sh src/test/pg17.sh --serve -o > "$TMPDIR/server.log" 2>&1 &
services+=("$!")
ready grep -q 'Local integration available' "$TMPDIR/server.log"
cd ../gh-app
setsid npm run dev:live > "$TMPDIR/proxy.log" 2>&1 &
services+=("$!")
ready curl -fsS http://127.0.0.1:5173/
clusters=("$TMPDIR"/gh-spike.????????)
[[ ${#clusters[@]} -eq 1 && -f "${clusters[0]}/data/postmaster.pid" ]]
export GH_FE04_PG_WORK="${clusters[0]}"
check browser npm run test:live
