# bb-flux

Idempotent machine bootstrap and continuous declarative fleet reconciler —
simplified around a **Kairos-inspired drop-in unit architecture** (`units/pull.d/`
and `units/push.d/`) supporting both **macOS** and **Ubuntu**, while preserving
strict `Q9` pull/push privilege separation, fleet profiles, untracked `vars.edn`
+ `sync-vars`, and `bb check/reconcile/push/status/enroll`.

## 1. Architecture: Drop-In Units + Minimal `:file` Catalog

- **Pull vs. Push Privilege Separation (`Q9`)**:
  - [`units/pull.d/`](units/pull.d/) — Numbered executable **unprivileged** user-scope
    units run by `bb check` and `bb reconcile`. Any `# bb-flux-sudo: true` header or
    `sudo`/`doas`/`pkexec`/`su -c` invocation in `pull.d/` is refused pre-flight.
  - [`units/push.d/`](units/push.d/) — Numbered executable **privileged (`sudo`)**
    units. Never executed by background pull; listed read-only by `bb manual` and
    applied explicitly by `bb push` in a single batched `sudo -v` (or stdin-only
    1Password `sudo -S`) session per host.
  - [`state.edn`](state.edn) — Small templated `:file` dotfiles (with POSIX modes,
    write-ahead inventory journaling, and orphan pruning), `:hosts` profile map,
    and safe placeholder `:vars` overridden in untracked `~/.local/state/bb-flux/vars.edn`
    (see [`vars.example.edn`](vars.example.edn)).
- **Unit Contract**:
  Every executable script in `units/pull.d/` and `units/push.d/` implements:
  - `<unit> check`: `0` = OK (converged), `1` = DRIFT (needs apply), `2` = SKIP (not applicable)
  - `<unit> apply`: `0` = applied cleanly, `2` = skipped, non-zero = error
  - `<unit> prune` *(optional, `pull.d/`)*: unloads/removes only unit-managed state on profile switch
  - Metadata comment headers: `# bb-flux-description:`, `# bb-flux-profiles:`,
    `# bb-flux-os:`, `# bb-flux-host:`, `# bb-flux-sudo:`, `# bb-flux-vars:`.

### Included Units

**Unprivileged `units/pull.d/`**:
- `10-homebrew.sh` — Deterministic additive `--no-upgrade` Brewfile (`:workstation`, `:compact`)
- `20-ssh-config.sh` — `~/.ssh/config.d` (`0700`) + `Include config.d/*` top-line (`:workstation`)
- `30-zsh-config.sh` — `~/.config/zsh` (`0700`) + `~/.zshrc` source lines (`:workstation`)
- `40-bun-global.sh` — Home-contained Bun global CLI bundle with SHA-256 stamp (`:workstation`)
- `50-lima-docker.sh` — Unprivileged Lima Docker VM + `lima-docker` context (`:workstation`)
- `60-notify-30m.sh` — 30-min macOS Notification Center LaunchAgent `com.bb-flux.notify-30m` (`:workstation`)

**Privileged `units/push.d/`**:
- `10-macos-touchid-sudo.sh` — Enable Touch ID in `/etc/pam.d/sudo_local` (`:workstation`, `local`)
- `20-macos-mini-tailscale.sh` — Start Tailscale Homebrew service (`:compact`, `mini`)
- `30-macos-mini-pmset.sh` — Keep Mac mini awake via `pmset` (`:compact`, `mini`)
- `40-ubuntu-antigravity.sh` — Ubuntu ThinkPad T480: `/opt/Antigravity` + `4755` `chrome-sandbox` + icon + `/usr/local/bin/antigravity` + `.desktop` launcher (`:ubuntu-t480`, `local`)
- `50-ubuntu-t480-fingerprint.sh` — Ubuntu ThinkPad T480: hardware-gated (`lsusb -d 06cb:009a`) Synaptics fingerprint via `open-fprintd` + `python3-validity` + PAM for `sudo` (`:ubuntu-t480`, `local`)

## 2. Cross-Platform Commands (`impl/`)

- [`impl/src/bb_flux/core.clj`](impl/src/bb_flux/core.clj) — Pure portable Clojure
  functional core (`:file` DSL, unit header parser/validator, Q9 elevation guard,
  `LaunchAgent` + `systemd --user` renderers, batched push script builder).
- [`impl/src/bb_flux/shell.clj`](impl/src/bb_flux/shell.clj) — Babashka imperative
  shell (built-ins only: lock, non-mutating `check`, atomic `:file` writes,
  `units/pull.d/` runner, cross-platform `enroll`, `manual`, batched `push`, `sync-vars`).
- [`impl/bb.edn`](impl/bb.edn) — CLI tasks:
  - `bb enroll` — macOS `~/Library/LaunchAgents/com.local.<fleet>.plist` or Ubuntu `~/.config/systemd/user/<fleet>.{service,timer}`
  - `bb check` / `bb reconcile [--force] [--check]`
  - `bb status` / `bb suspend` / `bb resume`
  - `bb manual` / `bb push [--host <name>] [--profile <p>] [--dry-run]`
  - `bb sync-vars --host <name> [--dry-run]`

## 3. Discovery, Specs & Technical Spikes

- [`raw/README.md`](raw/README.md) — Append-only source evidence verified by [`raw/SHA256SUMS`](raw/SHA256SUMS).
- [`docs/wiki/index.md`](docs/wiki/index.md), [`docs/plan/`](docs/plan/01-reconciliation-core/plan.md),
  [`specs/`](specs/reconciliation-core.allium) — Stack-free domain discovery & executable slice specs
  enforced by [`harness/check-docs.sh`](harness/check-docs.sh).
- [`spikes/`](spikes/README.md) — Technical discovery & OTS risk register validated by
  [`spikes/validate-ots-risks.py`](spikes/validate-ots-risks.py).

## Verify Everything Offline

```sh
./harness/verify.sh
```