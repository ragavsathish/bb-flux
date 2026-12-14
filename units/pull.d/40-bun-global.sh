#!/usr/bin/env bash
# bb-flux-description: Unprivileged Bun global CLI tool bundle (SHA-256 stamp)
# bb-flux-profiles: workstation
set -euo pipefail

ACTION="${1:-check}"
BDIR="${BB_FLUX_BUN_DIR:-$HOME/mac-setup/bun-global}"
PKG_JSON="$BDIR/package.json"
NM_DIR="$BDIR/node_modules"
STAMP="$NM_DIR/.bb-flux-pkg-sha256"

command -v bun >/dev/null 2>&1 || exit 2

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

case "$ACTION" in
  check)
    [ -f "$PKG_JSON" ] || exit 1
    [ -d "$NM_DIR" ] && [ -f "$STAMP" ] || exit 1
    WANT="$(sha256_file "$PKG_JSON")"
    HAVE="$(tr -d '[:space:]' < "$STAMP")"
    [ "$WANT" = "$HAVE" ] && exit 0 || exit 1
    ;;
  apply)
    if [ ! -f "$PKG_JSON" ]; then
      echo "bun-global missing package.json: $PKG_JSON" >&2
      exit 3
    fi
    WANT="$(sha256_file "$PKG_JSON")"
    if [ -d "$NM_DIR" ] && [ -f "$STAMP" ] && [ "$(tr -d '[:space:]' < "$STAMP")" = "$WANT" ]; then
      exit 0
    fi
    (cd "$BDIR" && bun install)
    if [ -d "$NM_DIR" ]; then
      printf '%s\n' "$WANT" > "$STAMP"
    fi
    exit 0
    ;;
  prune)
    exit 2
    ;;
  *)
    echo "Usage: $0 {check|apply|prune}" >&2
    exit 3
    ;;
esac
