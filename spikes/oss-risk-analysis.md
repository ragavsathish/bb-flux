# Technical Discovery: Open-Source Library & Tool Risk Analysis

- **Löyly Phase:** Phase 0 — **Technical Discovery** (strictly under `spikes/`, outside the stack-free User/Domain Discovery firewall)
- **Companion docs:** [`stack-and-oss-eval.md`](stack-and-oss-eval.md) · Machine-validated lean OTS risk artifacts (inspired by `scope-impact/rdm`, inspiration only): [`ots-risk-policy.md`](ots-risk-policy.md), [`ots-risk-register.md`](ots-risk-register.md), [`ots-risk.schema.json`](ots-risk.schema.json), [`ots-risk-register.json`](ots-risk-register.json), [`validate-ots-risks.py`](validate-ots-risks.py)
- **Risk lens:** Evaluated for a personal multi-Mac (and future Linux) idempotent bootstrap & continuous reconciler under resolved **`Q9` ("No sudo — sudo is manual")**.

---

## 1. Executive Risk Summary

| Tool / Library | License | Bus Factor / Governance | Supply-Chain & Security Risk | Breaking-Churn Risk | `Q9` / Blast-Radius Risk | Exit / Lock-In Cost | Overall Risk |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Babashka (`bb`)** *(built-ins only)* | EPL-1.0 | **Medium** (lead: Michiel Borkent / `borkdude`, strong community) | **Low** (zero 3rd-party runtime deps when using built-ins; no auto-loaded repo configs) | **Low** (stable Clojure/EDN core) | **Low** (unprivileged user-space binary; pure core testable offline) | **Very Low** (pure Clojure core runs on JVM `clj` with zero rewrite) | **Low** |
| **Clojure CLI (`clj`)** *(fallback/test)* | EPL-1.0 | **Low** (Cognitect / Nubank core team, 15+ yr stability) | **Low** (standard Maven/Git SHA deps) | **Very Low** (strong backward compatibility) | **Low** (unprivileged, but heavy JVM/JDK bootstrap) | **Very Low** | **Low** *(fallback)* |
| **Homebrew + `Brewfile`** | BSD-2-Clause | **Low** (Homebrew PLC, broad maintainer org) | **Medium** (3rd-party taps execute arbitrary Ruby; `:no_check` casks; fake-site phishing; stale Cellar CVEs under `--no-upgrade`) | **Low–Medium** (Intel Macs Tier 3 in Sept 2026, EOL Sept 2027; unsigned casks removed Sept 2026) | **Medium** (`.pkg` casks demand `sudo`; global `cleanup --force` can remove ad-hoc installs) | **Low** (plain declarative package list) | **Medium (manageable)** |
| **`mise` + `mise bootstrap`** | MIT | **Medium–High** (primarily led by `jdx`, ~211 releases/yr) | **Medium–High** (multiple Oct–Nov 2026 advisories on untrusted configs, token exfiltration, and attestation/cosign checks) | **High** (`bootstrap` GA July 2026; `pull` landed Nov 2026; `ubi` backend removed Nov 2026) | **Medium** (broad shell-hook & auto-config surface if used globally) | **Medium** (TOML schema + mise-specific bootstrap hooks) | **Medium–High** *(for core reconciler)*; **Medium** *(scoped runtime manager)* |
| **`chezmoi`** | MIT | **Medium** (lead: Tom Payne / `twpayne`) | **Low** (single static Go binary, mature) | **Low** | **Low–Medium** (`run_onchange_` scripts execute arbitrary shell) | **Medium** (Go templates + naming conventions) | **Low–Medium** |
| **`nix-darwin` + `home-manager`** | MIT | **Low–Medium** (large community, complex governance) | **Low** (pinned flake hashes) | **High** (macOS major updates frequently break activation/volume mounts) | **High — Fails `Q9`** (requires root `/nix` daemon & `sudo` for `darwin-rebuild switch`) | **High** (Nix language + store layout) | **High (rejected)** |
| **`Ansible`** | GPL-3.0 | **Low** (Red Hat backed) | **Medium** (Python + Galaxy collection sprawl) | **Low–Medium** | **Low** (with `become: false`), high operational complexity | **Medium** (YAML playbooks) | **Medium (rejected)** |

---

## 2. Deep-Dive Risks & Mitigations by Candidate

### 2.1 Babashka (`bb`) — Core Reconciler Runtime
- **R-BB-1 — Single-maintainer bus factor & GraalVM Native Image dependency:**
  - *Risk:* Michiel Borkent (`borkdude`) is the primary maintainer, and releases depend on GraalVM Native Image builds across macOS/Linux CI runners.
  - *Mitigation:* Keep the functional core (`decide`, `evolve`, profile filter, inventory diff) in plain portable Clojure with **zero** Babashka-only dependencies in core namespaces. If `bb` ever stalled, the exact same core runs on JVM `clj` (or compiles cleanly under another runtime) with zero domain rewrite.
- **R-BB-2 — Third-party Clojure dependency / pod supply-chain bloat:**
  - *Risk:* Pulling external deps via `bb.edn` `:deps` or external pods introduces network fetches during unattended runs and third-party code risk.
  - *Mitigation:* Restrict Slice 01/02 runtime strictly to **Babashka built-in namespaces** (`clojure.edn`, `clojure.string`, `babashka.fs`, `babashka.process`, `clojure.test`). Zero external runtime `:deps` or pods required.
- **R-BB-3 — SCI interpreter limitations:**
  - *Risk:* Babashka's SCI interpreter cannot dynamically define new JVM classes implementing arbitrary Java interfaces (`deftype`/`defrecord`).
  - *Mitigation:* Irrelevant to a file/process reconciler; verified via pure maps/sets/vectors + `babashka.fs` / `babashka.process`.

### 2.2 Homebrew & `Brewfile` (`brew bundle`) — Delegated Package Layer
- **R-BREW-1 — Third-party tap arbitrary Ruby execution:**
  - *Risk:* Every `tap "owner/repo"` runs third-party Ruby formulae/casks outside `homebrew/core` review.
  - *Mitigation:* Allowlist taps explicitly in desired state (prefer official `homebrew/core` and `homebrew/cask` — note `babashka` is available in `borkdude/brew`, or can be installed as a checksum-verified release binary). Leverage Homebrew 6.0's tap-trust controls.
- **R-BREW-2 — `.pkg` casks violating `Q9` ("No sudo — sudo is manual"):**
  - *Risk:* Unlike formulae and drag-to-`/Applications` `.app` casks, `.pkg`-based casks invoke macOS `installer` and prompt for `sudo`, causing unattended LaunchAgent runs to fail or hang.
  - *Mitigation:* Tag elevated/installer casks as manual-only (separate `Brewfile.manual` or `:requires-elevation true`), and enforce a **pre-flight refusal** in automated reconciliation (proven in [`01-brewfile-and-reconcile-spike.py`](01-brewfile-and-reconcile-spike.py) and `@item-01-013`).
- **R-BREW-3 — Global `brew bundle cleanup --force` blast radius:**
  - *Risk:* `brew bundle cleanup --force` uninstalls *any* Homebrew package not listed in the Brewfile, including ad-hoc tools installed interactively.
  - *Mitigation:* Never invoke `cleanup --force` in unattended reconciliation; run `brew bundle --no-upgrade` (additive presence check) and surface undeclared packages as advisory output only.
- **R-BREW-4 — Stale Cellar CVEs when running `--no-upgrade`:**
  - *Risk:* Pinning `--no-upgrade` in background ticks prevents surprise workday breakage, but leaves installed binaries unpatched if never upgraded.
  - *Mitigation:* Pair unattended `--no-upgrade` convergence with an explicit operator-triggered weekly/monthly maintenance command (e.g., manual `brew outdated` / `brew upgrade`).
- **R-BREW-5 — Unsigned cask removals & Intel macOS EOL:**
  - *Risk:* Since September 2026, Homebrew removed unsigned/unnotarized casks from `homebrew/cask` and moved Intel Macs to Tier 3 (full Intel EOL planned September 2027).
  - *Mitigation:* Target Apple Silicon Macs (Tier 1) and keep any unsigned/manual apps outside automated `Brewfile` convergence.
- **R-BREW-6 — Installer phishing during fresh-Mac manual bootstrap:**
  - *Risk:* Fake Homebrew sites (e.g., clipboard-hijacking malware campaigns) target developers copying install one-liners on fresh Macs.
  - *Mitigation:* Record the canonical verified install instructions in our own repository runbook; never search-engine copy an installer command.

### 2.3 `mise` & `mise bootstrap` — Alternative Orchestrator / Runtime Manager
- **R-MISE-1 — Rapid release & breaking-change churn:**
  - *Risk:* `jdx/mise` ships ~200+ releases/year (~every 1.7 days). `mise bootstrap` only reached GA in July 2026 (`v2026.7.4`), `bootstrap pull` landed in November 2026 (`v2026.11.16`), and backends are actively deprecated/removed (`ubi` removed in `v2026.11.15`).
  - *Mitigation:* Avoid coupling the core fleet control loop to fast-moving `mise bootstrap` schemas until they stabilize. If adopting `mise` for language runtimes, pin tool versions via `mise.lock` + `--locked` and disable unattended self-updates.
- **R-MISE-2 — Untrusted-config & token-exfiltration attack surface:**
  - *Risk:* In Oct–Nov 2026, `jdx/mise` published multiple security advisories (`GHSA-43hx-4j66-v486`, `GHSA-r9rm-ppfv-c993`, `GHSA-fh4m-2w73-96r9`, `CVE-2026-55448` follow-ups) involving untrusted repo configs prepending `PATH`, shell-arg injection, attestation/cosign verification gaps, and `GITHUB_TOKEN` leakage. While maintainers patched them rapidly, shell-hook auto-loading across cloned repos widens attack surface compared to a dedicated reconciler that only reads your own pinned repo.
  - *Mitigation:* Keep the fleet reconciler (`bb`) completely isolated from arbitrary project directories—reading **only** the operator's single authenticated desired-state repository. If using `mise` for dev runtimes, keep strict trust prompts on and run `mise audit` periodically.

### 2.4 Cross-Cutting Supply-Chain Controls (Regardless of Stack Choice)
1. **Read-only deploy key (`Q1`):** The per-machine deploy key for pulling the desired-state repo should be **read-only** so a compromised workstation cannot push malicious desired state to the rest of the fleet.
2. **Signed commits / protected `main`:** Protect the desired-state repository's `main` branch (or require signed commits) because every machine in the fleet executes whatever lands on `main`.
3. **Fast-forward-only pulls (`--ff-only`):** Prevents silent history rewrites or merge commits on managed hosts (`@item-01-006`).
4. **Zero-`sudo` blast-radius containment (`Q9`):** Running strictly as an unprivileged user ensures no bug or upstream package regression can silently modify system partitions, `/etc`, or root LaunchDaemons.

---

## 3. Risk-Weighted Recommendation

- **Lowest total risk:** **`bb` (built-ins only) + EDN catalog + generated per-profile `Brewfile` (`--no-upgrade`, unprivileged formulae & `.app` casks only, manual `.pkg` list)**.
  - Keeps **zero external runtime libraries** in the reconciler itself (minimizing supply-chain and churn risk), gives a **zero-rewrite escape hatch** to `clj`, enforces **`Q9`** structurally, and limits Homebrew's blast radius to non-upgrading, non-destructive user-space installs.
- **When to add `mise`:** Only as an optional, locked (`mise.lock --locked`) language-runtime manager for dev projects or Linux parity—not as an auto-updating unattended fleet controller while `mise bootstrap` is still rapidly hardening.
