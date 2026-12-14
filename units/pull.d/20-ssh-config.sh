#!/usr/bin/env bash
# bb-flux-description: SSH config.d directory (0700) and top Include config.d/* line
# bb-flux-profiles: workstation
set -euo pipefail

ACTION="${1:-check}"
SSH_DIR="$HOME/.ssh"
CONF_D="$SSH_DIR/config.d"
SSH_CFG="$SSH_DIR/config"
LINE="Include config.d/*"

octal_mode() {
  stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1" 2>/dev/null || echo ""
}

has_exact_line() {
  local file="$1" needle="$2"
  [ -f "$file" ] || return 1
  grep -qxF "$needle" "$file" 2>/dev/null
}

case "$ACTION" in
  check)
    [ -d "$CONF_D" ] || exit 1
    [ "$(octal_mode "$CONF_D")" = "700" ] || exit 1
    has_exact_line "$SSH_CFG" "$LINE" || exit 1
    exit 0
    ;;
  apply)
    mkdir -p "$CONF_D"
    chmod 700 "$SSH_DIR" "$CONF_D"
    if ! has_exact_line "$SSH_CFG" "$LINE"; then
      TMP="${SSH_CFG}.tmp.$$"
      {
        printf '%s\n' "$LINE"
        if [ -f "$SSH_CFG" ] && [ -s "$SSH_CFG" ]; then
          tr -d '\r' < "$SSH_CFG"
          # Ensure trailing newline if source lacked one
          [ "$(tail -c 1 "$SSH_CFG" | wc -l | tr -d ' ')" -eq 0 ] && printf '\n' || true
        fi
      } > "$TMP"
      mv -f "$TMP" "$SSH_CFG"
      chmod 600 "$SSH_CFG"
    fi
    exit 0
    ;;
  prune)
    if has_exact_line "$SSH_CFG" "$LINE"; then
      TMP="${SSH_CFG}.tmp.$$"
      grep -vxF "$LINE" "$SSH_CFG" > "$TMP" || true
      mv -f "$TMP" "$SSH_CFG"
      exit 0
    fi
    exit 2
    ;;
  *)
    echo "Usage: $0 {check|apply|prune}" >&2
    exit 3
    ;;
esac
