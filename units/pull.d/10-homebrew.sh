#!/usr/bin/env bash
# bb-flux-description: Homebrew taps, formulae, and casks (additive --no-upgrade)
# bb-flux-profiles: workstation compact
set -euo pipefail

ACTION="${1:-check}"
STATE_DIR="${BB_FLUX_STATE_DIR:-$HOME/.local/state/${BB_FLUX_FLEET:-bb-flux}}"
BREWFILE="$STATE_DIR/Brewfile"

command -v brew >/dev/null 2>&1 || exit 2

# Deterministic sorted package declarations (taps -> brews -> casks)
TAPS=(
  "borkdude/brew"
  "oven-sh/bun"
)

BREWS=(
  "babashka"
  "bun"
  "docker"
  "docker-compose"
  "fd"
  "git"
  "lima"
  "oras"
  "ripgrep"
  "zsh"
)

CASKS=(
  "antigravity"
  "brave-browser"
  "claude-code"
  "codex"
  "font-source-code-pro"
  "iterm2"
  "keeper-password-manager"
  "zed"
)

validate_pkg_name() {
  local name="$1"
  if ! [[ "$name" =~ ^[A-Za-z0-9@][A-Za-z0-9@._/+-]*$ ]]; then
    echo "unsafe package identifier refused: $name" >&2
    exit 3
  fi
}

render_brewfile() {
  local item
  for item in "${TAPS[@]}"; do
    validate_pkg_name "$item"
    printf 'tap "%s"\n' "$item"
  done
  for item in "${BREWS[@]}"; do
    validate_pkg_name "$item"
    printf 'brew "%s"\n' "$item"
  done
  for item in "${CASKS[@]}"; do
    validate_pkg_name "$item"
    printf 'cask "%s"\n' "$item"
  done
}

EXPECTED="$(render_brewfile)"

case "$ACTION" in
  check)
    [ -f "$BREWFILE" ] || exit 1
    CURRENT="$(cat "$BREWFILE")"
    [ "$CURRENT" = "$EXPECTED" ] || exit 1
    brew bundle check --no-upgrade --file="$BREWFILE" >/dev/null 2>&1 && exit 0 || exit 1
    ;;
  apply)
    mkdir -p "$STATE_DIR"
    if [ ! -f "$BREWFILE" ] || [ "$(cat "$BREWFILE")" != "$EXPECTED" ]; then
      TMP="${BREWFILE}.tmp.$$"
      printf '%s\n' "$EXPECTED" > "$TMP"
      mv -f "$TMP" "$BREWFILE"
    fi
    if ! brew bundle check --no-upgrade --file="$BREWFILE" >/dev/null 2>&1; then
      brew bundle install --no-upgrade --file="$BREWFILE"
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
