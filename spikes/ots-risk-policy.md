---
id: RMP-OTS-001
title: Lean OTS risk acceptability policy (Technical Discovery)
status: proposed
risk_policy:
  severities: [Critical, Serious, Minor, Negligible]
  probabilities: [Rare, Unlikely, Possible, Likely]
  levels:
    Critical: [Medium, High, High, Block]
    Serious: [Low, Medium, High, High]
    Minor: [Low, Low, Medium, Medium]
    Negligible: [Low, Low, Low, Low]
  acceptability:
    Low: acceptable
    Medium: justify
    High: justify
    Block: unacceptable
---

# Lean OTS Risk Acceptability Policy (`RMP-OTS-001`)

**Inspiration only** (not a formal regulatory filing): inspired by structured
software risk registers and
[`scope-impact/rdm`](https://github.com/scope-impact/rdm/blob/main/docs/use/risk-register.md)
(`risk.allium`) for **Technical Discovery** evaluation of off-the-shelf (OTS)
tools.

- **`status: proposed`:** Authored during Technical Discovery; becomes
  `status: approved` only after explicit Fleet Owner sign-off.
- **Matrix semantics:** Levels are evaluated from `risk_policy` rather than
  typed freehand. `justify` requires an explicit `acceptance` block naming `by`
  and `rationale` (why further reduction is not reasonably practicable and what
  monitors it). `Block` is unacceptable for any accepted OTS dependency.
