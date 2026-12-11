#!/usr/bin/env bash
# Starts the built backend image the way a server would (empty database, ORDINARY database user)
# and runs the school API checks against it. CI runs this; so can you:
#   docker build -t backend:test . && scripts/ci/container-test.sh backend:test
set -euo pipefail
image=${1:?usage: container-test.sh IMAGE}
cd "$(dirname "$0")/../.."

net=eduapp-ctest db=eduapp-ctest-db redis=eduapp-ctest-redis app=eduapp-ctest-app
super_pw=$(openssl rand -hex 16) app_pw=$(openssl rand -hex 16)

cleanup() {
  rc=$?
  [ $rc -ne 0 ] && { echo "--- last backend log lines"; docker logs "$app" 2>&1 | tail -80; }
  docker rm -f "$app" "$db" "$redis" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
  exit $rc
}
trap cleanup EXIT

wait_for() { # description, command...
  local what=$1; shift
  for _ in $(seq 1 90); do "$@" >/dev/null 2>&1 && return 0; sleep 2; done
  echo "timed out waiting for $what"; return 1
}

docker network create "$net" >/dev/null
docker run -d --name "$db" --network "$net" -p 127.0.0.1:25432:5432 -e POSTGRES_PASSWORD="$super_pw" postgres:16-alpine >/dev/null
docker run -d --name "$redis" --network "$net" redis:7-alpine >/dev/null
# -h 127.0.0.1: the temporary server used during first-time setup does not listen on TCP.
wait_for "the database" docker exec "$db" pg_isready -h 127.0.0.1 -U postgres
echo "create role eduapp login nosuperuser nobypassrls password '$app_pw'; create database eduapp owner eduapp;" |
  docker exec -i "$db" psql -q -v ON_ERROR_STOP=1 -U postgres

docker run -d --name "$app" --network "$net" -p 127.0.0.1:28080:8080 \
  -e SPRING_PROFILES_ACTIVE=prod \
  -e SPRING_DATASOURCE_URL="jdbc:postgresql://$db:5432/eduapp" \
  -e SPRING_DATASOURCE_USERNAME=eduapp -e SPRING_DATASOURCE_PASSWORD="$app_pw" \
  -e SPRING_DATA_REDIS_HOST="$redis" \
  -e JWT_SECRET="$(openssl rand -hex 32)" \
  -e FRONTEND_URL=http://localhost:3000 \
  -e PAYHERE_MERCHANT_ID=ci-test -e PAYHERE_MERCHANT_SECRET="$(openssl rand -hex 16)" \
  -e AI_SERVICE_URL=http://127.0.0.1:1 \
  -e MARKING_SCHOOL_SWEEPER_INITIAL_MS=900000 \
  "$image" >/dev/null
wait_for "the backend" curl -fsS http://127.0.0.1:28080/actuator/health
# Logged just after startup, so it can trail the health check by a moment.
ordinary_user() { docker logs "$app" 2>&1 | grep "RLS is enforceable" >/dev/null; }
wait_for "confirmation that the backend is an ordinary database user" ordinary_user

PGHOST=127.0.0.1 PGPORT=25432 PGUSER=postgres PGPASSWORD="$super_pw" PGDATABASE=eduapp \
API_BASE=http://127.0.0.1:28080 REDIS_CLI="docker exec -i $redis redis-cli" REPORT_DIR="$(mktemp -d)" \
  python3 scripts/api-tests/run_school_tests.py
