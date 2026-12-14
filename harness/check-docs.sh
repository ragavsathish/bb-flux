#!/usr/bin/env bash
# Löyly Module A + B Discovery & Spec gate:
# 1. Raw immutability: every file in raw/ (except SHA256SUMS) is recorded & verified
# 2. Spec firewall: no implementation/stack/vendor/OS vocabulary in docs/wiki/, docs/plan/, specs/
# 3. Minimum reference rule: every wiki page and slice plan cites upstream raw/ or docs/
# 4. Slice grounding: every docs/plan/<slice>/ is linked in docs/wiki/index.md
# 5. Scenario stamping: every Scenario in docs/plan/*/spec.feature has an @item-NN-NNN tag
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FAIL=0

echo "=== 1. Raw Evidence Integrity (raw/SHA256SUMS) ==="
if [ ! -f "$ROOT/raw/SHA256SUMS" ]; then
  echo "FAIL: raw/SHA256SUMS is missing" >&2
  FAIL=1
else
  if command -v sha256sum >/dev/null 2>&1; then
    SHA_OK=$(cd "$ROOT/raw" && sha256sum -c SHA256SUMS --quiet && echo yes || echo no)
  else
    SHA_OK=$(cd "$ROOT/raw" && shasum -a 256 -c SHA256SUMS --status && echo yes || echo no)
  fi
  if [ "$SHA_OK" != "yes" ]; then
    echo "FAIL: raw/SHA256SUMS checksum mismatch" >&2
    FAIL=1
  fi
  UNTRACKED=$(cd "$ROOT/raw" && find . -type f ! -name 'SHA256SUMS' | sed 's|^\./||' | sort | while read -r f; do
    grep -Fq "  $f" SHA256SUMS || echo "$f"
  done)
  if [ -n "$UNTRACKED" ]; then
    echo "FAIL: unhashed file(s) under raw/:" >&2
    echo "$UNTRACKED" >&2
    FAIL=1
  else
    echo "  ok  all raw/ files verified against raw/SHA256SUMS"
  fi
fi

echo "=== 2. User/Domain Discovery Firewall (docs/wiki/, docs/architecture/, docs/plan/, specs/) ==="
FORBIDDEN='\b(Babashka|Clojure|EDN|Flux|Kustomization|GitRepository|Git|GitHub|SSH|launchd|launchctl|Homebrew|Brewfile|macOS|Linux|Docker|Kubernetes|Ansible|Python|TypeScript|Node\.js|SQLite|Postgres|PostgreSQL|sudo|mise|chezmoi|nix-darwin|bb-flux|converge\.clj|bb\.edn|state\.edn|status\.edn|mac-setup|mac-fleet|mac-gitops)\b'
SCAN_DIRS=()
for d in "$ROOT/docs/wiki" "$ROOT/docs/architecture" "$ROOT/docs/plan" "$ROOT/specs"; do
  [ -d "$d" ] && SCAN_DIRS+=("$d")
done
if [ "${#SCAN_DIRS[@]}" -gt 0 ] && grep -rnE "$FORBIDDEN" "${SCAN_DIRS[@]}"; then
  echo "FAIL: technical/stack vocabulary found inside User/Domain Discovery firewall (move to spikes/)" >&2
  FAIL=1
else
  echo "  ok  docs/wiki/, docs/architecture/, docs/plan/, and specs/ are 100% stack-free"
fi

echo "=== 3. Minimum Reference Rule (docs/wiki/ & docs/plan/*/plan.md) ==="
REF_FAIL=0
for f in "$ROOT"/docs/wiki/*.md "$ROOT"/docs/plan/*/plan.md; do
  [ -f "$f" ] || continue
  if ! grep -qE 'raw/|\.\./|\.md\)' "$f"; then
    echo "FAIL: $f has no citation to raw/ or docs/" >&2
    REF_FAIL=1
    FAIL=1
  fi
done
if [ "$REF_FAIL" -eq 0 ]; then
  echo "  ok  every wiki page and slice plan cites upstream evidence or sibling docs"
fi

echo "=== 4. Slice Grounding (docs/plan/ -> docs/wiki/index.md) ==="
IDX="$ROOT/docs/wiki/index.md"
if [ -d "$ROOT/docs/plan" ]; then
  for d in "$ROOT"/docs/plan/*/; do
    [ -d "$d" ] || continue
    slug="$(basename "$d")"
    if ! grep -q "$slug" "$IDX"; then
      echo "FAIL: slice $slug is not linked in docs/wiki/index.md" >&2
      FAIL=1
    else
      echo "  ok  $slug grounded in docs/wiki/index.md"
    fi
  done
else
  echo "  ok  docs/plan/ not created yet"
fi

echo "=== 5. Gherkin Scenario Stamping (@item-NN-NNN) ==="
STAMP_FAIL=0
for sf in "$ROOT"/docs/plan/*/spec.feature; do
  [ -f "$sf" ] || continue
  if ! python3 - "$sf" <<'PY'
import re, sys
path = sys.argv[1]
pending = None
errors = []
count = 0
with open(path, encoding="utf-8") as fh:
    for lineno, line in enumerate(fh, 1):
        s = line.strip()
        if s.startswith("@"):
            tags = re.findall(r"@item-(\d+-\d+)", s)
            if tags:
                pending = tags[-1]
        elif re.match(r"^\s*Rule:", line):
            pending = None
        elif re.match(r"^\s*Scenario(?: Outline)?:\s*(.+?)\s*$", line):
            count += 1
            if not pending:
                errors.append(f"  {path}:{lineno}: UNSTAMPED: {s}")
            pending = None
if count == 0:
    print(f"FAIL: {path} has zero scenarios", file=sys.stderr)
    sys.exit(1)
if errors:
    print("\n".join(errors), file=sys.stderr)
    sys.exit(1)
print(f"  ok  {path} ({count} stamped scenarios)")
PY
  then
    STAMP_FAIL=1
    FAIL=1
  fi
done
if [ "$STAMP_FAIL" -ne 0 ]; then
  echo "FAIL: unstamped scenarios found" >&2
fi

exit "$FAIL"
