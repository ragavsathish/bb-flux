#!/usr/bin/env bash
# bb-flux-description: Enable Touch ID for local macOS sudo (/etc/pam.d/sudo_local)
# bb-flux-profiles: workstation
# bb-flux-host: local
# bb-flux-os: darwin
# bb-flux-sudo: true
set -euo pipefail

ACTION="${1:-check}"
OS="${BB_FLUX_OS:-$(uname -s | tr '[:upper:]' '[:lower:]')}"
SUDO_LOCAL="${BB_FLUX_SUDO_LOCAL:-/etc/pam.d/sudo_local}"
PAM_LINE="auth       sufficient     pam_tid.so"

[ "$OS" = "darwin" ] || exit 2

case "$ACTION" in
  check)
    grep -q 'pam_tid\.so' "$SUDO_LOCAL" 2>/dev/null && exit 0 || exit 1
    ;;
  apply)
    if ! grep -q 'pam_tid\.so' "$SUDO_LOCAL" 2>/dev/null; then
      printf '%s\n' "$PAM_LINE" | sudo tee -a "$SUDO_LOCAL" >/dev/null
    fi
    exit 0
    ;;
  *)
    echo "Usage: $0 {check|apply}" >&2
    exit 3
    ;;
esac
