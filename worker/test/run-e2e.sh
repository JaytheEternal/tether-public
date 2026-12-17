#!/usr/bin/env bash
# Starts the fake weather server and `wrangler dev`, runs the end-to-end test, then stops both.
# Works on Linux/macOS and in Git Bash on Windows (no setsid there; the process tree is stopped with taskkill).
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .dev.vars ] || cp .dev.vars.example .dev.vars
LOGS="${TMPDIR:-/tmp}"
# Local dev must not take the production custom-domain route: with it, requests look like they come to the
# real domain and the OAuth challenge loses its local resource_metadata address. Test on a copy without it.
grep -v '"routes"' wrangler.jsonc > wrangler.e2e.jsonc
# Fresh local storage every run: the test expects a phone that has never checked in.
rm -rf .wrangler/e2e-state
node test/fake-weather.mjs > "$LOGS/fake-weather.log" 2>&1 & FAKE=$!
if command -v setsid > /dev/null; then
  WRANGLER_SEND_METRICS=false setsid npx wrangler dev -c wrangler.e2e.jsonc --persist-to .wrangler/e2e-state --port 8787 --ip 127.0.0.1 > "$LOGS/wrangler-dev.log" 2>&1 & DEV=$!
else
  WRANGLER_SEND_METRICS=false npx wrangler dev -c wrangler.e2e.jsonc --persist-to .wrangler/e2e-state --port 8787 --ip 127.0.0.1 > "$LOGS/wrangler-dev.log" 2>&1 & DEV=$!
fi
stop() {
  rm -f wrangler.e2e.jsonc
  kill $FAKE 2>/dev/null || true
  if command -v taskkill > /dev/null && [ -r "/proc/$DEV/winpid" ]; then
    taskkill //F //T //PID "$(cat /proc/$DEV/winpid)" > /dev/null 2>&1 || true
  else
    kill -- -$DEV 2>/dev/null || kill $DEV 2>/dev/null || true
  fi
}
trap stop EXIT
for _ in $(seq 1 60); do curl -s -o /dev/null http://localhost:8787/ && break; sleep 1; done
node test/e2e.mjs
