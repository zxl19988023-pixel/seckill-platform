#!/usr/bin/env bash
# Creates a consistent backup of the authoritative MySQL data and a point-in-time Redis snapshot.
#
#   ./scripts/backup.sh
#   BACKUP_DIR=/mnt/backups ./scripts/backup.sh
#
# Output: backups/<timestamp>/{mysql.sql.gz,redis-data.tar.gz,manifest.txt}
# Restore with ./scripts/restore.sh <backup-dir>.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if [ ! -f .env ]; then
  echo ".env not found. Run ./scripts/init-env.sh first." >&2
  exit 1
fi
if ! docker compose ps --status running --services 2>/dev/null | grep -qx mysql; then
  echo "mysql container is not running. Start the stack with: docker compose up -d" >&2
  exit 1
fi

BACKUP_DIR="${BACKUP_DIR:-$ROOT_DIR/backups}"
TS="$(date +%Y%m%d-%H%M%S)"
DEST="$BACKUP_DIR/$TS"
mkdir -p "$DEST"
chmod 700 "$BACKUP_DIR" "$DEST"

echo "[1/2] Dumping MySQL (single transaction, no table locks)..."
# MYSQL_ROOT_PASSWORD / MYSQL_DATABASE are provided by the mysql container environment.
docker compose exec -T mysql sh -c 'exec mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" \
    --single-transaction --quick --routines --triggers --events --set-gtid-purged=OFF \
    --default-character-set=utf8mb4 "$MYSQL_DATABASE"' | gzip -c > "$DEST/mysql.sql.gz"
gzip -t "$DEST/mysql.sql.gz"
echo "      wrote $DEST/mysql.sql.gz ($(du -h "$DEST/mysql.sql.gz" | cut -f1))"

echo "[2/2] Snapshotting Redis AOF directory (BGREWRITEAOF -> tar)..."
# The container runs with appendonly yes. Rewriting the AOF first collapses the dataset into
# a fresh base file, so archiving appendonlydir captures a self-consistent dataset (Redis
# tolerates a truncated trailing command in the incremental file on load).
docker compose exec -T redis redis-cli BGREWRITEAOF >/dev/null
ok=0
for _ in $(seq 1 120); do
  info="$(docker compose exec -T redis redis-cli INFO persistence 2>/dev/null | tr -d '\r')"
  if echo "$info" | grep -q '^aof_rewrite_in_progress:0' \
     && echo "$info" | grep -q '^aof_last_bgrewrite_status:ok'; then
    ok=1
    break
  fi
  sleep 1
done
if [ "$ok" -ne 1 ]; then
  echo "Redis BGREWRITEAOF did not complete successfully. Aborting." >&2
  rm -f "$DEST/mysql.sql.gz"
  exit 1
fi
docker compose exec -T redis sh -c 'cd /data && set -- appendonlydir; [ -f dump.rdb ] && set -- "$@" dump.rdb; exec tar -cf - "$@"' \
  | gzip -c > "$DEST/redis-data.tar.gz"
gzip -t "$DEST/redis-data.tar.gz"
echo "      wrote $DEST/redis-data.tar.gz ($(du -h "$DEST/redis-data.tar.gz" | cut -f1))"

{
  echo "created_at=$TS"
  echo "mysql_dump=mysql.sql.gz"
  echo "redis_snapshot=redis-data.tar.gz"
  echo "git_commit=$(git -C "$ROOT_DIR" rev-parse --short HEAD 2>/dev/null || echo unknown)"
} > "$DEST/manifest.txt"

echo "Backup complete: $DEST"
echo "Note: MySQL is authoritative for orders/activities/users. Redis holds live reservation state"
echo "and the not-yet-relayed outbox stream, so stop writes and restore both together."
