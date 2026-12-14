#!/usr/bin/env bash
# bb-flux-description: ThinkPad T480 Synaptics 06cb:009a fingerprint via open-fprintd + python3-validity + PAM for sudo
# bb-flux-profiles: ubuntu-t480
# bb-flux-host: local
# bb-flux-os: linux
# bb-flux-sudo: true
set -euo pipefail

ACTION="${1:-check}"
OS="${BB_FLUX_OS:-$(uname -s | tr '[:upper:]' '[:lower:]')}"
[ "$OS" = "linux" ] || exit 2

command -v lsusb >/dev/null 2>&1 || exit 2
# Hardware gate: only apply on machines with ThinkPad T480 Synaptics 06cb:009a sensor
lsusb -d 06cb:009a 2>/dev/null | grep -qi '06cb:009a' || exit 2

PAM_SUDO="${BB_FLUX_PAM_SUDO:-/etc/pam.d/sudo}"
APT_SOURCES_DIR="${BB_FLUX_APT_SOURCES_DIR:-/etc/apt/sources.list.d}"
PAM_LINE="auth    sufficient    pam_fprintd.so"
PPA_SLUG="uunicorn/open-fprintd"
REQUIRED_PKGS=(open-fprintd fprintd-clients python3-validity libpam-fprintd)

pkg_installed() {
  local st
  st="$(dpkg-query -W -f='${Status}\n' "$1" 2>/dev/null || true)"
  [ "$st" = "install ok installed" ]
}

ppa_configured() {
  [ -d "$APT_SOURCES_DIR" ] && grep -rq "uunicorn.*open-fprintd" "$APT_SOURCES_DIR" 2>/dev/null
}

services_ready() {
  systemctl is-enabled python3-validity.service >/dev/null 2>&1 \
    && systemctl is-active python3-validity.service >/dev/null 2>&1 \
    && systemctl is-enabled open-fprintd.service >/dev/null 2>&1 \
    && systemctl is-active open-fprintd.service >/dev/null 2>&1
}

pam_sudo_ready() {
  [ -f "$PAM_SUDO" ] && grep -Eq '^[[:space:]]*auth[[:space:]]+sufficient[[:space:]]+pam_fprintd\.so' "$PAM_SUDO"
}

all_pkgs_ready() {
  local p
  for p in "${REQUIRED_PKGS[@]}"; do
    pkg_installed "$p" || return 1
  done
  # Stock fprintd conflicts with open-fprintd
  if pkg_installed fprintd; then
    return 1
  fi
  return 0
}

configure_pam_sudo() {
  local tmp="${PAM_SUDO}.tmp.$$"
  if [ -f "$PAM_SUDO" ] && grep -q '^@include common-auth' "$PAM_SUDO"; then
    awk -v line="$PAM_LINE" '
      !inserted && /^@include common-auth/ { print line; inserted=1 }
      { print }
    ' "$PAM_SUDO" | sudo tee "$tmp" >/dev/null
  else
    {
      printf '%s\n' "$PAM_LINE"
      [ -f "$PAM_SUDO" ] && cat "$PAM_SUDO" || true
    } | sudo tee "$tmp" >/dev/null
  fi
  sudo chmod 644 "$tmp"
  sudo mv -f "$tmp" "$PAM_SUDO"
}

case "$ACTION" in
  check)
    all_pkgs_ready || exit 1
    services_ready || exit 1
    pam_sudo_ready || exit 1
    exit 0
    ;;
  apply)
    if ! ppa_configured; then
      sudo add-apt-repository -y "ppa:${PPA_SLUG}"
      sudo apt-get update -qq
    fi
    if pkg_installed fprintd; then
      sudo env DEBIAN_FRONTEND=noninteractive apt-get remove -y fprintd
    fi
    if ! all_pkgs_ready; then
      sudo env DEBIAN_FRONTEND=noninteractive apt-get install -y "${REQUIRED_PKGS[@]}"
    fi
    if ! services_ready; then
      sudo systemctl enable --now python3-validity.service open-fprintd.service
      for hook in open-fprintd-resume.service open-fprintd-suspend.service; do
        if systemctl list-unit-files "$hook" >/dev/null 2>&1; then
          sudo systemctl enable "$hook" >/dev/null 2>&1 || true
        fi
      done
    fi
    if ! pam_sudo_ready; then
      configure_pam_sudo
    fi
    exit 0
    ;;
  *)
    echo "Usage: $0 {check|apply}" >&2
    exit 3
    ;;
esac
