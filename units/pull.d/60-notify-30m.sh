#!/usr/bin/env bash
# bb-flux-description: 30-minute macOS Notification Center LaunchAgent (com.bb-flux.notify-30m)
# bb-flux-profiles: workstation
# bb-flux-vars: notify-title notify-message
set -euo pipefail

ACTION="${1:-check}"
LABEL="com.bb-flux.notify-30m"
PLIST_DIR="$HOME/Library/LaunchAgents"
PLIST="$PLIST_DIR/$LABEL.plist"
TITLE="${BB_FLUX_VAR_NOTIFY_TITLE:-Check-in}"
MESSAGE="${BB_FLUX_VAR_NOTIFY_MESSAGE:-30 min check-in}"
INTERVAL="${BB_FLUX_NOTIFY_INTERVAL:-1800}"

command -v launchctl >/dev/null 2>&1 || exit 2

xml_escape() {
  local s="$1"
  s="${s//&/&amp;}"
  s="${s//</&lt;}"
  s="${s//>/&gt;}"
  s="${s//\"/&quot;}"
  s="${s//\'/&apos;}"
  printf '%s' "$s"
}

render_plist() {
  local script_arg esc_label esc_arg
  script_arg="display notification \"${MESSAGE}\" with title \"${TITLE}\""
  esc_label="$(xml_escape "$LABEL")"
  esc_arg="$(xml_escape "$script_arg")"
  cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>${esc_label}</string>
  <key>ProgramArguments</key>
  <array>
    <string>/usr/bin/osascript</string>
    <string>-e</string>
    <string>${esc_arg}</string>
  </array>
  <key>StartInterval</key><integer>${INTERVAL}</integer>
  <key>RunAtLoad</key><false/>
</dict>
</plist>
EOF
}

USER_UID="$(id -u)"
DOMAIN="gui/$USER_UID"

case "$ACTION" in
  check)
    [ -f "$PLIST" ] || exit 1
    EXPECTED="$(render_plist)"
    CURRENT="$(cat "$PLIST")"
    [ "$CURRENT" = "$EXPECTED" ] || exit 1
    launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1 && exit 0 || exit 1
    ;;
  apply)
    mkdir -p "$PLIST_DIR"
    EXPECTED="$(render_plist)"
    CHANGED=0
    if [ ! -f "$PLIST" ] || [ "$(cat "$PLIST")" != "$EXPECTED" ]; then
      TMP="${PLIST}.tmp.$$"
      printf '%s\n' "$EXPECTED" > "$TMP"
      mv -f "$TMP" "$PLIST"
      CHANGED=1
    fi
    LOADED=0
    if launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1; then
      LOADED=1
    fi
    if [ "$CHANGED" -eq 1 ] || [ "$LOADED" -eq 0 ]; then
      if [ "$LOADED" -eq 1 ]; then
        launchctl bootout "$DOMAIN/$LABEL" >/dev/null 2>&1 || true
      fi
      launchctl bootstrap "$DOMAIN" "$PLIST"
    fi
    exit 0
    ;;
  prune)
    PRUNED=0
    if launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1; then
      launchctl bootout "$DOMAIN/$LABEL" >/dev/null 2>&1 || true
      PRUNED=1
    fi
    if [ -f "$PLIST" ]; then
      rm -f "$PLIST"
      PRUNED=1
    fi
    [ "$PRUNED" -eq 1 ] && exit 0 || exit 2
    ;;
  *)
    echo "Usage: $0 {check|apply|prune}" >&2
    exit 3
    ;;
esac
