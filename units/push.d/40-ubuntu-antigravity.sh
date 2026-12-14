#!/usr/bin/env bash
# bb-flux-description: Antigravity in /opt/Antigravity with 4755 chrome-sandbox, icon, and .desktop launcher
# bb-flux-profiles: ubuntu-t480
# bb-flux-host: local
# bb-flux-os: linux
# bb-flux-sudo: true
set -euo pipefail

ACTION="${1:-check}"
OS="${BB_FLUX_OS:-$(uname -s | tr '[:upper:]' '[:lower:]')}"
[ "$OS" = "linux" ] || exit 2

INSTALL_DIR="${BB_FLUX_ANTIGRAVITY_DIR:-/opt/Antigravity}"
SANDBOX="$INSTALL_DIR/chrome-sandbox"
BIN_LINK="${BB_FLUX_ANTIGRAVITY_BIN_LINK:-/usr/local/bin/antigravity}"
ICON_DEST="${BB_FLUX_ANTIGRAVITY_ICON:-/usr/share/icons/hicolor/256x256/apps/antigravity.png}"
DESKTOP_FILE="${BB_FLUX_ANTIGRAVITY_DESKTOP:-/usr/share/applications/antigravity.desktop}"
TARBALL="${BB_FLUX_VAR_ANTIGRAVITY_TARBALL:-${BB_FLUX_ANTIGRAVITY_TARBALL:-}}"
SRC_DIR="${BB_FLUX_VAR_ANTIGRAVITY_SRC:-${BB_FLUX_ANTIGRAVITY_SRC:-}}"
ICON_SRC_OVERRIDE="${BB_FLUX_VAR_ANTIGRAVITY_ICON_SRC:-${BB_FLUX_ANTIGRAVITY_ICON_SRC:-}}"

find_app_bin() {
  if [ -x "$INSTALL_DIR/antigravity" ]; then
    printf '%s' "$INSTALL_DIR/antigravity"
  elif [ -x "$INSTALL_DIR/Antigravity" ]; then
    printf '%s' "$INSTALL_DIR/Antigravity"
  else
    return 1
  fi
}

find_source_icon() {
  if [ -n "$ICON_SRC_OVERRIDE" ] && [ -f "$ICON_SRC_OVERRIDE" ]; then
    printf '%s' "$ICON_SRC_OVERRIDE"
    return 0
  fi
  local cand
  for cand in \
    "$INSTALL_DIR/resources/app/resources/linux/antigravity.png" \
    "$INSTALL_DIR/resources/app/resources/linux/code.png" \
    "$INSTALL_DIR/antigravity.png" \
    "$INSTALL_DIR/icon.png"; do
    if [ -f "$cand" ]; then
      printf '%s' "$cand"
      return 0
    fi
  done
  cand="$(find "$INSTALL_DIR" -maxdepth 4 -type f -name '*.png' 2>/dev/null | sort | head -n 1 || true)"
  if [ -n "$cand" ]; then
    printf '%s' "$cand"
    return 0
  fi
  return 1
}

render_desktop() {
  local app_bin="$1"
  cat <<EOF
[Desktop Entry]
Name=Antigravity
Comment=Google Antigravity Agentic IDE
GenericName=IDE
Exec=${app_bin} %F
Icon=antigravity
Type=Application
StartupNotify=true
StartupWMClass=Antigravity
Categories=Development;IDE;
MimeType=text/plain;inode/directory;
Terminal=false
EOF
}

file_mode() {
  local m
  if m="$(stat -c '%a' "$1" 2>/dev/null)"; then
    printf '%s' "$m"
  elif m="$(stat -f '%Mp%Lp' "$1" 2>/dev/null)"; then
    printf '%s' "${m#0}"
  else
    python3 -c 'import os,stat,sys; print(f"{stat.S_IMODE(os.stat(sys.argv[1]).st_mode):o}")' "$1"
  fi
}

file_owner() {
  stat -c '%u:%g' "$1" 2>/dev/null \
    || stat -f '%u:%g' "$1" 2>/dev/null \
    || python3 -c 'import os,sys; s=os.stat(sys.argv[1]); print(f"{s.st_uid}:{s.st_gid}")' "$1"
}

sandbox_ok() {
  [ -f "$SANDBOX" ] || return 1
  local mode owner
  mode="$(file_mode "$SANDBOX" 2>/dev/null || echo "")"
  [ "$mode" = "4755" ] || return 1
  if [ "${BB_FLUX_SKIP_CHOWN_CHECK:-0}" != "1" ]; then
    owner="$(file_owner "$SANDBOX" 2>/dev/null || echo "")"
    [ "$owner" = "0:0" ] || return 1
  fi
  return 0
}

case "$ACTION" in
  check)
    APP_BIN="$(find_app_bin)" || exit 1
    sandbox_ok || exit 1
    [ -s "$ICON_DEST" ] || exit 1
    [ -L "$BIN_LINK" ] && [ "$(readlink "$BIN_LINK")" = "$APP_BIN" ] || exit 1
    [ -f "$DESKTOP_FILE" ] || exit 1
    EXPECTED_DESKTOP="$(render_desktop "$APP_BIN")"
    [ "$(cat "$DESKTOP_FILE")" = "$EXPECTED_DESKTOP" ] || exit 1
    exit 0
    ;;
  apply)
    if ! APP_BIN="$(find_app_bin)"; then
      if [ -n "$TARBALL" ] && [ -f "$TARBALL" ]; then
        sudo install -d -m 755 "$INSTALL_DIR"
        sudo tar -xf "$TARBALL" -C "$INSTALL_DIR" --strip-components=1
      elif [ -n "$SRC_DIR" ] && [ -d "$SRC_DIR" ]; then
        sudo install -d -m 755 "$INSTALL_DIR"
        sudo cp -a "$SRC_DIR/." "$INSTALL_DIR/"
      else
        echo "Antigravity not found in $INSTALL_DIR (extract tarball there or set :antigravity-tarball in vars.edn)" >&2
        exit 1
      fi
      APP_BIN="$(find_app_bin)" || { echo "Antigravity executable missing under $INSTALL_DIR" >&2; exit 1; }
    fi

    if [ ! -f "$SANDBOX" ]; then
      echo "chrome-sandbox missing at $SANDBOX" >&2
      exit 1
    fi
    sudo chown root:root "$SANDBOX"
    sudo chmod 4755 "$SANDBOX"

    SRC_ICON="$(find_source_icon)" || { echo "Antigravity icon (.png) not found under $INSTALL_DIR" >&2; exit 1; }
    sudo install -d -m 755 "$(dirname "$ICON_DEST")"
    sudo install -m 644 "$SRC_ICON" "$ICON_DEST"

    sudo install -d -m 755 "$(dirname "$BIN_LINK")"
    sudo ln -sfn "$APP_BIN" "$BIN_LINK"

    sudo install -d -m 755 "$(dirname "$DESKTOP_FILE")"
    TMP_DESKTOP="${DESKTOP_FILE}.tmp.$$"
    render_desktop "$APP_BIN" | sudo tee "$TMP_DESKTOP" >/dev/null
    sudo chmod 644 "$TMP_DESKTOP"
    sudo mv -f "$TMP_DESKTOP" "$DESKTOP_FILE"

    if command -v update-desktop-database >/dev/null 2>&1; then
      sudo update-desktop-database "$(dirname "$DESKTOP_FILE")" >/dev/null 2>&1 || true
    fi
    if command -v gtk-update-icon-cache >/dev/null 2>&1; then
      sudo gtk-update-icon-cache -f -t /usr/share/icons/hicolor >/dev/null 2>&1 || true
    fi
    exit 0
    ;;
  *)
    echo "Usage: $0 {check|apply}" >&2
    exit 3
    ;;
esac
