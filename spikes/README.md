# Technical Discovery (`spikes/`)

Per Löyly Discovery §7 (`loyly/docs/wow/discovery.md`) and owner directives in
[`raw/interviews/2026-12-06-owner-discovery-process-and-ots-risk.md`](../raw/interviews/2026-12-06-owner-discovery-process-and-ots-risk.md),
**Technical Discovery** is strictly separated from **User / Domain Discovery**:

- **User / Domain Discovery (stack-free, enforced by `harness/check-docs.sh`):**
  `raw/`, `docs/wiki/`, `docs/architecture/`, `docs/plan/`, and `specs/`.
- **Technical Discovery (stack-specific, disposable — this directory):**
  stack evaluations, tool comparisons, benchmarks, and runnable infrastructure
  proofs. Stack-free NFRs graduate back into `docs/plan/` and `specs/` without
  leaking tool or OS names across the firewall.

## Technical Discovery Artifacts

- [`stack-and-oss-eval.md`](stack-and-oss-eval.md) — Evaluation of `Brewfile`,
  `bb`, `clj`, `mise`, `chezmoi`, `nix-darwin`, `Ansible`, and GNU Stow against
  Slice 01 invariants and resolved `Q9` (*no sudo — sudo is manual*).
- [`oss-risk-analysis.md`](oss-risk-analysis.md) — Narrative open-source library
  and tool risk analysis covering supply chain, bus factor, breaking churn, `Q9`
  blast radius, license, and exit cost.
- [`ots-risk-policy.md`](ots-risk-policy.md),
  [`ots-risk-register.md`](ots-risk-register.md),
  [`ots-risk.schema.json`](ots-risk.schema.json),
  [`ots-risk-register.json`](ots-risk-register.json),
  [`ots-risk-register.edn`](ots-risk-register.edn), and
  [`validate-ots-risks.py`](validate-ots-risks.py) — Lean OTS risk policy
  (`RMP-OTS-001`) and `kind: risk` register (`RMF-OTS-001`) in Markdown, JSON,
  and idiomatic EDN inspired by structured risk registers and `scope-impact/rdm`
  (inspiration only, not formal regulatory compliance), validating 1-to-1
  EDN/JSON parity, verifying every control against real `@item-NN-NNN` scenarios
  in `docs/plan/*/spec.feature`, and warning loudly on `status: proposed`
  ratings.
- [`01-brewfile-and-reconcile-spike.py`](01-brewfile-and-reconcile-spike.py) —
  Executable spike proving (1) native vs. JVM cold-start floor for periodic
  ticks, (2) atomic status persistence + journaling inventory across partial
  failure and idempotent retry (`D4`), and (3) deterministic per-profile
  `Brewfile` generation with static `Q9` pre-flight refusal of elevated/`.pkg`
  entries.
- [`portability-and-dropin-units.md`](portability-and-dropin-units.md) —
  Kairos-inspired `units/{pull.d,push.d}` implementation notes and empirical
  macOS ARM64 (`jarvis`) + Ubuntu ThinkPad T480 portability findings (BSD `stat`
  setuid bits, `/private/var/folders` canonicalization, `sftp-server` and
  Homebrew `bb` discovery, bash 3.2 quoting, and `ppa:ubuntuhandbook1/open-fprintd`
  `resolute` → `noble` suite fallback).
