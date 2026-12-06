#!/usr/bin/env bash
# Offline verification gate (Löyly Module D Lean Daily Loop):
# 1. User/Domain Discovery & Spec firewall (harness/check-docs.sh)
# 2. Technical Discovery OTS risk parity & control linkage (spikes/validate-ots-risks.py)
# 3. Slice 01 acceptance tests (@item-01-001..@item-01-015) via Babashka
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo ">>> [1/3] User/Domain Discovery & Spec Firewall"
"$ROOT/harness/check-docs.sh"

echo ""
echo ">>> [2/3] Technical Discovery OTS Risk Parity & Control Check"
python3 "$ROOT/spikes/validate-ots-risks.py"

echo ""
echo ">>> [3/3] Slices 01 + 02 Acceptance Tests (@item-01-001..018, @item-02-001..008)"
BB_BIN="$(command -v bb || true)"
if [ -z "$BB_BIN" ] && [ -x "$HOME/.local/bin/bb" ]; then
  BB_BIN="$HOME/.local/bin/bb"
fi
if [ -z "$BB_BIN" ]; then
  echo "FAIL: Babashka (bb) not found on PATH or ~/.local/bin/bb" >&2
  exit 1
fi
"$BB_BIN" --version
(cd "$ROOT/impl" && "$BB_BIN" run test)
