#!/usr/bin/env bash
# bb-flux-description: Start Tailscale Homebrew service on Mac mini
# bb-flux-profiles: compact
# bb-flux-host: mini
# bb-flux-sudo: true
set -euo pipefail

ACTION="${1:-check}"

command -v brew >/dev/null 2>&1 || exit 2

case "$ACTION" in
  check)
    brew services list | grep -Eq '^tailscale[[:space:]]+started' && exit 0 || exit 1
    ;;
  apply)
    if ! brew services list | grep -Eq '^tailscale[[:space:]]+started'; then
      sudo brew services start tailscale
    fi
    exit 0
    ;;
  *)
    echo "Usage: $0 {check|apply}" >&2
    exit 3
    ;;
esac
