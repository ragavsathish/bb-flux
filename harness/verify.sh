#!/usr/bin/env bash
# Offline verification & evidence gate (Löyly Module D Lean Daily Loop):
# 1. User/Domain Discovery & Spec firewall (harness/check-docs.sh)
# 2. Technical Discovery OTS risk parity & control linkage (spikes/validate-ots-risks.py)
# 3. Slices 01–03 acceptance tests + real state.edn checks + live evidence capture (bb run test-evidence)
# 4. End-to-End Traceability & Verification Evidence Gate (harness/build-evidence.py)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo ">>> [1/4] User/Domain Discovery & Spec Firewall"
"$ROOT/harness/check-docs.sh"

echo ""
echo ">>> [2/4] Technical Discovery OTS Risk Parity & Control Check"
python3 "$ROOT/spikes/validate-ots-risks.py"

echo ""
echo ">>> [3/4] Slices 01–03 Acceptance Tests & Live Evidence Capture"
BB_BIN="$(command -v bb || true)"
for cand in /opt/homebrew/bin/bb /usr/local/bin/bb "$HOME/.local/bin/bb"; do
  if [ -z "$BB_BIN" ] && [ -x "$cand" ]; then
    BB_BIN="$cand"
  fi
done
if [ -z "$BB_BIN" ]; then
  echo "FAIL: Babashka (bb) not found on PATH, /opt/homebrew/bin/bb, or ~/.local/bin/bb" >&2
  exit 1
fi
"$BB_BIN" --version
(cd "$ROOT/impl" && "$BB_BIN" run test-evidence)

echo ""
echo ">>> [4/4] End-to-End Traceability & Verification Evidence Gate"
python3 "$ROOT/harness/build-evidence.py"
if [ -d "$ROOT/evidence/provenance-staging" ]; then
  python3 "$ROOT/harness/attach-provenance.py" --staging-dir "$ROOT/evidence/provenance-staging"
fi
