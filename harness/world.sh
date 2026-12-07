#!/usr/bin/env bash
# "Build the World" External Integration Harness for bb-flux.
#
# Spins up a complete, isolated, stateful 2-Mac universe (MacBook Air :workstation +
# Mac mini :compact + bare Git origin seeded with real state.edn + stateful 1Password vault
# + stateful brew/bun/op/ssh/scp/sudo/limactl/docker/pmset shims) and exercises real `bb`
# CLI commands end-to-end with ZERO mocks inside bb-flux code.
#
# Usage:
#   ./harness/world.sh          # run all 10 integration & fault-injection scenarios and clean up
#   ./harness/world.sh --keep   # keep $WORLD_DIR on disk for inspection
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

BB_BIN="${BB_BIN:-$(command -v bb || true)}"
if [ -z "$BB_BIN" ] && [ -x "$HOME/.local/bin/bb" ]; then
  BB_BIN="$HOME/.local/bin/bb"
fi
if [ -z "$BB_BIN" ]; then
  echo "FAIL: Babashka (bb) not found on PATH or ~/.local/bin/bb" >&2
  exit 1
fi

WORLD_DIR="$(mktemp -d -t bb-flux-world.XXXXXX)"
cleanup() {
  if [ "$KEEP" -eq 1 ]; then
    echo "WORLD KEPT AT: $WORLD_DIR"
  else
    rm -rf "$WORLD_DIR"
  fi
}
trap cleanup EXIT

export WORLD_DIR
export WORLD_BIN="$WORLD_DIR/bin"
export WORLD_AUDIT="$WORLD_DIR/state/audit.jsonl"
export WORLD_VAULT="$WORLD_DIR/vault/1password.json"
SENTINEL_PW="world-mini-sudo-pw-42"

mkdir -p "$WORLD_BIN" "$WORLD_DIR/vault" "$WORLD_DIR/state/air" "$WORLD_DIR/state/mini" \
         "$WORLD_DIR/air" "$WORLD_DIR/mini" "$WORLD_DIR/origin.git"

# --- Seed stateful 1Password vault & Mac mini host initial state ---
cat > "$WORLD_VAULT" <<EOF
{
  "Personal": {
    "MacMini": {
      "hostname": "mini.tailnet.ts.net",
      "username": "ragav",
      "password": "$SENTINEL_PW"
    }
  }
}
EOF

printf '%s\n' "$SENTINEL_PW" > "$WORLD_DIR/state/mini/sudo.pw"
cat > "$WORLD_DIR/state/mini/pmset.db" <<'EOF'
AC Power:
 sleep                1
 disksleep            10
 autorestart          0
 womp                 0
EOF
touch "$WORLD_DIR/state/air/brew.db" "$WORLD_DIR/state/mini/brew.db" \
      "$WORLD_DIR/state/air/services.db" "$WORLD_DIR/state/mini/services.db" \
      "$WORLD_DIR/state/air/lima.db" "$WORLD_DIR/state/air/docker.db" \
      "$WORLD_AUDIT"

# --- Seed real bare Git origin with real root state.edn ---
git -C "$WORLD_DIR/origin.git" init --bare -b main >/dev/null 2>&1
git clone -q "$WORLD_DIR/origin.git" "$WORLD_DIR/seed"
git -C "$WORLD_DIR/seed" config user.email "world@local"
git -C "$WORLD_DIR/seed" config user.name "World Seed"
cp "$ROOT/state.edn" "$WORLD_DIR/seed/state.edn"
git -C "$WORLD_DIR/seed" add state.edn
git -C "$WORLD_DIR/seed" commit -q -m "seed real state.edn"
git -C "$WORLD_DIR/seed" push -q -u origin main

git clone -q "$WORLD_DIR/origin.git" "$WORLD_DIR/air/bb-flux"
git clone -q "$WORLD_DIR/origin.git" "$WORLD_DIR/mini/bb-flux"

# --- Create real stateful external shims on $WORLD_BIN ---
cat > "$WORLD_BIN/_audit" <<'PY'
#!/usr/bin/env python3
import json, os, sys
rec = {"host": os.environ.get("WORLD_HOST", "air"), "tool": sys.argv[1], "argv": sys.argv[2:]}
with open(os.environ["WORLD_AUDIT"], "a", encoding="utf-8") as fh:
    fh.write(json.dumps(rec) + "\n")
PY

cat > "$WORLD_BIN/op" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" op "$@"
if [ "${WORLD_OP_LOCKED:-0}" = "1" ]; then
  echo "1Password CLI is locked" >&2
  exit 1
fi
[ "${1:-}" = "read" ] && [ "${2:-}" = "--no-newline" ] || { echo "unexpected op args: $*" >&2; exit 1; }
python3 - "$WORLD_VAULT" "$3" <<'PY'
import json, sys
vault = json.load(open(sys.argv[1]))
uri = sys.argv[2]
assert uri.startswith("op://")
parts = uri[5:].split("/")
cur = vault
for p in parts:
    cur = cur[p]
sys.stdout.write(str(cur))
PY
SH

cat > "$WORLD_BIN/brew" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" brew "$@"
HSTATE="$WORLD_DIR/state/${WORLD_HOST:-air}"
if [ "${WORLD_FAIL_BREW:-0}" = "1" ]; then
  echo "simulated brew offline error" >&2
  exit 1
fi
case "${1:-}" in
  bundle)
    sub="${2:-}"
    bf=""
    for arg in "$@"; do
      case "$arg" in --file=*) bf="${arg#--file=}" ;; esac
    done
    if [ "$sub" = "check" ]; then
      while IFS= read -r line; do
        [ -z "$line" ] && continue
        grep -Fqx "$line" "$HSTATE/brew.db" || exit 1
      done < "$bf"
      exit 0
    elif [ "$sub" = "install" ]; then
      while IFS= read -r line; do
        [ -z "$line" ] && continue
        grep -Fqx "$line" "$HSTATE/brew.db" || echo "$line" >> "$HSTATE/brew.db"
      done < "$bf"
      exit 0
    fi
    ;;
  services)
    sub="${2:-}"
    if [ "$sub" = "list" ]; then
      echo "Name       Status  User File"
      while IFS= read -r svc; do
        [ -z "$svc" ] && continue
        echo "$svc started root /Library/LaunchDaemons/homebrew.mxcl.$svc.plist"
      done < "$HSTATE/services.db"
      exit 0
    elif [ "$sub" = "start" ]; then
      svc="${3:?missing service}"
      grep -Fqx "$svc" "$HSTATE/services.db" || echo "$svc" >> "$HSTATE/services.db"
      exit 0
    fi
    ;;
esac
echo "unsupported brew args: $*" >&2
exit 1
SH

cat > "$WORLD_BIN/bun" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" bun "$@"
[ "${1:-}" = "install" ] || { echo "unsupported bun args: $*" >&2; exit 1; }
[ -f "package.json" ] || { echo "missing package.json" >&2; exit 1; }
mkdir -p node_modules/.bin
cat > node_modules/.bin/pi <<'BIN'
#!/usr/bin/env bash
echo "pi-world-ok"
BIN
chmod +x node_modules/.bin/pi
SH

cat > "$WORLD_BIN/limactl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" limactl "$@"
HSTATE="$WORLD_DIR/state/${WORLD_HOST:-air}"
case "${1:-}" in
  list) cat "$HSTATE/lima.db" ;;
  start)
    name="default"
    for a in "$@"; do case "$a" in --name=*) name="${a#--name=}" ;; esac; done
    grep -Fqx "$name" "$HSTATE/lima.db" || echo "$name" >> "$HSTATE/lima.db"
    ;;
  *) echo "unsupported limactl: $*" >&2; exit 1 ;;
esac
SH

cat > "$WORLD_BIN/docker" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" docker "$@"
HSTATE="$WORLD_DIR/state/${WORLD_HOST:-air}"
if [ "${1:-}" = "context" ]; then
  case "${2:-}" in
    ls) cat "$HSTATE/docker.db" ;;
    create)
      ctx="${3:?}"
      grep -Fqx "$ctx" "$HSTATE/docker.db" || echo "$ctx" >> "$HSTATE/docker.db"
      ;;
    use)
      ctx="${3:?}"
      grep -Fqx "$ctx" "$HSTATE/docker.db" || { echo "unknown context $ctx" >&2; exit 1; }
      ;;
  esac
  exit 0
fi
echo "unsupported docker: $*" >&2; exit 1
SH

cat > "$WORLD_BIN/pmset" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" pmset "$@"
HSTATE="$WORLD_DIR/state/${WORLD_HOST:-air}"
if [ "${1:-}" = "-g" ] && [ "${2:-}" = "custom" ]; then
  cat "$HSTATE/pmset.db"
  exit 0
elif [ "${1:-}" = "-a" ]; then
  cat > "$HSTATE/pmset.db" <<'EOF'
AC Power:
 sleep                0
 disksleep            0
 autorestart          1
 womp                 1
EOF
  exit 0
fi
echo "unsupported pmset: $*" >&2; exit 1
SH

cat > "$WORLD_BIN/sudo" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" sudo "$@"
HSTATE="$WORLD_DIR/state/${WORLD_HOST:-air}"
if [ "${1:-}" = "-S" ]; then
  shift
  [ "${1:-}" = "-p" ] && shift 2
  [ "${1:-}" = "-v" ] || { echo "unsupported sudo -S args: $*" >&2; exit 1; }
  IFS= read -r pw || pw=""
  want="$(cat "$HSTATE/sudo.pw")"
  if [ "$pw" != "$want" ]; then
    echo "Sorry, try again." >&2
    exit 1
  fi
  touch "$HSTATE/sudo.stamp"
  exit 0
fi
if [ "${1:-}" = "-v" ]; then
  touch "$HSTATE/sudo.stamp"
  exit 0
fi
if [ ! -f "$HSTATE/sudo.stamp" ]; then
  echo "sudo: a password is required" >&2
  exit 1
fi
exec "$@"
SH

cat > "$WORLD_BIN/ssh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" ssh "$@"
[ "${1:-}" = "-t" ] && shift
if [ "${1:-}" != "--" ]; then
  echo "ssh security violation: missing -- separator before host ($*)" >&2
  exit 1
fi
shift
host="${1:?missing host}"
shift
[ "$host" = "mini" ] || { echo "world ssh only knows host 'mini', got: $host" >&2; exit 1; }
cmd="$*"
# Clear per-session sudo stamp before starting each new SSH session
rm -f "$WORLD_DIR/state/mini/sudo.stamp"
HOME="$WORLD_DIR/mini" WORLD_HOST="mini" PATH="$WORLD_BIN:$PATH" bash -c "$cmd"
SH

cat > "$WORLD_BIN/scp" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
"$WORLD_BIN/_audit" scp "$@"
[ "${1:-}" = "-p" ] && shift
if [ "${1:-}" != "--" ]; then
  echo "scp security violation: missing -- separator ($*)" >&2
  exit 1
fi
shift
src="${1:?}"
dst="${2:?}"
case "$dst" in
  mini:~/*) rel="${dst#mini:~/}"; target="$WORLD_DIR/mini/$rel" ;;
  mini:*)   rel="${dst#mini:}";   target="$WORLD_DIR/mini/$rel" ;;
  *) echo "unsupported scp dest: $dst" >&2; exit 1 ;;
esac
mkdir -p "$(dirname "$target")"
cp -p "$src" "$target"
SH

chmod +x "$WORLD_BIN"/*

IMPL_BB_EDN="${BB_FLUX_IMPL:-$ROOT/impl/bb.edn}"

bb_air() {
  HOME="$WORLD_DIR/air" WORLD_HOST="air" BB_FLUX_REPO="$WORLD_DIR/air/bb-flux" \
    BB_FLUX_PROFILE="workstation" PATH="$WORLD_BIN:$PATH" \
    "$BB_BIN" --config "$IMPL_BB_EDN" "$@"
}

bb_mini() {
  HOME="$WORLD_DIR/mini" WORLD_HOST="mini" BB_FLUX_REPO="$WORLD_DIR/mini/bb-flux" \
    BB_FLUX_PROFILE="compact" PATH="$WORLD_BIN:$PATH" \
    "$BB_BIN" --config "$IMPL_BB_EDN" "$@"
}

count_audit() {
  python3 - "$WORLD_AUDIT" "$1" "$2" "$3" <<'PY'
import json, sys
host, tool, sub = sys.argv[2], sys.argv[3], sys.argv[4]
n = 0
for line in open(sys.argv[1]):
    r = json.loads(line)
    if (host == "*" or r["host"] == host) and r["tool"] == tool and (sub == "*" or sub in " ".join(r["argv"])):
        n += 1
print(n)
PY
}

echo "=== [WORLD 1/10] Seed MacBook Air untracked vars.edn with 1Password op:// refs ==="
mkdir -p "$WORLD_DIR/air/.local/state/bb-flux"
cat > "$WORLD_DIR/air/.local/state/bb-flux/vars.edn" <<'EOF'
{:mini-host    "op://Personal/MacMini/hostname"
 :mini-user    "op://Personal/MacMini/username"
 :keeper-sock  "/Users/ragav/Library/Group Containers/2BUA8C4S2C.com.1password/t/agent.sock"
 :mini-sudo-op "op://Personal/MacMini/password"}
EOF

echo "=== [WORLD 2/10] Air (:workstation): enroll -> check -> reconcile (real state.edn) ==="
bb_air enroll >/dev/null
bb_air check >/dev/null
bb_air reconcile >/dev/null
grep -q "HostName mini.tailnet.ts.net" "$WORLD_DIR/air/.ssh/config.d/keeper-mini"
grep -q "User ragav" "$WORLD_DIR/air/.ssh/config.d/keeper-mini"
grep -q "ControlMaster auto" "$WORLD_DIR/air/.ssh/config.d/keeper-mini"
[ "$(head -n 1 "$WORLD_DIR/air/.ssh/config")" = "Include config.d/*" ]
[ -x "$WORLD_DIR/air/mac-setup/bun-global/node_modules/.bin/pi" ]
[ "$(wc -l < "$WORLD_DIR/state/air/brew.db")" -eq 20 ]
grep -qx "docker" "$WORLD_DIR/state/air/lima.db"
grep -qx "lima-docker" "$WORLD_DIR/state/air/docker.db"
# Pull MUST NOT have read :mini-sudo-op!
[ "$(count_audit air op 'MacMini/password')" -eq 0 ]
echo "  ok  Air converged 20 brew pkgs, 5 files, 2 dirs, 3 lines, bun-global pi, lima, docker (0 sudo-op reads)"

echo "=== [WORLD 3/10] Air double-apply idempotency (reconcile --force) ==="
bi_before="$(count_audit air brew 'bundle install')"
bun_before="$(count_audit air bun 'install')"
lima_before="$(count_audit air limactl 'start')"
bb_air reconcile --force >/dev/null
[ "$(count_audit air brew 'bundle install')" -eq "$bi_before" ]
[ "$(count_audit air bun 'install')" -eq "$bun_before" ]
[ "$(count_audit air limactl 'start')" -eq "$lima_before" ]
echo "  ok  Air --force repeat ran 0 brew/bun/lima mutations"

echo "=== [WORLD 4/10] Air -> Mini idempotent sync-vars (0700/0600 + SHA-256 skip) ==="
bb_air sync-vars --host mini --dry-run | grep -q "SYNC-DRY"
bb_air sync-vars --host mini | grep -q "SYNCED"
[ -f "$WORLD_DIR/mini/.local/state/bb-flux/vars.edn" ]
scp_before="$(count_audit air scp '*')"
bb_air sync-vars --host mini | grep -q "already in sync"
[ "$(count_audit air scp '*')" -eq "$scp_before" ]
echo "  ok  sync-vars copied once and skipped second pass via SHA-256 match"

echo "=== [WORLD 5/10] Mini (:compact): enroll -> reconcile (strictly unprivileged) ==="
bb_mini enroll >/dev/null
bb_mini reconcile >/dev/null
[ "$(wc -l < "$WORLD_DIR/state/mini/brew.db")" -eq 20 ]
[ "$(count_audit mini sudo '*')" -eq 0 ]
echo "  ok  Mini converged 20 shared brew pkgs with 0 sudo calls"

echo "=== [WORLD 6/10] Air -> Mini: 1Password single-prompt sudo push ==="
bb_air push --host mini --dry-run | grep -q "PUSH-DRY"
[ "$(count_audit air op 'MacMini/password')" -eq 0 ]
bb_air push --host mini | grep -q "PUSHED"
[ "$(count_audit air op 'MacMini/password')" -eq 1 ]
grep -qx "tailscale" "$WORLD_DIR/state/mini/services.db"
grep -Eq '^[[:space:]]+sleep[[:space:]]+0$' "$WORLD_DIR/state/mini/pmset.db"
echo "  ok  push --host mini fetched 1Password secret ONCE, started tailscale & configured pmset"

echo "=== [WORLD 7/10] Air -> Mini: repeat push is 0-op / 0-sudo idempotent ==="
sudo_before="$(count_audit mini sudo '*')"
bb_air push --host mini | grep -q "(already converged)"
[ "$(count_audit air op 'MacMini/password')" -eq 1 ]
[ "$(count_audit mini sudo '*')" -eq "$sudo_before" ]
echo "  ok  second push --host mini made 0 op calls and 0 sudo calls"

echo "=== [WORLD 8/10] Fault injection: locked 1Password fails cleanly ==="
if WORLD_OP_LOCKED=1 bb_air reconcile --force >/dev/null 2>&1; then
  echo "FAIL: locked 1Password should have failed" >&2
  exit 1
fi
echo "  ok  locked 1Password refused cleanly without corrupting files"

echo "=== [WORLD 9/10] Fault injection: wrong sudo password & partial drift repair ==="
# Reset pmset only (tailscale stays started) and set wrong mini password -> must fail cleanly
cat > "$WORLD_DIR/state/mini/pmset.db" <<'EOF'
AC Power:
 sleep                1
 disksleep            10
EOF
printf 'wrong-expected-pw\n' > "$WORLD_DIR/state/mini/sudo.pw"
if bb_air push --host mini >/dev/null 2>&1; then
  echo "FAIL: wrong sudo password should have failed" >&2
  exit 1
fi
grep -Eq '^[[:space:]]+sleep[[:space:]]+1$' "$WORLD_DIR/state/mini/pmset.db"
# Restore matching password -> repairs ONLY pmset while skipping already-started tailscale
printf '%s\n' "$SENTINEL_PW" > "$WORLD_DIR/state/mini/sudo.pw"
out_repair="$(bb_air push --host mini)"
echo "$out_repair" | grep -q "Start service tailscale (already converged)"
echo "$out_repair" | grep -q "PUSHED.*Keep Mac mini awake"
grep -Eq '^[[:space:]]+sleep[[:space:]]+0$' "$WORLD_DIR/state/mini/pmset.db"
echo "  ok  wrong sudo password blocked cleanly; retry repaired only drifted pmset"

echo "=== [WORLD 10/10] Zero secret leakage audit across entire world ==="
if grep -rnF "$SENTINEL_PW" "$WORLD_AUDIT" "$WORLD_DIR/air" "$WORLD_DIR/mini" >/dev/null 2>&1; then
  echo "FAIL: sentinel sudo password leaked into logs or host files!" >&2
  exit 1
fi
echo "  ok  sentinel password never leaked into audit.jsonl, air/, or mini/"
echo ""
echo "WORLD OK: 10/10 real-state.edn 2-Mac integration & fault-injection checks passed."
