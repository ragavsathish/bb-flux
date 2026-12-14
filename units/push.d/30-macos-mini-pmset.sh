#!/usr/bin/env bash
# bb-flux-description: Keep Mac mini awake (pmset sleep=0 disksleep=0 autorestart=1 womp=1)
# bb-flux-profiles: compact
# bb-flux-host: mini
# bb-flux-sudo: true
set -euo pipefail

ACTION="${1:-check}"

command -v pmset >/dev/null 2>&1 || exit 2

pmset_ready() {
  local out
  out="$(pmset -g custom)"
  printf '%s\n' "$out" | grep -Eq '^[[:space:]]+sleep[[:space:]]+0$' \
    && printf '%s\n' "$out" | grep -Eq '^[[:space:]]+disksleep[[:space:]]+0$'
}

case "$ACTION" in
  check)
    pmset_ready && exit 0 || exit 1
    ;;
  apply)
    if ! pmset_ready; then
      sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1
    fi
    exit 0
    ;;
  *)
    echo "Usage: $0 {check|apply}" >&2
    exit 3
    ;;
esac
