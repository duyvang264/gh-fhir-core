#!/bin/sh
# Use a disposable native cluster or a disposable local Docker container.
set -eu
cd "$(dirname "$0")/../.."
umask 077
test_class=PostgresIT
if [ "${1:-}" = "--live" ] || [ "${1:-}" = "--serve" ]; then
  test_class=PatientLiveIT
  if [ "$1" = "--serve" ]; then export GH_LIVE_SERVE=1; fi
  shift
  : "${GH_KEYCLOAK_TEST_DIR:?Set the private Keycloak fixture directory}"
  if [ "$test_class" = PatientLiveIT ] && [ "${GH_LIVE_SERVE:-}" != 1 ]; then
    python3 -B src/test/keycloak.py "$GH_KEYCLOAK_TEST_DIR" refresh
  fi
  python3 -B src/test/live-accounts.py "$GH_KEYCLOAK_TEST_DIR" setup
  set -- "-Djavax.net.ssl.trustStore=$GH_KEYCLOAK_TEST_DIR/trust.p12" -Djavax.net.ssl.trustStorePassword=changeit "$@"
elif [ "${1:-}" = "--patient-audit" ]; then
  test_class=PatientAuditIT
  shift
elif [ "${1:-}" = "--keycloak" ]; then
  test_class=KeycloakIT
  shift
  : "${GH_KEYCLOAK_TEST_DIR:?Set the private Keycloak fixture directory}"
  python3 src/test/keycloak.py "$GH_KEYCLOAK_TEST_DIR" refresh
  set -- "-Djavax.net.ssl.trustStore=$GH_KEYCLOAK_TEST_DIR/trust.p12" -Djavax.net.ssl.trustStorePassword=changeit "$@"
elif [ "${1:-}" = "--tenant-security" ]; then
  test_class=TenantSecurityIT
  shift
elif [ "${1:-}" = "--durable-search" ]; then
  test_class=DurableSearchIT
  shift
elif [ "${1:-}" = "--schema-owners" ]; then
  test_class=SchemaOwnersIT
  shift
fi
unset PGSERVICE PGSERVICEFILE PGHOSTADDR PGOPTIONS PGDATABASE PGPORT PGHOST PGUSER PGDATA
if [ -z "${PG17_BIN:-}" ]; then
  for dir in /opt/homebrew/opt/postgresql@17/bin /usr/local/opt/postgresql@17/bin /usr/lib/postgresql/17/bin; do
    if [ -x "$dir/postgres" ]; then PG17_BIN=$dir; break; fi
  done
fi
if [ -n "${PG17_BIN:-}" ]; then
  # Minimal PG17 distributions omit the standalone CREATE DATABASE client.
  createdb_bin="$PG17_BIN/createdb"
  if [ ! -x "$createdb_bin" ]; then createdb_bin=$(command -v createdb); fi
  for tool in postgres initdb pg_ctl; do
    case "$("$PG17_BIN/$tool" --version)" in
      *" 17."*) ;;
      *) echo "PostgreSQL 17 required for $tool" >&2; exit 1 ;;
    esac
  done
else
  endpoint=${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}
  case "$endpoint" in
    unix://*) docker info >/dev/null ;;
    *) echo 'Local Docker socket or PG17_BIN required' >&2; exit 1 ;;
  esac
fi
GH_SPIKE_PASSWORD=$(openssl rand -hex 32)
GH_SPIKE_DB=gh_spike_$(openssl rand -hex 12)
export GH_SPIKE_PASSWORD GH_SPIKE_DB
work=$(mktemp -d "${TMPDIR:-/tmp}/gh-spike.XXXXXXXX")
container=
cleanup() {
  if [ -n "$container" ]; then
    docker rm -fv "$container" >/dev/null
  elif [ -f "$work/data/postmaster.pid" ]; then
    "$PG17_BIN/pg_ctl" -D "$work/data" -m fast -w stop || return 1
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 1' INT TERM
if [ -n "${PG17_BIN:-}" ]; then
  GH_SPIKE_PORT=$(python3 -c 'import socket
with socket.socket() as s:
    s.bind(("127.0.0.1",0))
    print(s.getsockname()[1])')
  printf '%s\n' "$GH_SPIKE_PASSWORD" > "$work/pw"
  "$PG17_BIN/initdb" -D "$work/data" -U gh_spike --pwfile="$work/pw" -A scram-sha-256 -E UTF8 --locale=C
  "$PG17_BIN/pg_ctl" -D "$work/data" -o "-p $GH_SPIKE_PORT -h 127.0.0.1 -k ''" -w start
  PGPASSWORD="$GH_SPIKE_PASSWORD" "$createdb_bin" -h 127.0.0.1 -p "$GH_SPIKE_PORT" -U gh_spike -w "$GH_SPIKE_DB"
else
  container=$(POSTGRES_PASSWORD="$GH_SPIKE_PASSWORD" docker run -d -p 127.0.0.1::5432 \
    -e POSTGRES_USER=gh_spike -e POSTGRES_PASSWORD -e POSTGRES_DB="$GH_SPIKE_DB" postgres:17)
  tries=0
  until docker exec "$container" pg_isready -q -h 127.0.0.1 -U gh_spike -d "$GH_SPIKE_DB"; do
    tries=$((tries+1))
    [ "$tries" -lt 60 ] || exit 1
    sleep 1
  done
  GH_SPIKE_PORT=$(docker port "$container" 5432/tcp)
  GH_SPIKE_PORT=${GH_SPIKE_PORT#127.0.0.1:}
fi
export GH_SPIKE_PORT
if [ "$test_class" = SchemaOwnersIT ]; then
  mvn "$@" -DskipTests package
fi
mvn "$@" -Ppg17-spike -Dtest="$test_class" test
