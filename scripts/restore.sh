#!/usr/bin/env bash
# Restores a backup created by scripts/backup.sh.
#
#   ./scripts/restore.sh backups/20261223-120000
#   ./scripts/restore.sh backups/20261223-120000 --yes     # non-interactive
#
# What it does:
#   1. Stops api, worker and nginx (no traffic or order writes during restore).
#   2. Restores the MySQL dump into MYSQL_DATABASE (tables are dropped/recreated by mysqldump).
#   3. Replaces the Redis AOF directory with the archived one (volume seckill_redis_data).
#   4. Starts the stack again and waits for the API healthcheck.
#
# DESTRUCTIVE: current database and Redis data are overwritten. Take a fresh backup first if unsure.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if [ ! -f .env ]; then
  echo ".env not found. Run ./scripts/init-env.sh first." >&2
  exit 1
fi

BACKUP_PATH=""
ASSUME_YES=0
for arg in "$@"; do
  case "$arg" in
    --yes|-y) ASSUME_YES=1 ;;
    -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
    -*) echo "Unknown option: $arg" >&2; exit 2 ;;
    *) BACKUP_PATH="$arg" ;;
  esac
done
if [ -z "$BACKUP_PATH" ]; then
  echo "Usage: $0 <backup-dir> [--yes]" >&2
  exit 2
fi
if [ ! -d "$BACKUP_PATH" ]; then
  echo "Backup directory not found: $BACKUP_PATH" >&2
  exit 1
fi

MYSQL_DUMP="$BACKUP_PATH/mysql.sql.gz"
REDIS_ARCHIVE="$BACKUP_PATH/redis-data.tar.gz"
if [ ! -f "$MYSQL_DUMP" ]; then
  echo "Missing $MYSQL_DUMP" >&2
  exit 1
fi
gzip -t "$MYSQL_DUMP"
if [ -f "$REDIS_ARCHIVE" ]; then
  gzip -t "$REDIS_ARCHIVE"
fi

echo "About to restore:"
echo "  MySQL dump     : $MYSQL_DUMP"
if [ -f "$REDIS_ARCHIVE" ]; then
  echo "  Redis snapshot : $REDIS_ARCHIVE"
else
  echo "  Redis snapshot : (absent - Redis will keep its current data)"
fi
if [ "$ASSUME_YES" -ne 1 ]; then
  read -r -p "This OVERWRITES the current database and Redis data. Type 'yes' to continue: " answer
  if [ "$answer" != "yes" ]; then
    echo "Aborted."
    exit 1
  fi
fi

# Make sure the data services are up even if the stack was stopped.
docker compose up -d mysql redis

echo "[1/5] Stopping api, worker and nginx to freeze writes..."
docker compose stop api worker nginx || true

echo "[2/5] Restoring MySQL..."
# The dump contains DROP TABLE / CREATE TABLE (mysqldump default --add-drop-table).
gzip -dc "$MYSQL_DUMP" | docker compose exec -T mysql sh -c 'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"'

if [ -f "$REDIS_ARCHIVE" ]; then
  echo "[3/5] Restoring Redis volume (seckill_redis_data)..."
  docker compose stop redis
  # Top-level compose name is 'seckill', so the named volume is 'seckill_redis_data'.
  # Use the redis image itself so `chown redis:redis` matches the runtime user of the container.
  gzip -dc "$REDIS_ARCHIVE" | docker run --rm -i --entrypoint sh -v seckill_redis_data:/data redis:7.2-alpine -c \
    'rm -rf /data/appendonlydir /data/dump.rdb && tar -xf - -C /data && chown -R redis:redis /data'
  docker compose start redis
else
  echo "[3/5] No redis snapshot in backup; keeping current Redis data."
fi

echo "[4/5] Waiting for MySQL and Redis..."
for _ in $(seq 1 60); do
  if docker compose exec -T mysql sh -c 'mysqladmin ping -h 127.0.0.1 -uroot -p"$MYSQL_ROOT_PASSWORD" --silent' >/dev/null 2>&1; then
    break
  fi
  sleep 2
done
for _ in $(seq 1 30); do
  if docker compose exec -T redis redis-cli PING 2>/dev/null | grep -q PONG; then
    break
  fi
  sleep 1
done
# Give Redis a moment to load the AOF before the worker reconnects.
sleep 2

echo "[5/5] Starting the stack..."
docker compose up -d api worker nginx

echo "Restore finished. Verify with:"
echo "  docker compose ps"
echo "  python3 scripts/smoke_test.py"
