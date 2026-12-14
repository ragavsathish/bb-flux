#!/usr/bin/env bash
# bb-flux-description: Zsh config dir (0700) and ~/.zshrc source lines for keeper and bun-global
# bb-flux-profiles: workstation
set -euo pipefail

ACTION="${1:-check}"
ZSH_DIR="$HOME/.config/zsh"
ZSHRC="$HOME/.zshrc"
LINE1='[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh'
LINE2='[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh'

octal_mode() {
  stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1" 2>/dev/null || echo ""
}

has_exact_line() {
  local file="$1" needle="$2"
  [ -f "$file" ] || return 1
  tr -d '\r' < "$file" | grep -qxF "$needle" 2>/dev/null
}

append_missing_lines() {
  local tmp="${ZSHRC}.tmp.$$"
  : > "$tmp"
  if [ -f "$ZSHRC" ] && [ -s "$ZSHRC" ]; then
    tr -d '\r' < "$ZSHRC" > "$tmp"
    # Guarantee trailing newline before appending
    if [ "$(tail -c 1 "$tmp" | wc -l | tr -d ' ')" -eq 0 ]; then
      printf '\n' >> "$tmp"
    fi
  fi
  for ln in "$LINE1" "$LINE2"; do
    if ! grep -qxF "$ln" "$tmp" 2>/dev/null; then
      printf '%s\n' "$ln" >> "$tmp"
    fi
  done
  mv -f "$tmp" "$ZSHRC"
}

case "$ACTION" in
  check)
    [ -d "$ZSH_DIR" ] || exit 1
    [ "$(octal_mode "$ZSH_DIR")" = "700" ] || exit 1
    has_exact_line "$ZSHRC" "$LINE1" || exit 1
    has_exact_line "$ZSHRC" "$LINE2" || exit 1
    exit 0
    ;;
  apply)
    mkdir -p "$ZSH_DIR"
    chmod 700 "$ZSH_DIR"
    if ! has_exact_line "$ZSHRC" "$LINE1" || ! has_exact_line "$ZSHRC" "$LINE2"; then
      append_missing_lines
    fi
    exit 0
    ;;
  prune)
    if has_exact_line "$ZSHRC" "$LINE1" || has_exact_line "$ZSHRC" "$LINE2"; then
      TMP="${ZSHRC}.tmp.$$"
      tr -d '\r' < "$ZSHRC" | grep -vxF "$LINE1" | grep -vxF "$LINE2" > "$TMP" || true
      mv -f "$TMP" "$ZSHRC"
      exit 0
    fi
    exit 2
    ;;
  *)
    echo "Usage: $0 {check|apply|prune}" >&2
    exit 3
    ;;
esac
