#!/usr/bin/env bash
# Runs the k6 hot-path load test in a container on the compose network.
#
#   RATE=3000 DURATION=60s STOCK=2000 ./scripts/loadtest.sh
#   BASE_URL=http://nginx RATE=5000 ./scripts/loadtest.sh      # through the Nginx edge
#
# The stack must already be running (docker compose up -d).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if [ ! -f .env ]; then
  echo ".env not found. Run ./scripts/init-env.sh first." >&2
  exit 1
fi

# Values passed on the command line override .env via compose interpolation.
mkdir -p "$ROOT_DIR/loadtest/results"
docker compose --profile loadtest run --rm --no-deps k6 run /scripts/seckill.js
