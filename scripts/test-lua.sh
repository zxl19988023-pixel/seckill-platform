#!/usr/bin/env bash
# Starts a disposable local redis-server and runs the Java integration tests that exercise
# the real Lua scripts (atomic reservation, rate limit, sale window, rollback, concurrency).
# Requirements: redis-server, redis-cli, Java 17, Maven.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PORT="${LUA_TEST_REDIS_PORT:-16399}"

if ! command -v redis-server >/dev/null 2>&1 || ! command -v redis-cli >/dev/null 2>&1; then
  echo "redis-server/redis-cli not found. Install Redis locally, or run the same test in CI (see .github/workflows/ci.yml)." >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
cleanup() {
  redis-cli -p "$PORT" shutdown nosave >/dev/null 2>&1 || true
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

redis-server --port "$PORT" --bind 127.0.0.1 --save "" --appendonly no --daemonize yes \
  --dir "$TMP_DIR" --pidfile "$TMP_DIR/redis.pid" --logfile "$TMP_DIR/redis.log"

ready=0
for _ in $(seq 1 30); do
  if redis-cli -p "$PORT" ping 2>/dev/null | grep -q PONG; then
    ready=1
    break
  fi
  sleep 0.2
done
if [ "$ready" -ne 1 ]; then
  echo "Temporary redis-server did not start; log:" >&2
  cat "$TMP_DIR/redis.log" >&2 || true
  exit 1
fi

cd "$ROOT_DIR"
SECKILL_IT_REDIS=true REDIS_HOST=127.0.0.1 REDIS_PORT="$PORT" \
  mvn -B -ntp -pl seckill-core -am \
  -Dtest=SeckillReservationIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
