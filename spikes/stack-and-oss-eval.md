# Technical Discovery: `Brewfile`, `clj`, `bb`, and Alternatives

- **Löyly Phase:** Phase 0 — **Technical Discovery** (§7 of `loyly/docs/wow/discovery.md`)
- **Firewall status:** Strictly separated from **User / Domain Discovery** (`raw/`, `docs/wiki/`, `docs/architecture/`, `docs/plan/`, `specs/`). All stack-specific evaluation and disposable proofs live here under [`spikes/`](README.md).
- **Evaluated against:**
  - Slice 01 invariants ([`docs/plan/01-reconciliation-core/spec.feature`](../docs/plan/01-reconciliation-core/spec.feature), [`decisions.md`](../docs/plan/01-reconciliation-core/decisions.md))
  - Resolved `Q9`: **strictly unprivileged user-space execution ("No sudo — sudo is manual")**
  - Strict idempotency across initial machine bootstrap and steady-state ticks (`UR-07`, `SR-13`, `SR-14`)
  - Low-friction fresh-machine bootstrap and long-term aging across multiple Macs and future Linux hosts (`UR-06`)

---

## 1. Candidate Comparison Matrix

### A. Control Loop & Bootstrap Orchestrator

| Candidate | Cold Start / Tick Overhead | Zero-State Bootstrap Footprint | Unprivileged (`Q9`) Fit | Flux-Style Control Loop (`status`, `rev` cache, `suspend`, orphan prune) | Cross-OS (macOS + Linux) | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Babashka (`bb`) + EDN** | **~20–30 ms** (GraalVM native binary, ~30 MB RSS) | Single native binary (`brew install borkdude/brew/babashka` or static tarball); **no JDK required** | **Native fit** — pure user-space, runs cleanly under per-user `launchd` LaunchAgent / `systemd --user` | **Exact fit** — pure Clojure `decide`/`evolve` core, native `clojure.edn`, `babashka.fs`, `babashka.process`, `bb.edn` tasks, exact journaling inventory (`D4`) | **Yes** (single codebase macOS + Linux) | **Recommended primary runtime** |
| **Clojure CLI (`clj` / JVM)** | **~1.2–2.5 s** (JVM boot + `clojure.core` load, ~150–300 MB RSS) | Heavy chicken-and-egg: requires JDK + `clojure` CLI installed before first reconcile | Runs unprivileged, but noisy/heavy on frequent background ticks | Full Clojure/EDN expressiveness, identical pure core to `bb` | **Yes** | **Rejected for runtime; keep pure core `.cljc`-compatible** so `clj` can optionally run tests/REPL |
| **`mise` (`mise bootstrap` + `pull`, GA 2026)** | **~15–30 ms** (single Rust binary) | Single static binary (`~/.local/bin/mise`), zero runtime prerequisites | **Strong fit** — user-space `files`, `packages`, `macos-app`, `settings`, `launchd.agents`, `pull`, `remote status` | **Partial / opinionated** — has `mise bootstrap pull` + dry-run, but uses TOML and `mise`'s own state model (no custom `status.edn`, `suspend`/`resume`, or journaling-inventory semantics) | **Yes** (`brew`, `apt`, `dnf`, `winget`, `systemd-units`) | **Best off-the-shelf alternative** (if preferring configuration over owning a reconciler) — or **complementary tool-version manager** |
| **`chezmoi` + scripts** | **~15–40 ms** (single Go binary) | Single static binary | **Strong fit** — user-space dotfiles + secret managers (`1Password`, `Bitwarden`, `age`) | **Partial** — strong dotfile diff/apply/`remove_` pruning, but Flux-style revision status, suspend/resume, and structured convergence require fragile `run_onchange_` shell hooks | **Yes** | **Alternative for dotfile-heavy / secrets-heavy fleets**; weaker control-loop semantics |
| **`nix-darwin` + `home-manager`** | Seconds to minutes (eval + realization) | Heavy: `/nix` volume, multi-user daemon, Flakes learning curve | **Fails `Q9`** — multi-user `/nix` install and `darwin-rebuild switch` require `sudo`/root; still delegates GUI apps to Homebrew casks | Hermetic generations + atomic rollback, but overkill for personal unprivileged bootstrap | **Yes** (NixOS / `home-manager`) | **Rejected** (violates `Q9` + high maintenance tax) |
| **Ansible (`ansible-pull`)** | **~2–5 s** (Python + collection loading) | Heavy: Python + `ansible-core` + collections on fresh Mac | Unprivileged possible with `become: false` | No native managed-file orphan pruning without custom inventory; verbose YAML/Jinja | **Yes** | **Rejected** (heavy bootstrap + no native orphan inventory) |
| **GNU Stow / `dotbot` / shell scripts** | **~5–20 ms** | Near-zero | Unprivileged | **None** — no revision cache, durable status, suspend/resume, or orphan pruning when entries are deleted | **Yes** | **Rejected** (lacks core Flux primitives) |

---

### B. Package Layer (`Brewfile` vs. Alternatives)

| Candidate | Scope Covered | Idempotency & Check Mode | Pruning (`cleanup`) | `Q9` Unprivileged Caveats | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`Brewfile` (`brew bundle`, Homebrew 6.0)** | `tap`, `brew` formulae, `cask` GUI apps, plus `--vscode`, `--go`, `--cargo`, `--uv`, `--npm`, `--krew`, `--flatpak` (Linux) | `brew bundle check --no-upgrade --file=...` exits 0 when satisfied; `brew bundle install --no-upgrade` is idempotent | `brew bundle cleanup --file=...` (dry-run by default; `--force` uninstalls undeclared items) — **caution:** global across all Homebrew installs, not just reconciler-owned ones! | **Critical `Q9` hazard:** Homebrew formulae and drag-to-`/Applications` `.app` casks are 100% unprivileged (`brew` refuses `sudo`), **but `.pkg`-installer casks invoke macOS `installer` and require `sudo`!** Also, initial Homebrew install into `/opt/homebrew` on a brand-new Mac is a one-time manual `sudo` step. | **Recommended delegated package adapter** (generated per-profile from EDN, `--no-upgrade` by default, `.pkg` casks isolated to a manual checklist) |
| **Direct `brew install` per item in `bb`** | Formulae + casks | Must query `brew list --formula` / `brew list --cask` and diff manually | Can track reconciler-owned packages in `status.edn` (safer than global `brew bundle cleanup`) | Same `.pkg` cask `sudo` hazard; slower than a single `brew bundle` invocation when installing many items | **Viable**, but duplicates `brew bundle`'s manifest/check/tap/cask logic |
| **`mise` (`mise.toml`)** | Language runtimes (`java`, `node`, `python`, `go`, `rust`, `bb`), CLI tools (`aqua`/`ubi`/`github` backends), plus `mise bootstrap packages` | Fully idempotent, user-local (`~/.local/share/mise`) | Removes unused versions/shims cleanly | **Zero `sudo`** even on fresh Mac (`~/.local/bin/mise` needs no `/opt/homebrew` chown!) | **Strong complement to `Brewfile`** for language runtimes & cross-OS CLI binaries (works identically on Linux without Homebrew) |

---

## 2. Key Technical Risks & Findings

### Risk 1 — `clj` (JVM) vs. `bb` (Babashka) for Periodic Background Ticks
- Measured locally in [`spikes/01-brewfile-and-reconcile-spike.py`](01-brewfile-and-reconcile-spike.py):
  - Native binary floor: **~2 ms**; `git rev-parse --short HEAD`: **~4 ms**; bare `java -version`: **~60 ms** (and real `clj` adds **~1–2 s** loading `clojure.core` + tools.deps classpath resolution).
  - Babashka (`bb`, GraalVM Native Image) starts in **~20–30 ms**, needs **no JDK** on a fresh machine, and ships `clojure.edn`, `babashka.fs`, `babashka.process`, and `bb.edn` tasks out of the box.
- **Design win:** Keep the pure Reconciliation Control core (`decide`/`evolve`, inventory diff, profile filter) in plain Clojure with zero Babashka-only calls in the core namespace. That way `bb` executes in ~25 ms on every `launchd` tick, while the pure core also runs untouched under JVM `clj` if ever needed.

### Risk 2 — `Brewfile` + `Q9` ("No sudo — sudo is manual")
Three real-world macOS traps surfaced by this technical discovery:
1. **Fresh-Mac Homebrew install requires one-time manual `sudo`** to create `/opt/homebrew` owned by your user. Per `Q9`, that stays a documented 1-line manual prerequisite before unprivileged `bb` bootstrap takes over (or use `~/.local/bin/mise` + user-local `bb` for zero-sudo bootstrap).
2. **`.pkg`-based Homebrew casks silently demand `sudo`** during `brew bundle install` and will fail/hang in an unattended LaunchAgent. **Mitigation:** Tag any elevated/interactive cask as `:manual-only true` (or separate `Brewfile.manual`) so automated reconciliation **refuses** elevated declarations (`@item-01-013`) and only generates/applies unprivileged formulae & `.app` casks.
3. **`brew bundle cleanup --force` is global, not inventory-scoped:** Unlike our managed-file `:inventory` in `status.edn`, `brew bundle cleanup` will uninstall packages you installed ad-hoc with `brew install foo`. **Mitigation:** Never run `brew bundle cleanup --force` automatically in unattended mode; either keep packages additive-only (with `brew bundle cleanup` dry-run reporting only) or track reconciler-owned packages explicitly in `:inventory`.
4. **Unexpected upgrades break determinism:** Always invoke `brew bundle --no-upgrade` (or `HOMEBREW_BUNDLE_NO_UPGRADE=1`) during reconciliation so a background tick converges declared presence without surprise mid-workday breaking upgrades.

### Risk 3 — Partial Failure & Atomic `status.edn` Persistence (`D4` / `@item-01-012`)
- Proven in [`spikes/01-brewfile-and-reconcile-spike.py`](01-brewfile-and-reconcile-spike.py):
  - Writing `status.edn` via temp-file + atomic `rename` prevents truncated/corrupted status if a LaunchAgent run is killed mid-write (`SIGKILL`/sleep).
  - Journaling each newly written managed file into `:inventory` immediately after writing it guarantees that even if resource #2 fails, resource #1 is tracked and can still be pruned if later removed from desired state.

---

## 3. Recommended Architecture Options for Owner Sign-Off

| Option | Stack | Best If… |
| :--- | :--- | :--- |
| **Option 1 (Recommended): `bb` + EDN + Generated per-profile `Brewfile`** | **Babashka (`bb`)** owns the Flux-style control loop, `status.edn`, managed files, orphan pruning, `suspend`/`resume`, and `check` mode; generates a profile-filtered `Brewfile` and delegates unprivileged packages to `brew bundle --no-upgrade` (optional `mise` for language runtimes). | You want to **own** the small Clojure/EDN functional core, follow Löyly specs/cycles directly, keep ~25 ms startup with zero JVM prerequisite, and reuse Homebrew's mature Mac package ecosystem. |
| **Option 2: `bb` + EDN + `mise` (plus `Brewfile` only for Mac `.app` casks)** | Same `bb` control loop, but CLI tools & runtimes live in `mise.toml` (works identically on macOS + Linux with zero `sudo` even on fresh hosts), and `Brewfile` only covers macOS `.app` casks. | You strongly prioritize **cross-OS (Mac + Linux)** parity and minimal Homebrew footprint. |
| **Option 3: Adopt `mise bootstrap` + `mise bootstrap pull` outright** | Replace custom `bb` reconciler with `mise` (Rust/TOML) native bootstrap + pull loop. | You prefer configuring an off-the-shelf tool over building/owning a Clojure reconciler and don't need custom Flux-style `status.edn` / `suspend` / `resume` / Löyly clean-room specs. |

---

## 4. Executable Spike Proof

Run the disposable technical discovery spike:

```sh
python3 spikes/01-brewfile-and-reconcile-spike.py
```

Verified outcomes from the spike:
1. Cold-start latency floor comparison (`native` vs `git` vs `python3` vs `java` JVM floor).
2. Atomic status persistence + incremental journaling inventory surviving mid-run failure and converging idempotently on retry (`apply(apply(state)) == apply(state)`).
3. Deterministic per-profile `Brewfile` generation with static pre-flight `Q9` refusal of elevated/`.pkg` entries before any disk mutation.

---

## 5. Candidate Constraints to Graduate Back into Specs (Stack-Free)

If Option 1 or 2 is chosen, the following **stack-free** constraints can graduate into Slice 02 (`docs/plan/02-bootstrap-enrollment-and-fleet/`):
- **Non-upgrading package convergence by default:** Unattended reconciliation ensures declared packages are present without triggering surprise minor/major upgrades mid-workday.
- **No global package removal:** Package convergence never removes ad-hoc operator-installed packages outside reconciler-tracked inventory.
- **Pre-flight elevation validation:** Elevated/manual-only package entries are rejected before any resource mutation begins, and surfaced cleanly in a manual checklist.
- **Atomic status writes:** Status persistence uses atomic replace semantics so abrupt termination never corrupts the status record.
