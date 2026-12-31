#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ "${1:-}" = --build || ! -f svelte/dist/index.html || ! -f rune/dist/index.html ]]; then
  npm ci --no-fund --no-audit
  npm run build
  rune/build.sh
fi
exec node server.mjs
