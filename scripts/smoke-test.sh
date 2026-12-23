#!/usr/bin/env bash
# Convenience wrapper; the actual smoke test is scripts/smoke_test.py.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
exec python3 "$ROOT_DIR/scripts/smoke_test.py" "$@"
