---
id: RMF-OTS-001
title: Lean OTS risk register (Technical Discovery)
kind: risk
status: proposed
risks:
  - id: RISK-OTS-001
    category: safety
    ots_id: OTS-01
    hazard: "Babashka (bb) single-maintainer bus factor or broken upstream GraalVM native-image release."
    situation: "A fresh workstation cannot obtain a working bb binary after an OS or GraalVM release change."
    harm: "Machine bootstrap is blocked until the reconciler runtime is swapped."
    severity: Minor
    probability: Unlikely
    controls: [item-01-002, item-01-003]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-002
    category: security
    stride: Elevation of privilege
    ots_id: OTS-03
    hazard: "Homebrew .pkg-installer casks invoke the OS installer and demand interactive sudo."
    situation: "An unattended background user-scope LaunchAgent runs brew bundle on a profile declaring a .pkg cask without a TTY."
    harm: "Violates Q9 unprivileged boundary and causes persistent failed reconciliation blocking remaining user-space resources."
    severity: Minor
    probability: Likely
    controls: [item-01-013]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-003
    category: safety
    ots_id: OTS-03
    hazard: "brew bundle cleanup --force operates globally across all Homebrew installs rather than reconciler-owned inventory."
    situation: "Unattended reconciliation uninstalls ad-hoc CLI tools installed interactively by the operator."
    harm: "Broken active development workflow and unexpected loss of local tooling."
    severity: Serious
    probability: Possible
    controls: [item-01-007]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-004
    category: security
    stride: Tampering
    ots_id: OTS-03
    linked: [RISK-OTS-005]
    hazard: "Third-party Homebrew taps execute arbitrary Ruby formulae/casks outside homebrew/core review."
    situation: "A compromised third-party tap or surprise package update runs malicious install code in user scope with access to SSH keys and developer tokens."
    harm: "Workstation credential compromise or malware execution."
    severity: Critical
    probability: Unlikely
    controls: [item-01-006, item-01-013]
    residual: {probability: Rare}
    acceptance:
      by: "PENDING: Fleet Owner"
      rationale: "ALARP for Apple Silicon bootstrap when restricted to official notarized homebrew/core + homebrew/cask, minimal allowlisted taps, --no-upgrade, and read-only deploy keys; monitored by reviewing Brewfile tap diffs and Homebrew advisories."
    status: proposed

  - id: RISK-OTS-005
    category: security
    stride: Tampering
    ots_id: OTS-03
    linked: [RISK-OTS-004]
    hazard: "Pinning unattended package convergence to --no-upgrade suppresses automatic security patches."
    situation: "Installed Homebrew Cellar binaries accumulate publicly known CVEs over months if the operator never runs manual upgrades."
    harm: "Exploitation of a known local CLI or library CVE during routine development."
    severity: Serious
    probability: Possible
    controls: [item-01-005]
    residual: {probability: Unlikely}
    acceptance:
      by: "PENDING: Fleet Owner"
      rationale: "ALARP trade-off: deterministic background ticks without mid-workday breaking upgrades, paired with periodic explicit manual brew outdated / brew upgrade runs."
    status: proposed

  - id: RISK-OTS-006
    category: security
    stride: Information disclosure
    ots_id: OTS-04
    hazard: "mise high release velocity (~211 releases/yr) and broad untrusted project auto-config surface (Oct-Nov 2026 trust/attestation/token-leak advisories)."
    situation: "An untrusted cloned repository manipulates PATH/shell args or leaks tokens, or rapid mise bootstrap pull schema churn breaks unattended fleet runs."
    harm: "Developer token exfiltration or fleet-wide broken background reconciliation."
    severity: Critical
    probability: Possible
    controls: [item-01-006, item-01-013]
    residual: {probability: Rare}
    acceptance:
      by: "PENDING: Fleet Owner"
      rationale: "Deferred out of core reconciler (isolated in bb reading only the operator's pinned repo); if adopted later strictly for dev runtimes, enforce mise.lock --locked and no unattended self-update."
    status: proposed

  - id: RISK-OTS-007
    category: security
    stride: Elevation of privilege
    ots_id: OTS-06
    hazard: "nix-darwin requires multi-user root /nix daemon and sudo darwin-rebuild switch."
    situation: "Automated bootstrap demands root privileges (violating Q9) and risks breaking across major macOS OS upgrades."
    harm: "Violation of unprivileged user-space boundary and broken workstation after OS upgrade."
    severity: Serious
    probability: Likely
    controls: [item-01-013]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-008
    category: security
    stride: Tampering
    ots_id: OTS-07
    hazard: "Unpinned '*' npm ranges in global-cli-tools/package.json or compromised npm releases installed by bun install."
    situation: "A newly bootstrapped workstation runs bun install against an unpinned global CLI manifest and pulls a compromised package release."
    harm: "Malicious JavaScript CLI code executes in user scope with access to local developer files."
    severity: Critical
    probability: Unlikely
    controls: [item-03-007, item-01-013]
    residual: {probability: Rare}
    acceptance:
      by: "PENDING: Fleet Owner"
      rationale: "ALARP with Bun's default untrusted lifecycle-script blocking, isolated home-contained bundle directory, SHA-256 manifest stamp avoiding repeated unattended installs, and optional bun.lock pinning."
    status: proposed

  - id: RISK-OTS-009
    category: security
    stride: Elevation of privilege
    ots_id: OTS-08
    hazard: "Loose SSH config permissions or accidental execution of remote sudo push during unattended background pull."
    situation: "Background reconciliation writes world-readable SSH config files (rejected by OpenSSH) or triggers remote sudo steps without interactive operator approval."
    harm: "Broken SSH connectivity or unauthorized unattended privilege escalation on a fleet host."
    severity: Serious
    probability: Possible
    controls: [item-03-003, item-03-009, item-03-010]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-010
    category: security
    stride: Information disclosure
    ots_id: OTS-08
    hazard: "Private Tailscale hostnames, usernames, or Keeper socket paths committed to git or written as raw <placeholder> tokens."
    situation: "An operator runs reconcile without configuring local vars.edn or commits private machine identifiers directly into state.edn."
    harm: "Exposure of private infrastructure metadata in git history or broken SSH/shell configuration."
    severity: Minor
    probability: Possible
    controls: [item-03-001, item-03-002]
    residual: {probability: Rare}
    status: proposed

  - id: RISK-OTS-011
    category: security
    stride: Elevation of privilege
    ots_id: OTS-09
    hazard: "Arbitrary shell :cmd resource in automated pull invokes sudo or destructive elevation."
    situation: "An operator copies a privileged pmset or system service command into automated :resources instead of :manual."
    harm: "Violation of the unprivileged pull boundary (Q9) during background LaunchAgent runs."
    severity: Serious
    probability: Possible
    controls: [item-03-008, item-01-013]
    residual: {probability: Rare}
    status: proposed
---

# Lean OTS Risk Register (`RMF-OTS-001`)

**Inspiration only** (not a formal regulatory filing): structured after
[`scope-impact/rdm`](https://github.com/scope-impact/rdm/blob/main/docs/use/risk-register.md)
(`kind: risk`, frontmatter evaluated against [`ots-risk-policy.md`](ots-risk-policy.md)
`RMP-OTS-001`, with every control referencing a real `@item-NN-NNN` scenario in
`docs/plan/*/spec.feature`).

- **All ratings are `status: proposed`** until reviewed and approved by the Fleet
  Owner (per `scope-impact/rdm`: agent-authored ratings are never silently
  treated as approved).
- **JSON twin:** [`ots-risk-register.json`](ots-risk-register.json) validated
  against [`ots-risk.schema.json`](ots-risk.schema.json) by
  [`validate-ots-risks.py`](validate-ots-risks.py).
