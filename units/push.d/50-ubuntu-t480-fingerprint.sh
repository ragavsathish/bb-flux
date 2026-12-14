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
PPA_SLUG="${BB_FLUX_FPRINTD_PPA:-ubuntuhandbook1/open-fprintd}"
PPA_FALLBACK_SUITE="${BB_FLUX_PPA_FALLBACK_SUITE:-noble}"
REQUIRED_PKGS=(open-fprintd fprintd-clients python3-validity libpam-fprintd)
SLEEP_HOOKS=(open-fprintd-suspend.service open-fprintd-resume.service)

pkg_installed() {
  local st
  st="$(dpkg-query -W -f='${Status}\n' "$1" 2>/dev/null || true)"
  [ "$st" = "install ok installed" ]
}

ppa_configured() {
  local owner="${PPA_SLUG%%/*}" repo="${PPA_SLUG#*/}"
  [ -d "$APT_SOURCES_DIR" ] && grep -rq "${owner}.*${repo}" "$APT_SOURCES_DIR" 2>/dev/null
}

fallback_ppa_suite() {
  local target_suite="$1" owner="${PPA_SLUG%%/*}" repo="${PPA_SLUG#*/}" f tmp
  [ -d "$APT_SOURCES_DIR" ] || return 0
  for f in "$APT_SOURCES_DIR"/*; do
    [ -f "$f" ] || continue
    grep -q "${owner}.*${repo}" "$f" 2>/dev/null || continue
    tmp="${f}.tmp.$$"
    case "$f" in
      *.sources)
        sed -E "s|^Suites:[[:space:]]*.*$|Suites: ${target_suite}|" "$f" | sudo tee "$tmp" >/dev/null
        ;;
      *.list)
        sed -E "s|(${owner}/${repo}/ubuntu[[:space:]]+)[^[:space:]]+|\1${target_suite}|" "$f" | sudo tee "$tmp" >/dev/null
        ;;
      *)
        continue
        ;;
    esac
    sudo chmod 644 "$tmp"
    sudo mv -f "$tmp" "$f"
  done
}

unit_file_exists() {
  systemctl list-unit-files "$1" 2>/dev/null | grep -Fq "$1"
}

services_ready() {
  systemctl is-enabled python3-validity.service >/dev/null 2>&1 \
    && systemctl is-active python3-validity.service >/dev/null 2>&1 \
    && systemctl is-enabled open-fprintd.service >/dev/null 2>&1 \
    && systemctl is-active open-fprintd.service >/dev/null 2>&1 || return 1
  local hook
  for hook in "${SLEEP_HOOKS[@]}"; do
    if unit_file_exists "$hook"; then
      systemctl is-enabled "$hook" >/dev/null 2>&1 || return 1
    fi
  done
  return 0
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
      # Use --no-update so we can explicitly fall back to suite 'noble' if a newer codename (e.g. resolute) lacks PPA packages
      sudo add-apt-repository -y --no-update "ppa:${PPA_SLUG}" 2>/dev/null \
        || sudo add-apt-repository -y "ppa:${PPA_SLUG}" || true
    fi
    if ! all_pkgs_ready; then
      if ! sudo apt-get update -qq; then
        fallback_ppa_suite "$PPA_FALLBACK_SUITE"
        sudo apt-get update -qq
      fi
    fi
    if pkg_installed fprintd; then
      sudo env DEBIAN_FRONTEND=noninteractive apt-get remove -y fprintd
    fi
    if ! all_pkgs_ready; then
      sudo env DEBIAN_FRONTEND=noninteractive apt-get install -y "${REQUIRED_PKGS[@]}"
    fi
    if ! services_ready; then
      sudo systemctl enable --now python3-validity.service open-fprintd.service
      for hook in "${SLEEP_HOOKS[@]}"; do
        if unit_file_exists "$hook"; then
          sudo systemctl enable "$hook"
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
