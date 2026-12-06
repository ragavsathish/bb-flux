# bb-flux

Idempotent machine bootstrap and continuous declarative fleet reconciler —
structured with **Löyly Modules A (Discovery) + B (Executable Slice Specs)**
with strict separation between **User / Domain Discovery** and **Technical
Discovery**.

## 1. User / Domain Discovery & Specs (Stack-Free)

Enforced stack-free by [`harness/check-docs.sh`](harness/check-docs.sh):

- [`raw/README.md`](raw/README.md) — Append-only, unmodified source evidence
  hashed in [`raw/SHA256SUMS`](raw/SHA256SUMS).
- [`docs/wiki/index.md`](docs/wiki/index.md) — Stack-free domain wiki distilled
  from `raw/` (universal vs. site-specific rules, requirements `UR-01`–`UR-08`
  / `SR-01`–`SR-15`, and hotspots `Q1`–`Q9`).
- [`docs/architecture/event-storming.md`](docs/architecture/event-storming.md),
  [`docs/architecture/event-model.md`](docs/architecture/event-model.md), and
  [`docs/architecture/c4-architecture.md`](docs/architecture/c4-architecture.md)
  — Stack-free Event Storming, Process-Level Event Model, and C1–C3 C4 views.
- [`specs/reconciliation-core.allium`](specs/reconciliation-core.allium) and
  [`specs/bootstrap-fleet.allium`](specs/bootstrap-fleet.allium) — Open-standard
  Allium 3 behavioral models for Slices 01 & 02.
- [`docs/plan/01-reconciliation-core/`](docs/plan/01-reconciliation-core/plan.md)
  — Slice 01 (`ready-for-development`): `plan.md`, `decisions.md` (`D1`–`D7`),
  `spec.feature` (`@item-01-001`–`@item-01-018`), and tickets.
- [`docs/plan/02-bootstrap-enrollment-and-fleet/`](docs/plan/02-bootstrap-enrollment-and-fleet/plan.md)
  — Slice 02 (`ready-for-development`): `plan.md`, `decisions.md`
  (`D2-1`–`D2-5`), `spec.feature` (`@item-02-001`–`@item-02-008`).

## 2. Technical Discovery (Stack-Specific, Disposable)

Strictly outside the domain firewall under [`spikes/`](spikes/README.md):

- [`spikes/stack-and-oss-eval.md`](spikes/stack-and-oss-eval.md) — Stack &
  open-source comparison (`Brewfile`, `bb`, `clj`, `mise`, `chezmoi`,
  `nix-darwin`, `Ansible`, GNU Stow).
- [`spikes/oss-risk-analysis.md`](spikes/oss-risk-analysis.md) — Open-source
  supply-chain, bus-factor, churn, license, and `Q9` blast-radius risk analysis.
- [`spikes/ots-risk-policy.md`](spikes/ots-risk-policy.md),
  [`spikes/ots-risk-register.md`](spikes/ots-risk-register.md),
  [`spikes/ots-risk.schema.json`](spikes/ots-risk.schema.json),
  [`spikes/ots-risk-register.json`](spikes/ots-risk-register.json),
  [`spikes/ots-risk-register.edn`](spikes/ots-risk-register.edn), and
  [`spikes/validate-ots-risks.py`](spikes/validate-ots-risks.py) — Lean OTS
  risk policy, register (Markdown + JSON + EDN), JSON Schema, and parity
  validator inspired by structured risk registers and `scope-impact/rdm`
  (inspiration only).
- [`spikes/01-brewfile-and-reconcile-spike.py`](spikes/01-brewfile-and-reconcile-spike.py)
  — Runnable spike proving startup floors, atomic journaling inventory, and
  deterministic `Brewfile` generation with `Q9` pre-flight elevation refusal.

## 3. Slices 01 + 02 Implementation (`impl/` — Disposable Build Product)

- [`impl/src/bb_flux/core.clj`](impl/src/bb_flux/core.clj) — Pure portable
  Clojure functional core + declarative DSL (`catalog`, `hosts`, `profile`,
  `file`, `tap`, `pkg`, `cask`; `bb` and JVM `clj` compatible, zero external
  deps).
- [`impl/src/bb_flux/shell.clj`](impl/src/bb_flux/shell.clj) — Unprivileged
  Babashka imperative shell (built-ins only: single-flight lock, non-mutating
  check sync, atomic writes, idempotent `enroll`, additive `--no-upgrade`
  `Brewfile` adapter, and `manual` checklist).
- [`impl/bb.edn`](impl/bb.edn) — CLI tasks (`reconcile`, `check`, `status`,
  `suspend`, `resume`, `enroll`, `manual`, `test`).
- [`impl/test/bb_flux/reconciliation_core_test.clj`](impl/test/bb_flux/reconciliation_core_test.clj)
  & [`impl/test/bb_flux/bootstrap_fleet_test.clj`](impl/test/bb_flux/bootstrap_fleet_test.clj)
  — 1-to-1 acceptance tests covering all 26 scenarios (`@item-01-001`–`018` and
  `@item-02-001`–`008`).

## Verify Everything Offline

```sh
./harness/verify.sh
```