#!/usr/bin/env bash
# Slice 04: Build-the-World External Integration Harness (04-world-harness)
# Self-contained, reproducible two-machine simulation universe with:
#   - Real bare Git upstream & real clones (air/bb-flux, mini/bb-flux)
#   - Real unprivileged loopback OpenSSH daemon (sshd), real ssh-agent, real ssh/scp/sftp-server
#   - Real local authenticated HTTP secret-vault service with live lock/unlock & server-side audit
#   - Stateful per-host OS-boundary simulators (brew, bun, sudo, pmset, limactl, docker)
#   - Dual-layer JSONL audit trails & full-universe zero-leak verification
set -euo pipefail

# ---------------------------------------------------------------------------
# 1. CLI Arguments & Environment Overrides
# ---------------------------------------------------------------------------
KEEP=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --keep) KEEP=1; shift ;;
    -h|--help)
      echo "Usage: $0 [--keep]"
      echo "Env overrides: BB_FLUX_IMPL, BB_FLUX_STATE_EDN, BB_BIN"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMPL_BB_EDN="${BB_FLUX_IMPL:-$ROOT/impl/bb.edn}"
STATE_EDN="${BB_FLUX_STATE_EDN:-$ROOT/state.edn}"
if [ -n "${BB_BIN:-}" ]; then
  if [ ! -x "$BB_BIN" ] && command -v "$BB_BIN" >/dev/null 2>&1; then
    BB_BIN="$(command -v "$BB_BIN")"
  fi
elif command -v bb >/dev/null 2>&1; then
  BB_BIN="$(command -v bb)"
elif [ -x "/opt/homebrew/bin/bb" ]; then
  BB_BIN="/opt/homebrew/bin/bb"
elif [ -x "/usr/local/bin/bb" ]; then
  BB_BIN="/usr/local/bin/bb"
elif [ -x "${HOME}/.local/bin/bb" ]; then
  BB_BIN="${HOME}/.local/bin/bb"
else
  echo "ERROR: bb binary not found (set BB_BIN)" >&2
  exit 1
fi

SFTP_SERVER=""
for cand in /usr/lib/openssh/sftp-server /usr/libexec/sftp-server; do
  if [ -x "$cand" ]; then
    SFTP_SERVER="$cand"
    break
  fi
done
if [ -z "$SFTP_SERVER" ]; then
  echo "ERROR: required executable missing: sftp-server (/usr/lib/openssh/sftp-server or /usr/libexec/sftp-server)" >&2
  exit 1
fi

for req in "$BB_BIN" /usr/bin/git /usr/sbin/sshd /usr/bin/ssh /usr/bin/scp \
           /usr/bin/ssh-keygen /usr/bin/ssh-agent /usr/bin/ssh-add \
           "$SFTP_SERVER"; do
  if [ ! -x "$req" ]; then
    echo "ERROR: required executable missing: $req" >&2
    exit 1
  fi
done
for cmd in python3 jq; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "ERROR: required command missing on PATH: $cmd" >&2
    exit 1
  fi
done
[ -f "$IMPL_BB_EDN" ] || { echo "ERROR: BB_FLUX_IMPL not found: $IMPL_BB_EDN" >&2; exit 1; }
[ -f "$STATE_EDN" ]   || { echo "ERROR: BB_FLUX_STATE_EDN not found: $STATE_EDN" >&2; exit 1; }

# Bash 3.2+ & Python-safe single-quoting helper
shq() {
  printf "'%s'" "${1//\'/\'\"\'\"\'}"
}

sha256_files() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$@"
  else
    shasum -a 256 "$@"
  fi
}

# ---------------------------------------------------------------------------
# 2. Ephemeral World Directory & Guaranteed Daemon/Filesystem Teardown
# ---------------------------------------------------------------------------
RAW_WORLD_DIR="$(mktemp -d "${TMPDIR:-/tmp}/bb-flux-world.XXXXXX")"
WORLD_DIR="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$RAW_WORLD_DIR")"
WORLD_BIN="$WORLD_DIR/bin"
WORLD_STATE="$WORLD_DIR/state"
WORLD_LOGS="$WORLD_STATE/logs"
WORLD_AUDIT="$WORLD_STATE/audit.jsonl"
VAULT_LOG="$WORLD_STATE/vault-http.jsonl"
WORLD_USER="$(id -un)"

mkdir -p "$WORLD_BIN" "$WORLD_DIR/air" "$WORLD_DIR/mini" \
         "$WORLD_DIR/sshd" "$WORLD_DIR/vault" \
         "$WORLD_STATE/air" "$WORLD_STATE/mini" "$WORLD_LOGS"
: > "$WORLD_AUDIT"
: > "$VAULT_LOG"

DAEMON_PIDS=()

cleanup() {
  local rc="${1:-$?}"
  set +e
  trap - EXIT INT TERM

  # Terminate all tracked background daemons cleanly
  for pid in "${DAEMON_PIDS[@]:-}"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
    fi
  done
  # Also check pidfiles in case a daemon forked or recorded its own pid
  for pf in "$WORLD_DIR/sshd/sshd.pid" "$WORLD_DIR/vault/vault.pid" "$WORLD_DIR/sshd/agent.pid"; do
    if [ -f "$pf" ]; then
      local fpid
      fpid="$(cat "$pf" 2>/dev/null || true)"
      if [ -n "$fpid" ] && kill -0 "$fpid" 2>/dev/null; then
        kill -TERM "$fpid" 2>/dev/null || true
      fi
    fi
  done

  # Wait briefly, then SIGKILL any stubborn process
  local i
  for i in 1 2 3 4 5 6 7 8 9 10; do
    local any_alive=0
    for pid in "${DAEMON_PIDS[@]:-}"; do
      if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        any_alive=1
      fi
    done
    [ "$any_alive" -eq 0 ] && break
    sleep 0.1
  done
  for pid in "${DAEMON_PIDS[@]:-}"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill -KILL "$pid" 2>/dev/null || true
    fi
    wait "$pid" 2>/dev/null || true
  done

  # Remove ephemeral sockets
  rm -f "$WORLD_DIR/keeper.sock" "$WORLD_DIR/air/.ssh"/cm-* 2>/dev/null || true

  if [ "$KEEP" -eq 1 ]; then
    # Scrub ephemeral secret fixtures while preserving logs, audit trails, configs, and host trees
    rm -f "$WORLD_STATE/mini/sudo.pw" "$WORLD_DIR/vault/token" 2>/dev/null || true
    echo "WORLD KEPT AT: $WORLD_DIR"
  else
    rm -rf "$WORLD_DIR"
  fi
  exit "$rc"
}
trap 'cleanup 130' INT
trap 'cleanup 143' TERM
trap 'cleanup $?' EXIT

# ---------------------------------------------------------------------------
# 3. Helpers & Assertions
# ---------------------------------------------------------------------------
PASS_COUNT=0
log_stage() { printf '\n=== [Stage %s] %s ===\n' "$1" "$2"; }
pass()      { PASS_COUNT=$((PASS_COUNT + 1)); printf '  [PASS] %s\n' "$1"; }
fail()      { printf '  [FAIL] %s\n' "$1" >&2; exit 1; }

assert_eq() {
  local expected="$1" actual="$2" msg="$3"
  if [ "$expected" = "$actual" ]; then
    pass "$msg ($actual)"
  else
    fail "$msg: expected '$expected', got '$actual'"
  fi
}

assert_file_contains() {
  local file="$1" needle="$2" msg="$3"
  if [ -f "$file" ] && grep -qF -- "$needle" "$file"; then
    pass "$msg"
  else
    [ -f "$file" ] && cat "$file" >&2 || true
    fail "$msg: '$needle' not found in $file"
  fi
}

assert_file_matches() {
  local file="$1" pattern="$2" msg="$3"
  if [ -f "$file" ] && grep -qiE -- "$pattern" "$file"; then
    pass "$msg"
  else
    [ -f "$file" ] && cat "$file" >&2 || true
    fail "$msg: pattern '$pattern' not matched in $file"
  fi
}

assert_file_not_exists() {
  local file="$1" msg="$2"
  if [ ! -e "$file" ]; then
    pass "$msg"
  else
    fail "$msg: unexpected path exists: $file"
  fi
}

assert_mode() {
  local path="$1" expected="$2" msg="$3"
  local actual m
  if m="$(stat -c '%a' "$path" 2>/dev/null)"; then
    actual="$m"
  elif m="$(stat -f '%Mp%Lp' "$path" 2>/dev/null)"; then
    actual="${m#0}"
  else
    actual="$(python3 -c 'import os,stat,sys; print(f"{stat.S_IMODE(os.stat(sys.argv[1]).st_mode):o}")' "$path" 2>/dev/null || echo missing)"
  fi
  assert_eq "$expected" "$actual" "$msg"
}

audit_line_count() { wc -l < "$WORLD_AUDIT" | tr -d ' '; }
vault_line_count() { wc -l < "$VAULT_LOG" | tr -d ' '; }

# Count audit entries since a 1-based starting line (exclusive of previous count)
audit_count_since() {
  local since="$1" jq_filter="$2"
  tail -n "+$((since + 1))" "$WORLD_AUDIT" | jq -s "[.[] | select($jq_filter)] | length"
}

vault_count_since() {
  local since="$1" jq_filter="$2"
  tail -n "+$((since + 1))" "$VAULT_LOG" | jq -s "[.[] | select($jq_filter)] | length"
}

# Explicit SUT invocation contract (D4-2 / @item-04-009)
bb_air() {
  HOME="$WORLD_DIR/air" WORLD_HOST="air" \
    BB_FLUX_REPO="$WORLD_DIR/air/bb-flux" \
    BB_FLUX_PROFILE="workstation" \
    BB_FLUX_OS="darwin" \
    PATH="$WORLD_BIN:$PATH" \
    "$BB_BIN" --config "$IMPL_BB_EDN" "$@"
}

bb_mini() {
  HOME="$WORLD_DIR/mini" WORLD_HOST="mini" \
    BB_FLUX_REPO="$WORLD_DIR/mini/bb-flux" \
    BB_FLUX_PROFILE="compact" \
    BB_FLUX_OS="darwin" \
    PATH="$WORLD_BIN:$PATH" \
    "$BB_BIN" --config "$IMPL_BB_EDN" "$@"
}

# Run a command capturing combined stdout+stderr to a stage log file
run_logged() {
  local logfile="$1"; shift
  set +e
  "$@" >"$logfile" 2>&1
  local rc=$?
  set -e
  return "$rc"
}

# ---------------------------------------------------------------------------
# 4. Generate Sentinel Elevation Secret & Ephemeral Vault Token
# ---------------------------------------------------------------------------
SENTINEL_PW="bbflux-sentinel-$(python3 -c 'import secrets; print(secrets.token_hex(12))')"
VAULT_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"

umask 077
printf '%s\n' "$SENTINEL_PW" > "$WORLD_STATE/mini/sudo.pw"
printf '%s'   "$VAULT_TOKEN" > "$WORLD_DIR/vault/token"
umask 022

# Seed initial drifted pmset state on mini & empty/default state DBs
cat > "$WORLD_STATE/mini/pmset.db" <<'EOF'
sleep=10
disksleep=10
autorestart=0
womp=0
EOF
: > "$WORLD_STATE/air/brew.db"
: > "$WORLD_STATE/mini/brew.db"
: > "$WORLD_STATE/air/services.db"
: > "$WORLD_STATE/mini/services.db"
: > "$WORLD_STATE/air/lima.db"
: > "$WORLD_STATE/mini/lima.db"
printf 'default\n' > "$WORLD_STATE/air/docker-contexts.db"
printf 'default\n' > "$WORLD_STATE/air/docker-current.db"
printf 'default\n' > "$WORLD_STATE/mini/docker-contexts.db"
printf 'default\n' > "$WORLD_STATE/mini/docker-current.db"

# ---------------------------------------------------------------------------
# 5. Seed Real Bare Git Upstream & Real Clones (D4-1)
# ---------------------------------------------------------------------------
log_stage "0" "Bootstrap Real Git, OpenSSH, ssh-agent, HTTP Vault & Simulators"

/usr/bin/git init -q --bare -b main "$WORLD_DIR/origin.git"
mkdir -p "$WORLD_DIR/seed-clone"
/usr/bin/git init -q -b main "$WORLD_DIR/seed-clone"
cp "$STATE_EDN" "$WORLD_DIR/seed-clone/state.edn"
UNITS_SRC="$(dirname "$STATE_EDN")/units"
if [ -d "$UNITS_SRC" ]; then
  cp -a "$UNITS_SRC" "$WORLD_DIR/seed-clone/units"
fi
/usr/bin/git -C "$WORLD_DIR/seed-clone" config user.name "World Builder"
/usr/bin/git -C "$WORLD_DIR/seed-clone" config user.email "world@example.invalid"
/usr/bin/git -C "$WORLD_DIR/seed-clone" add -A
/usr/bin/git -C "$WORLD_DIR/seed-clone" commit -q -m "Seed desired-state catalog and drop-in units"
/usr/bin/git -C "$WORLD_DIR/seed-clone" remote add origin "$WORLD_DIR/origin.git"
/usr/bin/git -C "$WORLD_DIR/seed-clone" push -q -u origin main
rm -rf "$WORLD_DIR/seed-clone"

/usr/bin/git clone -q "$WORLD_DIR/origin.git" "$WORLD_DIR/air/bb-flux"
/usr/bin/git clone -q "$WORLD_DIR/origin.git" "$WORLD_DIR/mini/bb-flux"
pass "Real bare origin.git seeded and cloned to air/bb-flux and mini/bb-flux"

# ---------------------------------------------------------------------------
# 6. Install Shared Audit Logger & Stateful Per-Host Simulators in $WORLD_BIN
# ---------------------------------------------------------------------------
cat > "$WORLD_BIN/_audit" <<EOF
#!/usr/bin/env python3
import datetime, fcntl, json, os, sys
audit_path = $(shq "$WORLD_AUDIT")
host = os.environ.get("WORLD_HOST", "")
if not host:
    home = os.environ.get("HOME", "")
    if home.endswith("/air"):
        host = "air"
    elif home.endswith("/mini"):
        host = "mini"
    else:
        host = "unknown"
tool = sys.argv[1]
argv = sys.argv[2:]
rec = {
    "ts": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "host": host,
    "tool": tool,
    "argv": argv,
}
line = json.dumps(rec, separators=(",", ":")) + "\n"
with open(audit_path, "a", encoding="utf-8") as f:
    fcntl.flock(f.fileno(), fcntl.LOCK_EX)
    f.write(line)
    f.flush()
EOF
chmod +x "$WORLD_BIN/_audit"

# --- Real local authenticated HTTP secret-vault server (D4-1 / @item-04-003) ---
cat > "$WORLD_DIR/vault/server.py" <<'PYEOF'
#!/usr/bin/env python3
import datetime, fcntl, json, os, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

TOKEN_PATH = sys.argv[1]
SEED_PATH  = sys.argv[2]
LOG_PATH   = sys.argv[3]
PORT_PATH  = sys.argv[4]

with open(TOKEN_PATH, "r", encoding="utf-8") as f:
    AUTH_TOKEN = f.read().strip()

with open(SEED_PATH, "r", encoding="utf-8") as f:
    SECRETS = json.load(f)

# Immediately unlink seed file so sentinel credential lives only in server RAM
try:
    os.unlink(SEED_PATH)
except OSError:
    pass

STATE_LOCK = threading.Lock()
LOCKED = False

def log_access(method, path, uri, status, outcome):
    rec = {
        "ts": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "method": method,
        "path": path,
        "uri": uri,
        "status": status,
        "outcome": outcome,
    }
    line = json.dumps(rec, separators=(",", ":")) + "\n"
    with open(LOG_PATH, "a", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        f.write(line)
        f.flush()

class VaultHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        # Suppress default stderr noise; structured logging goes to vault-http.jsonl
        pass

    def _authorized(self):
        auth = self.headers.get("Authorization", "")
        return auth == f"Bearer {AUTH_TOKEN}"

    def _send_text(self, code, body):
        data = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        parsed = urlparse(self.path)
        if parsed.path == "/v1/read":
            qs = parse_qs(parsed.query, keep_blank_values=True)
            uri = qs.get("uri", [""])[0]
            if not self._authorized():
                log_access("GET", parsed.path, uri, 401, "unauthorized")
                self._send_text(401, "unauthorized\n")
                return
            with STATE_LOCK:
                is_locked = LOCKED
            if is_locked:
                log_access("GET", parsed.path, uri, 423, "locked")
                self._send_text(423, "vault is locked\n")
                return
            if uri in SECRETS:
                log_access("GET", parsed.path, uri, 200, "ok")
                self._send_text(200, SECRETS[uri])
            else:
                log_access("GET", parsed.path, uri, 404, "not_found")
                self._send_text(404, "secret not found\n")
            return
        if parsed.path == "/health":
            if not self._authorized():
                self._send_text(401, "unauthorized\n")
                return
            self._send_text(200, "ok\n")
            return
        self._send_text(404, "not found\n")

    def do_POST(self):
        global LOCKED
        parsed = urlparse(self.path)
        if not self._authorized():
            log_access("POST", parsed.path, None, 401, "unauthorized")
            self._send_text(401, "unauthorized\n")
            return
        if parsed.path == "/v1/lock":
            with STATE_LOCK:
                LOCKED = True
            log_access("POST", parsed.path, None, 200, "locked")
            self._send_text(200, "locked\n")
            return
        if parsed.path == "/v1/unlock":
            with STATE_LOCK:
                LOCKED = False
            log_access("POST", parsed.path, None, 200, "unlocked")
            self._send_text(200, "unlocked\n")
            return
        self._send_text(404, "not found\n")

server = ThreadingHTTPServer(("127.0.0.1", 0), VaultHandler)
port = server.server_address[1]
tmp_port = PORT_PATH + ".tmp"
with open(tmp_port, "w", encoding="utf-8") as f:
    f.write(str(port) + "\n")
os.replace(tmp_port, PORT_PATH)
server.serve_forever()
PYEOF
chmod +x "$WORLD_DIR/vault/server.py"

umask 077
python3 - "$WORLD_DIR/vault/seed.json" "$WORLD_USER" "$SENTINEL_PW" <<'PYEOF'
import json, sys
seed_path, user, pw = sys.argv[1], sys.argv[2], sys.argv[3]
data = {
    "op://Personal/MacMini/hostname": "127.0.0.1",
    "op://Personal/MacMini/username": user,
    "op://Personal/MacMini/password": pw,
}
with open(seed_path, "w", encoding="utf-8") as f:
    json.dump(data, f)
PYEOF
umask 022

python3 "$WORLD_DIR/vault/server.py" \
  "$WORLD_DIR/vault/token" \
  "$WORLD_DIR/vault/seed.json" \
  "$VAULT_LOG" \
  "$WORLD_DIR/vault/port" \
  >"$WORLD_DIR/vault/vault.err" 2>&1 &
VAULT_PID=$!
DAEMON_PIDS+=("$VAULT_PID")
echo "$VAULT_PID" > "$WORLD_DIR/vault/vault.pid"

for _ in $(seq 1 50); do
  [ -f "$WORLD_DIR/vault/port" ] && break
  sleep 0.05
done
[ -f "$WORLD_DIR/vault/port" ] || fail "HTTP vault server failed to bind"
VAULT_PORT="$(cat "$WORLD_DIR/vault/port")"

# Verify 401 enforcement on unauthenticated request
UNAUTH_CODE="$(python3 - "$VAULT_PORT" <<'PYEOF'
import sys, urllib.request, urllib.error
url = f"http://127.0.0.1:{sys.argv[1]}/v1/read?uri=op://Personal/MacMini/hostname"
try:
    urllib.request.urlopen(url, timeout=2)
    print("200")
except urllib.error.HTTPError as e:
    print(str(e.code))
PYEOF
)"
assert_eq "401" "$UNAUTH_CODE" "HTTP secret-vault rejects unauthenticated request with 401"

# --- $WORLD_BIN/op wrapper (queries live HTTP vault over TCP) ---
cat > "$WORLD_BIN/op" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit op "\$@"
VAULT_PORT=$(shq "$VAULT_PORT")
TOKEN_FILE=$(shq "$WORLD_DIR")/vault/token

if [ "\$#" -lt 3 ] || [ "\$1" != "read" ]; then
  echo "op wrapper: expected 'op read --no-newline <uri>'" >&2
  exit 1
fi
shift
NO_NL=0
URI=""
while [ "\$#" -gt 0 ]; do
  case "\$1" in
    --no-newline|-n) NO_NL=1; shift ;;
    op://*) URI="\$1"; shift ;;
    *) echo "op wrapper: unexpected arg: \$1" >&2; exit 1 ;;
  esac
done
if [ "\$NO_NL" -ne 1 ] || [ -z "\$URI" ]; then
  echo "op wrapper: requires '--no-newline' and 'op://...' URI" >&2
  exit 1
fi

exec python3 - "\$VAULT_PORT" "\$TOKEN_FILE" "\$URI" <<'PYEOF'
import sys, urllib.parse, urllib.request, urllib.error
port, token_file, uri = sys.argv[1], sys.argv[2], sys.argv[3]
with open(token_file, "r", encoding="utf-8") as f:
    token = f.read().strip()
url = f"http://127.0.0.1:{port}/v1/read?uri=" + urllib.parse.quote(uri, safe="")
req = urllib.request.Request(url, headers={"Authorization": f"Bearer {token}"})
try:
    with urllib.request.urlopen(req, timeout=5) as resp:
        data = resp.read()
        sys.stdout.buffer.write(data)
        sys.stdout.buffer.flush()
except urllib.error.HTTPError as e:
    body = e.read().decode("utf-8", errors="replace").strip()
    sys.stderr.write(f"[ERROR] op read failed (HTTP {e.code}): {body}\n")
    sys.exit(1)
except Exception as e:
    sys.stderr.write(f"[ERROR] op read connection error: {e}\n")
    sys.exit(1)
PYEOF
EOF
chmod +x "$WORLD_BIN/op"

# --- Real OpenSSH ssh-agent + unprivileged loopback sshd (D4-1, D4-3) ---
/usr/bin/ssh-keygen -q -t ed25519 -N "" -f "$WORLD_DIR/sshd/ssh_host_ed25519_key"
/usr/bin/ssh-keygen -q -t ed25519 -N "" -f "$WORLD_DIR/sshd/client_id_ed25519"
cp "$WORLD_DIR/sshd/client_id_ed25519.pub" "$WORLD_DIR/sshd/authorized_keys"
chmod 600 "$WORLD_DIR/sshd/authorized_keys" "$WORLD_DIR/sshd/ssh_host_ed25519_key"

/usr/bin/ssh-agent -D -a "$WORLD_DIR/keeper.sock" >"$WORLD_DIR/sshd/agent.log" 2>&1 &
AGENT_PID=$!
DAEMON_PIDS+=("$AGENT_PID")
echo "$AGENT_PID" > "$WORLD_DIR/sshd/agent.pid"

for _ in $(seq 1 50); do
  [ -S "$WORLD_DIR/keeper.sock" ] && break
  sleep 0.05
done
[ -S "$WORLD_DIR/keeper.sock" ] || fail "ssh-agent failed to create keeper.sock"
SSH_AUTH_SOCK="$WORLD_DIR/keeper.sock" /usr/bin/ssh-add "$WORLD_DIR/sshd/client_id_ed25519" >/dev/null 2>&1
rm -f "$WORLD_DIR/sshd/client_id_ed25519"
pass "Real ssh-agent started at keeper.sock with ephemeral Ed25519 key (private key file deleted)"

SSHD_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); p=s.getsockname()[1]; s.close(); print(p)')"

cat > "$WORLD_DIR/sshd/mini-sftp-wrapper" <<EOF
#!/usr/bin/env bash
set -euo pipefail
export HOME=$(shq "$WORLD_DIR")/mini
export WORLD_HOST="mini"
exec $(shq "$SFTP_SERVER") -d $(shq "$WORLD_DIR")/mini
EOF
chmod +x "$WORLD_DIR/sshd/mini-sftp-wrapper"

cat > "$WORLD_DIR/sshd/mini-force-wrapper" <<EOF
#!/usr/bin/env bash
set -euo pipefail
export HOME=$(shq "$WORLD_DIR")/mini
export WORLD_HOST="mini"
export PATH=$(shq "$WORLD_BIN"):\$PATH

ORIG="\${SSH_ORIGINAL_COMMAND:-}"
case "\$ORIG" in
  *mini-sftp-wrapper*|*sftp-server*|internal-sftp)
    exec $(shq "$WORLD_DIR")/sshd/mini-sftp-wrapper
    ;;
esac

# Fresh unique elevation session ID per SSH connection (D4-3)
export WORLD_SUDO_SESSION="ssh-\$\$-\$(date +%s%N)-\$RANDOM"
cd "\$HOME"
if [ -z "\$ORIG" ]; then
  exec /bin/bash -l
fi
exec /bin/bash -c "\$ORIG"
EOF
chmod +x "$WORLD_DIR/sshd/mini-force-wrapper"

cat > "$WORLD_DIR/sshd/sshd_config" <<EOF
ListenAddress 127.0.0.1
Port $SSHD_PORT
HostKey $WORLD_DIR/sshd/ssh_host_ed25519_key
PidFile $WORLD_DIR/sshd/sshd.pid
UsePAM no
StrictModes no
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
AuthorizedKeysFile $WORLD_DIR/sshd/authorized_keys
AllowUsers $WORLD_USER
LogLevel INFO
Subsystem sftp $WORLD_DIR/sshd/mini-sftp-wrapper
ForceCommand $WORLD_DIR/sshd/mini-force-wrapper
EOF

/usr/sbin/sshd -f "$WORLD_DIR/sshd/sshd_config" -D -e >"$WORLD_DIR/sshd/sshd.out" 2>"$WORLD_DIR/sshd/sshd.log" &
SSHD_PID=$!
DAEMON_PIDS+=("$SSHD_PID")

for _ in $(seq 1 50); do
  if python3 -c "import socket,sys; s=socket.create_connection(('127.0.0.1', int(sys.argv[1])), 0.2); s.close()" "$SSHD_PORT" 2>/dev/null; then
    break
  fi
  sleep 0.05
done
python3 -c "import socket,sys; s=socket.create_connection(('127.0.0.1', int(sys.argv[1])), 0.5); s.close()" "$SSHD_PORT" 2>/dev/null \
  || fail "Unprivileged sshd failed to listen on 127.0.0.1:$SSHD_PORT"
pass "Real unprivileged sshd listening on 127.0.0.1:$SSHD_PORT"

# Seed Air's 00-world-transport drop-in (SUT's keeper-mini provides IdentityAgent, HostName, User, ForwardAgent)
mkdir -p "$WORLD_DIR/air/.ssh/config.d"
chmod 700 "$WORLD_DIR/air/.ssh" "$WORLD_DIR/air/.ssh/config.d"
cat > "$WORLD_DIR/air/.ssh/config.d/00-world-transport" <<EOF
Host mini
    Port $SSHD_PORT
    StrictHostKeyChecking no
    UserKnownHostsFile /dev/null
    ControlMaster no
    ControlPersist no
    BatchMode yes
EOF
chmod 600 "$WORLD_DIR/air/.ssh/config.d/00-world-transport"

# --- Thin $WORLD_BIN/ssh wrapper (audits, enforces '--', unsets SSH_AUTH_SOCK) ---
cat > "$WORLD_BIN/ssh" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit ssh "\$@"

# Enforce '--' end-of-options separator before host identifier (@item-04-002 / @item-04-010)
HAS_SEP=0
HAS_F=0
ARGS=("\$@")
i=0
while [ "\$i" -lt "\${#ARGS[@]}" ]; do
  a="\${ARGS[\$i]}"
  if [ "\$a" = "--" ]; then
    HAS_SEP=1
    break
  fi
  case "\$a" in
    -F) HAS_F=1; i=\$((i + 2)); continue ;;
    -F*) HAS_F=1; i=\$((i + 1)); continue ;;
    -B|-b|-c|-D|-E|-e|-I|-i|-J|-L|-l|-m|-O|-o|-P|-p|-Q|-R|-S|-W|-w)
      i=\$((i + 2)); continue ;;
    -*)
      i=\$((i + 1)); continue ;;
    *)
      # Hit positional host argument before '--'
      break ;;
  esac
done

if [ "\$HAS_SEP" -ne 1 ]; then
  echo "ssh wrapper: missing required '--' end-of-options separator before host" >&2
  exit 64
fi

# Prove authentication uses IdentityAgent from SUT-generated keeper-mini, not ambient SSH_AUTH_SOCK
unset SSH_AUTH_SOCK
if [ "\$HAS_F" -eq 0 ] && [ -f "\$HOME/.ssh/config" ]; then
  exec /usr/bin/ssh -F "\$HOME/.ssh/config" "\$@"
fi
exec /usr/bin/ssh "\$@"
EOF
chmod +x "$WORLD_BIN/ssh"

# --- Thin $WORLD_BIN/scp wrapper (audits, enforces '--', unsets SSH_AUTH_SOCK) ---
cat > "$WORLD_BIN/scp" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit scp "\$@"

HAS_SEP=0
HAS_F=0
ARGS=("\$@")
i=0
while [ "\$i" -lt "\${#ARGS[@]}" ]; do
  a="\${ARGS[\$i]}"
  if [ "\$a" = "--" ]; then
    HAS_SEP=1
    break
  fi
  case "\$a" in
    -F) HAS_F=1; i=\$((i + 2)); continue ;;
    -F*) HAS_F=1; i=\$((i + 1)); continue ;;
    -c|-D|-i|-J|-l|-o|-P|-S|-X)
      i=\$((i + 2)); continue ;;
    -*)
      i=\$((i + 1)); continue ;;
    *)
      break ;;
  esac
done

if [ "\$HAS_SEP" -ne 1 ]; then
  echo "scp wrapper: missing required '--' end-of-options separator before host/paths" >&2
  exit 64
fi

unset SSH_AUTH_SOCK
if [ "\$HAS_F" -eq 0 ] && [ -f "\$HOME/.ssh/config" ]; then
  exec /usr/bin/scp -F "\$HOME/.ssh/config" "\$@"
fi
exec /usr/bin/scp "\$@"
EOF
chmod +x "$WORLD_BIN/scp"

# --- $WORLD_BIN/brew stateful per-host simulator (strict Brewfile parser) ---
cat > "$WORLD_BIN/brew" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit brew "\$@"
STATE_ROOT=$(shq "$WORLD_STATE")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi

exec python3 - "\$STATE_ROOT" "\$HOST" "\$@" <<'PYEOF'
import os, re, sys

state_root, host = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
host_dir = os.path.join(state_root, host)
os.makedirs(host_dir, exist_ok=True)
brew_db = os.path.join(host_dir, "brew.db")
svc_db  = os.path.join(host_dir, "services.db")

LINE_RE = re.compile(r'^(tap|brew|cask)\s+"([A-Za-z0-9_./@-]+)"(\s*,\s*.*)?$')

def load_set(path):
    if not os.path.exists(path):
        return set()
    with open(path, "r", encoding="utf-8") as f:
        return {ln.strip() for ln in f if ln.strip()}

def save_set(path, items):
    with open(path, "w", encoding="utf-8") as f:
        for item in sorted(items):
            f.write(item + "\n")

def parse_brewfile(path):
    if not os.path.isfile(path):
        sys.stderr.write(f"brew bundle: Brewfile not found: {path}\n")
        sys.exit(1)
    entries = []
    with open(path, "r", encoding="utf-8") as f:
        for lineno, raw in enumerate(f, 1):
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            m = LINE_RE.match(line)
            if not m:
                sys.stderr.write(f"brew bundle: syntax error in {path}:{lineno}: {line}\n")
                sys.exit(1)
            entries.append(f"{m.group(1)}:{m.group(2)}")
    return entries

if not args:
    sys.stderr.write("brew: missing subcommand\n")
    sys.exit(1)

if args[0] == "--version":
    print("Homebrew 4.4.0 (world-sim)")
    sys.exit(0)

if args[0] == "bundle":
    if len(args) < 2:
        sys.stderr.write("brew bundle: missing action\n")
        sys.exit(1)
    action = args[1]
    bf_path = "Brewfile"
    i = 2
    while i < len(args):
        a = args[i]
        if a.startswith("--file="):
            bf_path = a.split("=", 1)[1]
            i += 1
        elif a == "--file" and i + 1 < len(args):
            bf_path = args[i + 1]
            i += 2
        elif a in ("--no-upgrade", "--no-lock", "-q", "--quiet", "--verbose", "-v"):
            i += 1
        else:
            sys.stderr.write(f"brew bundle: unknown option: {a}\n")
            sys.exit(1)
    entries = parse_brewfile(bf_path)
    installed = load_set(brew_db)
    if action == "check":
        missing = [e for e in entries if e not in installed]
        if missing:
            print(f"The Brewfile's dependencies are not satisfied ({len(missing)} missing).")
            sys.exit(1)
        print("The Brewfile's dependencies are satisfied.")
        sys.exit(0)
    elif action == "install":
        installed.update(entries)
        save_set(brew_db, installed)
        print(f"Homebrew Bundle complete! {len(entries)} Brewfile dependencies now installed.")
        sys.exit(0)
    else:
        sys.stderr.write(f"brew bundle: unsupported action: {action}\n")
        sys.exit(1)

if args[0] == "services":
    if len(args) < 2:
        sys.stderr.write("brew services: missing action\n")
        sys.exit(1)
    action = args[1]
    started = load_set(svc_db)
    if action == "list":
        print("Name      Status  User File")
        known = sorted(started | {"tailscale"})
        for svc in known:
            if svc in started:
                print(f"{svc:<9} started root /Library/LaunchDaemons/homebrew.mxcl.{svc}.plist")
            else:
                print(f"{svc:<9} none")
        sys.exit(0)
    elif action in ("start", "restart"):
        if len(args) < 3:
            sys.stderr.write("brew services start: missing service name\n")
            sys.exit(1)
        svc = args[2]
        started.add(svc)
        save_set(svc_db, started)
        print(f"==> Successfully started '{svc}'")
        sys.exit(0)
    elif action == "stop":
        if len(args) < 3:
            sys.stderr.write("brew services stop: missing service name\n")
            sys.exit(1)
        svc = args[2]
        started.discard(svc)
        save_set(svc_db, started)
        print(f"==> Successfully stopped '{svc}'")
        sys.exit(0)
    else:
        sys.stderr.write(f"brew services: unsupported action: {action}\n")
        sys.exit(1)

sys.stderr.write(f"brew: unsupported command: {' '.join(args)}\n")
sys.exit(1)
PYEOF
EOF
chmod +x "$WORLD_BIN/brew"

# --- $WORLD_BIN/bun stateful per-host simulator (validates package.json via json.tool) ---
cat > "$WORLD_BIN/bun" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit bun "\$@"

if [ "\${1:-}" = "--version" ]; then
  echo "1.2.0"
  exit 0
fi

if [ "\${1:-}" != "install" ]; then
  echo "bun simulator: unsupported subcommand: \${1:-}" >&2
  exit 1
fi
shift

TARGET_DIR="\$PWD"
while [ "\$#" -gt 0 ]; do
  case "\$1" in
    --cwd=*) TARGET_DIR="\${1#--cwd=}"; shift ;;
    --cwd)   TARGET_DIR="\$2"; shift 2 ;;
    --frozen-lockfile|--no-progress|--silent|-s) shift ;;
    *) shift ;;
  esac
done

PKG_JSON="\$TARGET_DIR/package.json"
if [ ! -f "\$PKG_JSON" ]; then
  echo "bun install: package.json not found in \$TARGET_DIR" >&2
  exit 1
fi
if ! python3 -m json.tool "\$PKG_JSON" >/dev/null 2>&1; then
  echo "bun install: invalid JSON in \$PKG_JSON" >&2
  exit 1
fi

SHA="\$((sha256sum "\$PKG_JSON" 2>/dev/null || shasum -a 256 "\$PKG_JSON") | awk '{print \$1}')"
printf '{"lockfileVersion":1,"packageJsonSha256":"%s"}\n' "\$SHA" > "\$TARGET_DIR/bun.lock"
mkdir -p "\$TARGET_DIR/node_modules/.bin"
cat > "\$TARGET_DIR/node_modules/.bin/pi" <<'PIEOF'
#!/usr/bin/env bash
echo "pi-world-sim"
PIEOF
chmod +x "\$TARGET_DIR/node_modules/.bin/pi"
echo "bun install: converged \$TARGET_DIR"
EOF
chmod +x "$WORLD_BIN/bun"

# --- $WORLD_BIN/sudo per-SSH-session elevation simulator (D4-3 / @item-04-004) ---
cat > "$WORLD_BIN/sudo" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit sudo "\$@"

STATE_ROOT=$(shq "$WORLD_STATE")
WORLD_BIN_DIR=$(shq "$WORLD_BIN")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi

PW_FILE="\$STATE_ROOT/\$HOST/sudo.pw"
SESSION_ID="\${WORLD_SUDO_SESSION:-local}"
STAMP_FILE="\$STATE_ROOT/\$HOST/sudo.stamp.\$SESSION_ID"

# Refuse elevation password passed in argv or environment
if [ -f "\$PW_FILE" ]; then
  EXPECTED_PW="\$(cat "\$PW_FILE")"
  if [ -n "\$EXPECTED_PW" ]; then
    for arg in "\$@"; do
      case "\$arg" in
        *"\$EXPECTED_PW"*)
          echo "sudo: password must not be passed in command arguments" >&2
          exit 1
          ;;
      esac
    done
    if env | grep -qF -- "\$EXPECTED_PW"; then
      echo "sudo: password must not be passed in environment" >&2
      exit 1
    fi
  fi
fi

USE_STDIN=0
NON_INTERACTIVE=0
VALIDATE_ONLY=0
RESET_STAMP=0

while [ "\$#" -gt 0 ]; do
  case "\$1" in
    -S) USE_STDIN=1; shift ;;
    -n) NON_INTERACTIVE=1; shift ;;
    -v) VALIDATE_ONLY=1; shift ;;
    -k) RESET_STAMP=1; shift ;;
    -p) shift 2 ;;
    -p*) shift ;;
    -u) shift 2 ;;
    -E|-H|-i|-s) shift ;;
    --) shift; break ;;
    -*) echo "sudo: unsupported option: \$1" >&2; exit 1 ;;
    *) break ;;
  esac
done

if [ "\$RESET_STAMP" -eq 1 ]; then
  rm -f "\$STAMP_FILE"
  if [ "\$VALIDATE_ONLY" -eq 0 ] && [ "\$#" -eq 0 ]; then
    exit 0
  fi
fi

authenticate_stdin() {
  if [ ! -f "\$PW_FILE" ]; then
    echo "sudo: no elevation password configured for host \$HOST" >&2
    exit 1
  fi
  local expected supplied=""
  expected="\$(cat "\$PW_FILE")"
  IFS= read -r supplied || [ -n "\$supplied" ] || true
  supplied="\${supplied%\$'\r'}"
  if [ "\$supplied" != "\$expected" ]; then
    echo "Sorry, try again." >&2
    exit 1
  fi
  umask 077
  printf '%s\n' "\$SESSION_ID" > "\$STAMP_FILE"
}

if [ "\$USE_STDIN" -eq 1 ]; then
  if [ "\$VALIDATE_ONLY" -eq 1 ] || [ ! -f "\$STAMP_FILE" ]; then
    authenticate_stdin
  fi
elif [ "\$VALIDATE_ONLY" -eq 1 ]; then
  if [ ! -f "\$STAMP_FILE" ]; then
    echo "sudo: a password is required" >&2
    exit 1
  fi
fi

if [ "\$#" -eq 0 ]; then
  if [ "\$VALIDATE_ONLY" -eq 1 ]; then
    exit 0
  fi
  echo "sudo: missing command" >&2
  exit 1
fi

if [ ! -f "\$STAMP_FILE" ]; then
  echo "sudo: a password is required" >&2
  exit 1
fi

export WORLD_ELEVATED=1
export PATH="\$WORLD_BIN_DIR:\$PATH"
exec "\$@"
EOF
chmod +x "$WORLD_BIN/sudo"

# --- $WORLD_BIN/pmset stateful per-host simulator ---
cat > "$WORLD_BIN/pmset" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit pmset "\$@"

STATE_ROOT=$(shq "$WORLD_STATE")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi

exec python3 - "\$STATE_ROOT" "\$HOST" "\$@" <<'PYEOF'
import os, sys

state_root, host = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
db_path = os.path.join(state_root, host, "pmset.db")

def load_db():
    data = {"sleep": "10", "disksleep": "10", "autorestart": "0", "womp": "0"}
    if os.path.isfile(db_path):
        with open(db_path, "r", encoding="utf-8") as f:
            for ln in f:
                ln = ln.strip()
                if "=" in ln:
                    k, v = ln.split("=", 1)
                    data[k.strip()] = v.strip()
    return data

def save_db(data):
    os.makedirs(os.path.dirname(db_path), exist_ok=True)
    with open(db_path, "w", encoding="utf-8") as f:
        for k, v in data.items():
            f.write(f"{k}={v}\n")

if len(args) >= 1 and args[0] == "-g":
    data = load_db()
    print("AC Power:")
    for k, v in data.items():
        print(f" {k:<20} {v}")
    sys.exit(0)

if len(args) >= 3 and args[0] == "-a":
    if os.environ.get("WORLD_ELEVATED") != "1":
        sys.stderr.write("pmset: Error: must be run as root (via sudo)\n")
        sys.exit(1)
    pairs = args[1:]
    if len(pairs) % 2 != 0:
        sys.stderr.write("pmset: expected key value pairs\n")
        sys.exit(1)
    data = load_db()
    for i in range(0, len(pairs), 2):
        data[pairs[i]] = pairs[i + 1]
    save_db(data)
    sys.exit(0)

sys.stderr.write(f"pmset: unsupported arguments: {' '.join(args)}\n")
sys.exit(1)
PYEOF
EOF
chmod +x "$WORLD_BIN/pmset"

# --- $WORLD_BIN/limactl stateful per-host simulator ---
cat > "$WORLD_BIN/limactl" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit limactl "\$@"

STATE_ROOT=$(shq "$WORLD_STATE")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi
DB="\$STATE_ROOT/\$HOST/lima.db"
touch "\$DB"

case "\${1:-}" in
  list)
    shift
    if [ "\${1:-}" = "-q" ]; then
      cat "\$DB"
    else
      echo "NAME STATUS"
      while IFS= read -r vm; do
        [ -n "\$vm" ] && printf '%s Running\n' "\$vm"
      done < "\$DB"
    fi
    ;;
  start)
    shift
    NAME="default"
    while [ "\$#" -gt 0 ]; do
      case "\$1" in
        --name=*) NAME="\${1#--name=}"; shift ;;
        --name)   NAME="\$2"; shift 2 ;;
        *) shift ;;
      esac
    done
    if ! grep -qxF "\$NAME" "\$DB"; then
      printf '%s\n' "\$NAME" >> "\$DB"
    fi
    mkdir -p "\$HOME/.lima/\$NAME/sock"
    ;;
  *)
    echo "limactl: unsupported command: \${1:-}" >&2
    exit 1
    ;;
esac
EOF
chmod +x "$WORLD_BIN/limactl"

# --- $WORLD_BIN/docker stateful per-host simulator ---
cat > "$WORLD_BIN/docker" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit docker "\$@"

STATE_ROOT=$(shq "$WORLD_STATE")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi
CTX_DB="\$STATE_ROOT/\$HOST/docker-contexts.db"
CUR_DB="\$STATE_ROOT/\$HOST/docker-current.db"
[ -f "\$CTX_DB" ] || printf 'default\n' > "\$CTX_DB"
[ -f "\$CUR_DB" ] || printf 'default\n' > "\$CUR_DB"

if [ "\${1:-}" != "context" ]; then
  echo "docker: unsupported command: \${1:-}" >&2
  exit 1
fi
shift
case "\${1:-}" in
  ls)
    shift
    if [ "\${1:-}" = "-q" ]; then
      cat "\$CTX_DB"
    else
      cat "\$CTX_DB"
    fi
    ;;
  create)
    NAME="\${2:-}"
    [ -n "\$NAME" ] || { echo "docker context create: missing name" >&2; exit 1; }
    if ! grep -qxF "\$NAME" "\$CTX_DB"; then
      printf '%s\n' "\$NAME" >> "\$CTX_DB"
    fi
    ;;
  use)
    NAME="\${2:-}"
    if ! grep -qxF "\$NAME" "\$CTX_DB"; then
      echo "docker context use: context '\$NAME' not found" >&2
      exit 1
    fi
    printf '%s\n' "\$NAME" > "\$CUR_DB"
    ;;
  *)
    echo "docker context: unsupported action: \${1:-}" >&2
    exit 1
    ;;
esac
EOF
chmod +x "$WORLD_BIN/docker"

# --- $WORLD_BIN/launchctl stateful per-host simulator (validates real Apple plist XML via plistlib) ---
cat > "$WORLD_BIN/launchctl" <<EOF
#!/usr/bin/env bash
set -euo pipefail
$(shq "$WORLD_BIN")/_audit launchctl "\$@"

STATE_ROOT=$(shq "$WORLD_STATE")
HOST="\${WORLD_HOST:-}"
if [ -z "\$HOST" ]; then
  case "\${HOME:-}" in
    */air) HOST="air" ;;
    */mini) HOST="mini" ;;
    *) HOST="unknown" ;;
  esac
fi

python3 - "\$STATE_ROOT" "\$HOST" "\$@" <<'PY'
import os, plistlib, sys

state_root, host = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
db_path = os.path.join(state_root, host, "launchctl.db")
os.makedirs(os.path.dirname(db_path), exist_ok=True)
loaded = set()
if os.path.exists(db_path):
    with open(db_path, "r", encoding="utf-8") as fh:
        loaded = {ln.strip() for ln in fh if ln.strip()}

if not args:
    sys.stderr.write("launchctl: missing subcommand\n")
    sys.exit(1)

sub = args[0]
if sub == "print" and len(args) == 2:
    parts = args[1].split("/", 2)
    if len(parts) != 3 or parts[0] != "gui":
        sys.stderr.write(f"launchctl print: invalid target {args[1]}\n")
        sys.exit(1)
    label = parts[2]
    if label in loaded:
        sys.stdout.write(f"gui/{parts[1]}/{label} = {{\n  state = waiting\n}}\n")
        sys.exit(0)
    sys.stderr.write(f"Could not find service \"{label}\" in domain\n")
    sys.exit(113)
elif sub == "bootstrap" and len(args) == 3:
    domain, plist_path = args[1], args[2]
    if not domain.startswith("gui/"):
        sys.stderr.write(f"launchctl bootstrap: non-user domain refused: {domain}\n")
        sys.exit(1)
    with open(plist_path, "rb") as fh:
        pl = plistlib.load(fh)
    label = pl.get("Label")
    prog = pl.get("ProgramArguments")
    if not label or not isinstance(prog, list) or not prog:
        sys.stderr.write("launchctl bootstrap: plist missing Label or ProgramArguments\n")
        sys.exit(1)
    loaded.add(label)
    with open(db_path, "w", encoding="utf-8") as fh:
        for lbl in sorted(loaded):
            fh.write(lbl + "\n")
    sys.exit(0)
elif sub == "bootout" and len(args) == 2:
    parts = args[1].split("/", 2)
    if len(parts) != 3 or parts[0] != "gui":
        sys.stderr.write(f"launchctl bootout: invalid target {args[1]}\n")
        sys.exit(1)
    label = parts[2]
    if label in loaded:
        loaded.remove(label)
        with open(db_path, "w", encoding="utf-8") as fh:
            for lbl in sorted(loaded):
                fh.write(lbl + "\n")
        sys.exit(0)
    sys.exit(3)
else:
    sys.stderr.write(f"launchctl: unsupported arguments: {' '.join(args)}\n")
    sys.exit(1)
PY
EOF
chmod +x "$WORLD_BIN/launchctl"

# Verify simulator syntax guards (Brewfile syntax, JSON bundle, missing '--' on ssh)
BAD_BF="$WORLD_STATE/bad.Brewfile"
printf 'invalid_directive "foo"\n' > "$BAD_BF"
if HOME="$WORLD_DIR/air" WORLD_HOST="air" "$WORLD_BIN/brew" bundle check --file="$BAD_BF" >/dev/null 2>&1; then
  fail "brew simulator failed to reject malformed Brewfile"
fi
rm -f "$BAD_BF"

BAD_BUN_DIR="$WORLD_STATE/bad-bun"
mkdir -p "$BAD_BUN_DIR"
printf '{not valid json\n' > "$BAD_BUN_DIR/package.json"
if HOME="$WORLD_DIR/air" WORLD_HOST="air" "$WORLD_BIN/bun" install --cwd="$BAD_BUN_DIR" >/dev/null 2>&1; then
  fail "bun simulator failed to reject invalid JSON package.json"
fi
rm -rf "$BAD_BUN_DIR"

if HOME="$WORLD_DIR/air" WORLD_HOST="air" "$WORLD_BIN/ssh" mini true >/dev/null 2>&1; then
  fail "ssh wrapper failed to reject missing '--' separator"
fi
pass "Boundary simulator guards verified (Brewfile syntax, JSON bundle, ssh '--' separator)"
SUT_AUDIT_START="$(audit_line_count)"

# ---------------------------------------------------------------------------
# Stage 1: Seed Air untracked vars.edn pointing at live HTTP vault & keeper.sock
# ---------------------------------------------------------------------------
log_stage "1" "Seed Air Untracked vars.edn"
mkdir -p "$WORLD_DIR/air/.local/state/bb-flux"
umask 077
cat > "$WORLD_DIR/air/.local/state/bb-flux/vars.edn" <<EOF
{:mini-host      "op://Personal/MacMini/hostname"
 :mini-user      "op://Personal/MacMini/username"
 :mini-sudo-op   "op://Personal/MacMini/password"
 :keeper-sock    "$WORLD_DIR/keeper.sock"
 :notify-title   "Hydrate"
 :notify-message "30 min stretch & water"}
EOF
umask 022
assert_mode "$WORLD_DIR/air/.local/state/bb-flux/vars.edn" "600" "Air vars.edn seeded with 0600 permissions"

# ---------------------------------------------------------------------------
# Stage 2: Air enroll, check (dry-run), and first reconcile
# ---------------------------------------------------------------------------
log_stage "2" "Air Enroll, Check & First Reconcile (:workstation)"

S2_AUDIT_START="$(audit_line_count)"
S2_VAULT_START="$(vault_line_count)"

run_logged "$WORLD_LOGS/stage2-enroll-1.log" bb_air enroll \
  || { cat "$WORLD_LOGS/stage2-enroll-1.log" >&2; fail "bb_air enroll failed"; }
run_logged "$WORLD_LOGS/stage2-enroll-2.log" bb_air enroll \
  || { cat "$WORLD_LOGS/stage2-enroll-2.log" >&2; fail "bb_air repeat enroll failed"; }
pass "Air enroll succeeded and repeated idempotently"

run_logged "$WORLD_LOGS/stage2-check.log" bb_air check \
  || { cat "$WORLD_LOGS/stage2-check.log" >&2; fail "bb_air check failed"; }
assert_file_not_exists "$WORLD_DIR/air/.ssh/config.d/keeper-mini" "Air check did not write keeper-mini"
assert_eq "0" "$(wc -l < "$WORLD_STATE/air/brew.db" | tr -d ' ')" "Air check did not install packages"

run_logged "$WORLD_LOGS/stage2-reconcile.log" bb_air reconcile \
  || { cat "$WORLD_LOGS/stage2-reconcile.log" >&2; fail "bb_air reconcile failed"; }
pass "Air first reconcile succeeded"

# Verify converged Air state against real state.edn
assert_eq "20" "$(wc -l < "$WORLD_STATE/air/brew.db" | tr -d ' ')" "Air converged all 20 Homebrew entries"
assert_mode "$WORLD_DIR/air/.ssh/config.d" "700" "Air ~/.ssh/config.d mode 0700"
assert_mode "$WORLD_DIR/air/.config/zsh"   "700" "Air ~/.config/zsh mode 0700"
assert_mode "$WORLD_DIR/air/.ssh/config.d/keeper-mini" "600" "Air keeper-mini mode 0600"
assert_file_contains "$WORLD_DIR/air/.ssh/config.d/keeper-mini" "IdentityAgent \"$WORLD_DIR/keeper.sock\"" "keeper-mini points IdentityAgent to live keeper.sock"
assert_file_contains "$WORLD_DIR/air/.ssh/config.d/keeper-mini" "HostName 127.0.0.1" "keeper-mini resolved HostName via live HTTP vault"
assert_file_contains "$WORLD_DIR/air/.ssh/config.d/keeper-mini" "User $WORLD_USER" "keeper-mini resolved User via live HTTP vault"
assert_file_contains "$WORLD_DIR/air/.ssh/config" "Include config.d/*" "Air ~/.ssh/config includes config.d/*"
assert_file_contains "$WORLD_DIR/air/.config/zsh/keeper.zsh" "$WORLD_DIR/keeper.sock" "Air keeper.zsh rendered"
assert_file_contains "$WORLD_DIR/air/.zshrc" "keeper.zsh" "Air ~/.zshrc sources keeper.zsh"
assert_file_contains "$WORLD_DIR/air/.zshrc" "bun-global.zsh" "Air ~/.zshrc sources bun-global.zsh"
[ -f "$WORLD_DIR/air/mac-setup/bun-global/bun.lock" ] || fail "Air bun.lock missing"
[ -x "$WORLD_DIR/air/mac-setup/bun-global/node_modules/.bin/pi" ] || fail "Air pi executable missing"
pass "Air bun-global bundle converged (bun.lock + executable pi)"
[ -f "$WORLD_DIR/air/Library/Application Support/BraveSoftware/Brave-Browser/External Extensions/bfogiafebfohielmmehodmfbbebbbpei.json" ] \
  || fail "Air Brave Keeper extension JSON missing"
pass "Air Brave Keeper extension JSON converged"
assert_file_contains "$WORLD_STATE/air/lima.db" "docker" "Air Lima docker VM converged"
assert_file_contains "$WORLD_STATE/air/docker-contexts.db" "lima-docker" "Air Docker lima-docker context created"
assert_eq "lima-docker" "$(cat "$WORLD_STATE/air/docker-current.db")" "Air Docker current context set to lima-docker"

# Verify 30-min custom sidebar notification LaunchAgent plist (valid Apple plist XML + loaded in launchctl)
NOTIFY_PLIST="$WORLD_DIR/air/Library/LaunchAgents/com.bb-flux.notify-30m.plist"
[ -f "$NOTIFY_PLIST" ] || fail "Air 30-min notification plist missing: $NOTIFY_PLIST"
python3 - "$NOTIFY_PLIST" <<'PY' || fail "Air 30-min notification plist invalid"
import plistlib, sys
with open(sys.argv[1], "rb") as fh:
    pl = plistlib.load(fh)
assert pl["Label"] == "com.bb-flux.notify-30m", pl
assert pl["StartInterval"] == 1800, pl
assert pl["RunAtLoad"] is False, pl
assert pl["ProgramArguments"][0] == "/usr/bin/osascript", pl
assert "30 min stretch & water" in pl["ProgramArguments"][2], pl
assert "Hydrate" in pl["ProgramArguments"][2], pl
PY
assert_file_contains "$WORLD_STATE/air/launchctl.db" "com.bb-flux.notify-30m" "Air 30-min notification LaunchAgent registered in launchctl"

run_logged "$WORLD_LOGS/stage2-status.log" bb_air status \
  || { cat "$WORLD_LOGS/stage2-status.log" >&2; fail "bb_air status failed"; }
assert_file_matches "$WORLD_LOGS/stage2-status.log" 'ready[=:[:space:]]+true' "Air status reports ready=true"

# Dual-layer audit: 0 MacMini/password reads in BOTH audit.jsonl & vault-http.jsonl, 0 sudo
S2_PW_AUDIT="$(audit_count_since "$S2_AUDIT_START" '.tool == "op" and (.argv | join(" ") | contains("MacMini/password"))')"
S2_PW_VAULT="$(vault_count_since "$S2_VAULT_START" '.uri == "op://Personal/MacMini/password"')"
S2_SUDO_CNT="$(audit_count_since "$S2_AUDIT_START" '.tool == "sudo"')"
S2_VAULT_OK="$(vault_count_since "$S2_VAULT_START" '.status == 200 and (.uri == "op://Personal/MacMini/hostname" or .uri == "op://Personal/MacMini/username")')"
assert_eq "0" "$S2_PW_AUDIT" "Stage 2: 0 MacMini/password reads in audit.jsonl"
assert_eq "0" "$S2_PW_VAULT" "Stage 2: 0 MacMini/password reads in vault-http.jsonl"
assert_eq "0" "$S2_SUDO_CNT" "Stage 2: 0 sudo invocations during Air pull"
[ "$S2_VAULT_OK" -ge 2 ] || fail "Expected >=2 HTTP vault 200 reads for hostname/username, got $S2_VAULT_OK"
pass "Stage 2: live HTTP vault served hostname & username ($S2_VAULT_OK 200 responses)"

# ---------------------------------------------------------------------------
# Stage 3: Air --force Double-Apply Idempotency
# ---------------------------------------------------------------------------
log_stage "3" "Air --force Double-Apply Idempotency"

S3_AUDIT_START="$(audit_line_count)"
S3_VAULT_START="$(vault_line_count)"

run_logged "$WORLD_LOGS/stage3-force-1.log" bb_air reconcile --force \
  || { cat "$WORLD_LOGS/stage3-force-1.log" >&2; fail "bb_air reconcile --force (1st) failed"; }
run_logged "$WORLD_LOGS/stage3-force-2.log" bb_air reconcile --force \
  || { cat "$WORLD_LOGS/stage3-force-2.log" >&2; fail "bb_air reconcile --force (2nd) failed"; }

S3_BREW_INST="$(audit_count_since "$S3_AUDIT_START" '.tool == "brew" and (.argv[0] == "bundle") and (.argv[1] == "install")')"
S3_BUN_INST="$(audit_count_since "$S3_AUDIT_START" '.tool == "bun" and (.argv[0] == "install")')"
S3_LIMA_START="$(audit_count_since "$S3_AUDIT_START" '.tool == "limactl" and (.argv[0] == "start")')"
S3_DOCKER_CRT="$(audit_count_since "$S3_AUDIT_START" '.tool == "docker" and (.argv[0] == "context") and (.argv[1] == "create")')"
S3_LCTL_MUT="$(audit_count_since "$S3_AUDIT_START" '.tool == "launchctl" and (.argv[0] == "bootstrap" or .argv[0] == "bootout")')"
S3_PW_AUDIT="$(audit_count_since "$S3_AUDIT_START" '.tool == "op" and (.argv | join(" ") | contains("MacMini/password"))')"
S3_PW_VAULT="$(vault_count_since "$S3_VAULT_START" '.uri == "op://Personal/MacMini/password"')"
S3_SUDO_CNT="$(audit_count_since "$S3_AUDIT_START" '.tool == "sudo"')"

assert_eq "0" "$S3_BREW_INST"  "Stage 3: 0 redundant brew bundle install calls on --force"
assert_eq "0" "$S3_BUN_INST"   "Stage 3: 0 redundant bun install calls on --force"
assert_eq "0" "$S3_LIMA_START" "Stage 3: 0 redundant limactl start calls on --force"
assert_eq "0" "$S3_DOCKER_CRT" "Stage 3: 0 redundant docker context create calls on --force"
assert_eq "0" "$S3_LCTL_MUT"   "Stage 3: 0 redundant launchctl bootstrap/bootout calls on --force"
assert_eq "0" "$S3_PW_AUDIT"   "Stage 3: 0 MacMini/password reads in audit.jsonl"
assert_eq "0" "$S3_PW_VAULT"   "Stage 3: 0 MacMini/password reads in vault-http.jsonl"
assert_eq "0" "$S3_SUDO_CNT"   "Stage 3: 0 sudo invocations on --force"
assert_eq "1" "$(grep -cF 'Include config.d/*' "$WORLD_DIR/air/.ssh/config")" "Stage 3: no duplicate Include line in ~/.ssh/config"

# ---------------------------------------------------------------------------
# Stage 4: Air -> Mini sync-vars over Real OpenSSH/SFTP
# ---------------------------------------------------------------------------
log_stage "4" "Air -> Mini sync-vars over Real OpenSSH/SFTP"

S4_DRY_AUDIT="$(audit_line_count)"
run_logged "$WORLD_LOGS/stage4-sync-dry.log" bb_air sync-vars --host mini --dry-run \
  || { cat "$WORLD_LOGS/stage4-sync-dry.log" >&2; fail "bb_air sync-vars --dry-run failed"; }
assert_file_contains "$WORLD_LOGS/stage4-sync-dry.log" "SYNC-DRY" "sync-vars --dry-run emitted SYNC-DRY"
assert_file_not_exists "$WORLD_DIR/mini/.local/state/bb-flux/vars.edn" "sync-vars --dry-run did not create remote vars.edn"
assert_eq "0" "$(audit_count_since "$S4_DRY_AUDIT" '.tool == "scp"')" "sync-vars --dry-run invoked 0 scp calls"

S4_LIVE_AUDIT="$(audit_line_count)"
run_logged "$WORLD_LOGS/stage4-sync-live.log" bb_air sync-vars --host mini \
  || { cat "$WORLD_LOGS/stage4-sync-live.log" >&2; fail "bb_air sync-vars live failed"; }
assert_file_contains "$WORLD_LOGS/stage4-sync-live.log" "SYNCED" "sync-vars live emitted SYNCED"
assert_mode "$WORLD_DIR/mini/.local/state/bb-flux/vars.edn" "600" "Mini vars.edn transferred with 0600 permissions"
cmp -s "$WORLD_DIR/air/.local/state/bb-flux/vars.edn" "$WORLD_DIR/mini/.local/state/bb-flux/vars.edn" \
  || fail "Mini vars.edn content differs from Air vars.edn"
pass "Mini vars.edn byte-identical to Air vars.edn"
assert_file_contains "$WORLD_DIR/sshd/sshd.log" "Accepted publickey" "Real sshd logged Accepted publickey via keeper.sock IdentityAgent"

S4_SCP_LIVE="$(audit_count_since "$S4_LIVE_AUDIT" '.tool == "scp"')"
[ "$S4_SCP_LIVE" -ge 1 ] || fail "Expected >=1 scp call during live sync-vars, got $S4_SCP_LIVE"
pass "Live sync-vars executed real scp ($S4_SCP_LIVE call)"

S4_REP_AUDIT="$(audit_line_count)"
run_logged "$WORLD_LOGS/stage4-sync-repeat.log" bb_air sync-vars --host mini \
  || { cat "$WORLD_LOGS/stage4-sync-repeat.log" >&2; fail "bb_air sync-vars repeat failed"; }
assert_file_contains "$WORLD_LOGS/stage4-sync-repeat.log" "already in sync" "Repeat sync-vars reported already in sync"
assert_eq "0" "$(audit_count_since "$S4_REP_AUDIT" '.tool == "scp"')" "Repeat sync-vars executed 0 extra scp calls"

# ---------------------------------------------------------------------------
# Stage 5: Mini :compact Unprivileged Reconcile
# ---------------------------------------------------------------------------
log_stage "5" "Mini :compact Unprivileged Reconcile"

S5_AUDIT_START="$(audit_line_count)"
S5_VAULT_START="$(vault_line_count)"

run_logged "$WORLD_LOGS/stage5-mini-enroll.log" bb_mini enroll \
  || { cat "$WORLD_LOGS/stage5-mini-enroll.log" >&2; fail "bb_mini enroll failed"; }
run_logged "$WORLD_LOGS/stage5-mini-reconcile.log" bb_mini reconcile \
  || { cat "$WORLD_LOGS/stage5-mini-reconcile.log" >&2; fail "bb_mini reconcile failed"; }

assert_eq "20" "$(wc -l < "$WORLD_STATE/mini/brew.db" | tr -d ' ')" "Mini converged all 20 shared :compact packages"
assert_file_not_exists "$WORLD_DIR/mini/.ssh/config.d/keeper-mini" "Mini did not receive Air-only keeper-mini"
assert_file_not_exists "$WORLD_DIR/mini/mac-setup/bun-global/package.json" "Mini did not receive Air-only bun-global"
assert_eq "0" "$(audit_count_since "$S5_AUDIT_START" '.tool == "sudo"')" "Stage 5: 0 sudo invocations during Mini pull"
assert_eq "0" "$(vault_count_since "$S5_VAULT_START" '.uri == "op://Personal/MacMini/password"')" "Stage 5: 0 MacMini/password reads during Mini pull"

run_logged "$WORLD_LOGS/stage5-mini-status.log" bb_mini status \
  || { cat "$WORLD_LOGS/stage5-mini-status.log" >&2; fail "bb_mini status failed"; }
assert_file_matches "$WORLD_LOGS/stage5-mini-status.log" 'ready[=:[:space:]]+true' "Mini status reports ready=true"

# ---------------------------------------------------------------------------
# Stage 6: Air -> Mini push --host mini --dry-run (Offline Preview)
# ---------------------------------------------------------------------------
log_stage "6" "Air -> Mini Elevated Push Preview (--dry-run)"

S6_AUDIT_START="$(audit_line_count)"
S6_VAULT_START="$(vault_line_count)"

run_logged "$WORLD_LOGS/stage6-push-dry.log" bb_air push --host mini --dry-run \
  || { cat "$WORLD_LOGS/stage6-push-dry.log" >&2; fail "bb_air push --host mini --dry-run failed"; }

assert_eq "0" "$(audit_count_since "$S6_AUDIT_START" '.tool == "op"')"   "Stage 6: 0 op calls on push --dry-run"
assert_eq "0" "$(vault_count_since "$S6_VAULT_START" '.method == "GET"')" "Stage 6: 0 HTTP vault reads on push --dry-run"
assert_eq "0" "$(audit_count_since "$S6_AUDIT_START" '.tool == "ssh"')"  "Stage 6: 0 ssh calls on push --dry-run"
assert_eq "0" "$(audit_count_since "$S6_AUDIT_START" '.tool == "sudo"')" "Stage 6: 0 sudo calls on push --dry-run"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "sleep=10" "Stage 6: mini pmset remains drifted after --dry-run"

# ---------------------------------------------------------------------------
# Stage 7: Air -> Mini Live Elevated Push & Repeat Idempotent Push
# ---------------------------------------------------------------------------
log_stage "7" "Air -> Mini Live Elevated Push & Repeat Idempotent Push"

S7_AUDIT_START="$(audit_line_count)"
S7_VAULT_START="$(vault_line_count)"
rm -f "$WORLD_STATE/mini"/sudo.stamp.*

run_logged "$WORLD_LOGS/stage7-push-live.log" bb_air push --host mini \
  || { cat "$WORLD_LOGS/stage7-push-live.log" >&2; fail "bb_air push --host mini failed"; }

S7_OP_PW_AUDIT="$(audit_count_since "$S7_AUDIT_START" '.tool == "op" and (.argv | join(" ") | contains("MacMini/password"))')"
S7_OP_PW_VAULT="$(vault_count_since "$S7_VAULT_START" '.uri == "op://Personal/MacMini/password" and .status == 200')"
S7_STAMPS="$(find "$WORLD_STATE/mini" -maxdepth 1 -name 'sudo.stamp.*' | wc -l | tr -d ' ')"

assert_eq "1" "$S7_OP_PW_AUDIT" "Stage 7: exactly 1 MacMini/password op read in audit.jsonl"
assert_eq "1" "$S7_OP_PW_VAULT" "Stage 7: exactly 1 MacMini/password HTTP 200 read in vault-http.jsonl"
assert_eq "1" "$S7_STAMPS"      "Stage 7: exactly 1 batched SSH/sudo session ticket created on mini"
assert_file_contains "$WORLD_STATE/mini/services.db" "tailscale" "Stage 7: mini tailscale service started"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "sleep=0"       "Stage 7: mini pmset sleep=0 converged"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "disksleep=0"   "Stage 7: mini pmset disksleep=0 converged"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "autorestart=1" "Stage 7: mini pmset autorestart=1 converged"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "womp=1"        "Stage 7: mini pmset womp=1 converged"

# Repeat push: already converged, 0 extra op, 0 extra sudo
S7R_AUDIT_START="$(audit_line_count)"
S7R_VAULT_START="$(vault_line_count)"

run_logged "$WORLD_LOGS/stage7-push-repeat.log" bb_air push --host mini \
  || { cat "$WORLD_LOGS/stage7-push-repeat.log" >&2; fail "bb_air repeat push --host mini failed"; }

assert_file_contains "$WORLD_LOGS/stage7-push-repeat.log" "(already converged)" "Stage 7 repeat: reported (already converged)"
assert_eq "0" "$(audit_count_since "$S7R_AUDIT_START" '.tool == "op"')"   "Stage 7 repeat: 0 extra op calls"
assert_eq "0" "$(vault_count_since "$S7R_VAULT_START" '.method == "GET"')" "Stage 7 repeat: 0 extra HTTP vault reads"
assert_eq "0" "$(audit_count_since "$S7R_AUDIT_START" '.tool == "sudo"')" "Stage 7 repeat: 0 extra sudo calls"

# ---------------------------------------------------------------------------
# Stage 8: Fault Injection — Locked HTTP Secret-Vault
# ---------------------------------------------------------------------------
log_stage "8" "Fault Injection: Locked HTTP Secret-Vault"

vault_post() {
  local endpoint="$1"
  python3 - "$VAULT_PORT" "$WORLD_DIR/vault/token" "$endpoint" <<'PYEOF'
import sys, urllib.request
port, token_file, ep = sys.argv[1], sys.argv[2], sys.argv[3]
with open(token_file, "r", encoding="utf-8") as f:
    token = f.read().strip()
req = urllib.request.Request(
    f"http://127.0.0.1:{port}{ep}",
    data=b"",
    method="POST",
    headers={"Authorization": f"Bearer {token}"},
)
with urllib.request.urlopen(req, timeout=5) as resp:
    assert resp.status == 200
PYEOF
}

AIR_SHA_BEFORE="$(sha256_files \
  "$WORLD_DIR/air/.ssh/config.d/keeper-mini" \
  "$WORLD_DIR/air/.ssh/config" \
  "$WORLD_DIR/air/.zshrc" \
  "$WORLD_DIR/air/mac-setup/bun-global/package.json")"

S8_VAULT_START="$(vault_line_count)"
vault_post "/v1/lock"

if run_logged "$WORLD_LOGS/stage8-locked.log" bb_air reconcile --force; then
  fail "Stage 8: bb_air reconcile --force unexpectedly succeeded while HTTP vault was locked"
fi
pass "Stage 8: bb_air reconcile --force exited non-zero while HTTP vault locked"

S8_423_CNT="$(vault_count_since "$S8_VAULT_START" '.status == 423')"
[ "$S8_423_CNT" -ge 1 ] || fail "Stage 8: expected >=1 HTTP 423 locked response in vault-http.jsonl, got $S8_423_CNT"
pass "Stage 8: vault-http.jsonl recorded HTTP 423 locked response ($S8_423_CNT)"

AIR_SHA_AFTER="$(sha256_files \
  "$WORLD_DIR/air/.ssh/config.d/keeper-mini" \
  "$WORLD_DIR/air/.ssh/config" \
  "$WORLD_DIR/air/.zshrc" \
  "$WORLD_DIR/air/mac-setup/bun-global/package.json")"
if [ "$AIR_SHA_BEFORE" = "$AIR_SHA_AFTER" ]; then
  pass "Stage 8: locked vault caused zero corruption to managed files"
else
  fail "Stage 8: managed files changed while vault was locked"
fi

vault_post "/v1/unlock"
run_logged "$WORLD_LOGS/stage8-unlocked.log" bb_air reconcile --force \
  || { cat "$WORLD_LOGS/stage8-unlocked.log" >&2; fail "Stage 8: bb_air reconcile --force failed after unlock"; }
pass "Stage 8: Air recovered cleanly after HTTP vault unlock"

# ---------------------------------------------------------------------------
# Stage 9: Fault Injection — Wrong sudo.pw Refusal & Partial Drift Repair
# ---------------------------------------------------------------------------
log_stage "9" "Fault Injection: Wrong sudo.pw Refusal & Partial Drift Repair"

# Introduce single-step drift: drift pmset sleep back to 10 while leaving tailscale started
cat > "$WORLD_STATE/mini/pmset.db" <<'EOF'
sleep=10
disksleep=0
autorestart=1
womp=1
EOF

umask 077
printf 'wrong-elevation-password-fixture\n' > "$WORLD_STATE/mini/sudo.pw"
umask 022

if run_logged "$WORLD_LOGS/stage9-wrong-pw.log" bb_air push --host mini; then
  fail "Stage 9: bb_air push --host mini unexpectedly succeeded with wrong sudo.pw"
fi
pass "Stage 9: bb_air push --host mini exited non-zero on wrong sudo.pw"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "sleep=10" "Stage 9: drifted pmset NOT modified on auth failure"

# Restore valid sudo.pw and verify retry repairs ONLY pmset, skipping tailscale
umask 077
printf '%s\n' "$SENTINEL_PW" > "$WORLD_STATE/mini/sudo.pw"
umask 022

S9_AUDIT_START="$(audit_line_count)"
run_logged "$WORLD_LOGS/stage9-repair.log" bb_air push --host mini \
  || { cat "$WORLD_LOGS/stage9-repair.log" >&2; fail "Stage 9: bb_air push --host mini repair failed"; }
pass "Stage 9: bb_air push --host mini repaired partial drift after sudo.pw restored"
assert_file_contains "$WORLD_STATE/mini/pmset.db" "sleep=0" "Stage 9: pmset sleep=0 repaired"

S9_TS_STARTS="$(audit_count_since "$S9_AUDIT_START" '.tool == "brew" and (.argv[0] == "services") and (.argv[1] == "start")')"
assert_eq "0" "$S9_TS_STARTS" "Stage 9: partial drift repair skipped already-converged tailscale (0 brew services start)"

# ---------------------------------------------------------------------------
# Stage 10: Zero-Leakage & Structured Audit Integrity Scan
# ---------------------------------------------------------------------------
log_stage "10" "Zero-Leakage & Audit Integrity Scan"

jq -c . "$WORLD_AUDIT" >/dev/null || fail "audit.jsonl contains invalid JSON"
jq -c . "$VAULT_LOG"   >/dev/null || fail "vault-http.jsonl contains invalid JSON"
pass "audit.jsonl and vault-http.jsonl are 100% valid JSONL"

BAD_TRANSPORT="$(audit_count_since "$SUT_AUDIT_START" '(.tool == "ssh" or .tool == "scp") and ((.argv | index("--")) == null)')"
assert_eq "0" "$BAD_TRANSPORT" "Stage 10: every SUT ssh/scp invocation included '--' end-of-options separator"

LEAK_FOUND=0
for target in \
  "$WORLD_AUDIT" \
  "$VAULT_LOG" \
  "$WORLD_DIR/sshd/sshd.log" \
  "$WORLD_DIR/sshd/sshd.out" \
  "$WORLD_DIR/sshd/agent.log" \
  "$WORLD_DIR/vault/vault.err" \
  "$WORLD_LOGS" \
  "$WORLD_DIR/air" \
  "$WORLD_DIR/mini" \
  "$WORLD_DIR/origin.git"; do
  if [ -e "$target" ] && grep -rqF -- "$SENTINEL_PW" "$target" 2>/dev/null; then
    echo "  [LEAK] Sentinel elevation credential detected in: $target" >&2
    LEAK_FOUND=1
  fi
done
assert_eq "0" "$LEAK_FOUND" "Zero sentinel elevation credential leakage across logs, audit trails, and both virtual host trees"

printf '\nWORLD OK: 10/10 realistic 2-Mac integration & fault-injection stages passed (%d assertions passed).\n' "$PASS_COUNT"
exit 0
