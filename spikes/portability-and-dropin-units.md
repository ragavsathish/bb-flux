# Technical Discovery: Drop-In Unit Implementation & macOS/Ubuntu Portability Findings

> **Firewall Notice:** This document lives strictly in **Technical Discovery (`spikes/`)**,
> outside the stack-free User/Domain Discovery firewall enforced by `harness/check-docs.sh`.
> Its stack-free invariants graduate into Slice 06:
> [`docs/plan/06-dropin-units-and-multi-os/plan.md`](../docs/plan/06-dropin-units-and-multi-os/plan.md)
> (`@item-06-001`–`@item-06-006`) and
> [`specs/dropin-units-and-multi-os.allium`](../specs/dropin-units-and-multi-os.allium).

## 1. Kairos-Inspired Drop-In Unit Architecture (`units/pull.d/` & `units/push.d/`)

To eliminate 9 hardcoded per-tool Clojure convergers while keeping Babashka (`bb`) cold-start
fast and `Q9` privilege separation airtight:

- **`units/pull.d/`** holds numbered executable scripts (`10-homebrew.sh` … `60-notify-30m.sh`)
  implementing `check` (`0=OK`, `1=DRIFT`, `2=SKIP`), `apply`, and optional `prune`.
  Pre-flight validation in `bb-flux.core/validate-pull-units` rejects unsafe filenames,
  symlinks escaping the repository root, unresolved `# bb-flux-vars:`, and any
  `# bb-flux-sudo: true` header or `sudo`/`doas`/`pkexec`/`su -c`/`with administrator privileges`
  call on non-comment lines.
- **`units/push.d/`** holds numbered privileged scripts (`10-macos-touchid-sudo.sh`,
  `20-macos-mini-tailscale.sh`, `30-macos-mini-pmset.sh`, `40-ubuntu-antigravity.sh`,
  `50-ubuntu-t480-fingerprint.sh`) executed only by `bb push` inside a single batched
  `sudo -v` (interactive) or stdin-only `sudo -S -p '' -v` (1Password `op read`) session per host.
- **`state.edn`** retains only `:hosts`, `:vars`, and small templated `:file` dotfiles with
  write-ahead inventory journaling, POSIX mode convergence, and orphan pruning.
- **`bb enroll`** generates `~/Library/LaunchAgents/com.local.<fleet>.plist` on macOS (`:darwin`)
  and `~/.config/systemd/user/<fleet>.{service,timer}` on Ubuntu/Linux (`:linux`), invoking
  `systemctl --user daemon-reload` and `enable --now <fleet>.timer` idempotently when a user
  D-Bus/systemd session is active.

---

## 2. Empirical Portability Findings (Real macOS ARM64 `jarvis` & Ubuntu ThinkPad T480)

Real-hardware verification on Apple Silicon macOS ARM64 (`jarvis`) and Ubuntu ThinkPad T480
surfaced five concrete OS/tool-level divergences and their fixes:

### Finding 1 — macOS BSD `stat -f '%Lp'` Drops Setuid/Special Mode Bits
- **Observed failure:** On Linux, GNU `stat -c '%a'` returns `4755` for a setuid binary like
  `/opt/Antigravity/chrome-sandbox`. On macOS, BSD `stat -f '%Lp'` prints only the lower 3 octal
  digits (`755`), silently dropping the setuid digit (`4`) and causing `40-ubuntu-antigravity.sh`
  to report false drift (`755 != 4755`) even after `chmod 4755`.
- **Fix:** Use GNU `stat -c '%a'` first, fall back to BSD `stat -f '%Mp%Lp'` with a single
  leading-zero strip (`${m#0}` so `0755 -> 755` while `4755 -> 4755`), and fall back to
  `python3 -c 'import os,stat,sys; print(f"{stat.S_IMODE(os.stat(sys.argv[1]).st_mode):o}")'`.
- **Applied in:** `units/push.d/40-ubuntu-antigravity.sh`, `harness/world.sh` (`assert_mode`),
  and `impl/test/bb_flux/ubuntu_units_test.clj` (`file-octal-mode`).
- **Graduated NFR:** `@item-06-005`, `@item-06-006` (`SR-29`, `SR-30`).

### Finding 2 — macOS `/var/folders` → `/private/var/folders` Temp Dir Canonicalization
- **Observed failure:** `babashka.fs/create-temp-dir` on macOS returns `/var/folders/...`,
  whereas `bb-flux.shell/resolve-opts` resolves `:home-dir` via `fs/real-path` to
  `/private/var/folders/...` for symlink-escape enforcement (`@item-02-011`). Tests comparing
  unresolved temp paths against `:paths` failed on macOS.
- **Fix:** Canonicalize temp roots via `fs/real-path` in test harnesses (`bootstrap_fleet_test.clj`,
  `reconciliation_core_test.clj`, `ubuntu_units_test.clj`) and via `python3` `os.path.realpath`
  for `WORLD_DIR` in `harness/world.sh`.
- **Graduated NFR:** `@item-06-006` (`SR-30`).

### Finding 3 — OpenSSH `sftp-server`, Homebrew ARM64 `bb`, `sha256sum`, and Bash 3.2 in `harness/`
- **Observed failures:**
  1. `sftp-server` lives at `/usr/lib/openssh/sftp-server` on Debian/Ubuntu but at
     `/usr/libexec/sftp-server` on macOS.
  2. Homebrew on Apple Silicon installs Babashka at `/opt/homebrew/bin/bb` (and Intel macOS at
     `/usr/local/bin/bb`), which was not searched when `BB_BIN` was unset or fell back to bare `"bb"`.
  3. macOS lacks GNU `sha256sum` by default (uses `shasum -a 256`).
  4. Stock macOS `/bin/bash` is 3.2 and rejects bash 4+ `${VAR@Q}` parameter transformations.
- **Fix:** Probe both `sftp-server` paths in `harness/world.sh`; search `PATH`,
  `/opt/homebrew/bin/bb`, `/usr/local/bin/bb`, and `~/.local/bin/bb` across `harness/world.sh`,
  `harness/verify.sh`, `world_harness_test.clj`, and `adversarial_probes_test.clj`; add a
  `sha256sum`/`shasum -a 256` fallback in `harness/world.sh` and `harness/check-docs.sh`; and
  replace `${VAR@Q}` with a bash 3.2+ / Python-safe `shq()` helper.
- **Graduated NFR:** `@item-06-006` (`SR-30`).

### Finding 4 — Ubuntu `ppa:ubuntuhandbook1/open-fprintd` Codename Fallback & Sleep Hooks
- **Observed issue:** On ThinkPad T480 running newer Ubuntu releases (e.g., `resolute` / 26.04),
  `ppa:ubuntuhandbook1/open-fprintd` may not yet publish a `Release` file for the newest codename,
  causing `apt-get update` to exit `100` even though `noble` packages install cleanly. Additionally,
  `open-fprintd-suspend.service` and `open-fprintd-resume.service` must be enabled when present so
  the Synaptics `06cb:009a` reader survives suspend/resume cycles.
- **Fix:** In `units/push.d/50-ubuntu-t480-fingerprint.sh`:
  - Gate on `lsusb -d 06cb:009a` (exit `2` SKIP when absent).
  - Add `ppa:ubuntuhandbook1/open-fprintd` with `--no-update`; if `apt-get update` fails,
    automatically rewrite matching `.sources` (DEB822 `Suites:`) or `.list` entries to `noble`
    and retry `apt-get update`.
  - Remove conflicting stock `fprintd`, install `open-fprintd`, `fprintd-clients`,
    `python3-validity`, `libpam-fprintd`.
  - Enable & start `python3-validity.service` and `open-fprintd.service`, and check/enable
    `open-fprintd-suspend.service` and `open-fprintd-resume.service` whenever those unit files exist.
  - Insert `auth    sufficient    pam_fprintd.so` before `@include common-auth` in `/etc/pam.d/sudo`.
- **Graduated NFR:** `@item-06-004` (`SR-29`).
