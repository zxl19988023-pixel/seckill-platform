#!/usr/bin/env bash
# Generates .env with strong random secrets. Usage: ./scripts/init-env.sh [--force]
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$ROOT_DIR/.env"
EXAMPLE_FILE="$ROOT_DIR/.env.example"
FORCE=0
if [ "${1:-}" = "--force" ]; then
  FORCE=1
fi

if [ ! -f "$EXAMPLE_FILE" ]; then
  echo "Missing $EXAMPLE_FILE" >&2
  exit 1
fi

if [ -f "$ENV_FILE" ] && [ "$FORCE" -ne 1 ]; then
  echo ".env already exists at $ENV_FILE (use --force to regenerate secrets)."
  exit 0
fi

if [ "$FORCE" -eq 1 ] && [ -f "$ENV_FILE" ]; then
  BACKUP="$ENV_FILE.bak.$(date +%Y%m%d%H%M%S)"
  cp "$ENV_FILE" "$BACKUP"
  echo "Existing .env backed up to $BACKUP"
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 is required to generate .env safely" >&2
  exit 1
fi

python3 - "$EXAMPLE_FILE" "$ENV_FILE" <<'PY'
import base64
import os
import secrets
import sys

example_file, env_file = sys.argv[1], sys.argv[2]
generated = {
    "MYSQL_ROOT_PASSWORD": secrets.token_hex(24),
    "MYSQL_PASSWORD": secrets.token_hex(24),
    "REDIS_PASSWORD": secrets.token_hex(24),
    # 48 random bytes -> 64 base64 chars, well above the 32-byte HS256 minimum.
    "JWT_SECRET": base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
    "ADMIN_PASSWORD": secrets.token_hex(16),
    "GRAFANA_ADMIN_PASSWORD": secrets.token_hex(16),
}

out_lines = []
with open(example_file, "r", encoding="utf-8") as fh:
    for line in fh:
        stripped = line.rstrip("\n")
        key = stripped.split("=", 1)[0] if "=" in stripped and not stripped.lstrip().startswith("#") else None
        if key in generated:
            out_lines.append(f"{key}={generated[key]}\n")
        else:
            out_lines.append(line)

tmp_file = env_file + ".tmp"
fd = os.open(tmp_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w", encoding="utf-8") as fh:
    fh.writelines(out_lines)
os.replace(tmp_file, env_file)
os.chmod(env_file, 0o600)
PY

echo "Created $ENV_FILE with generated secrets (mode 600)."
echo "Next steps:"
echo "  docker compose up -d --build"
echo "  python3 scripts/smoke_test.py"
echo "For observability: docker compose --profile observability up -d"
