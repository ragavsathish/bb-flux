# Fleet Identity and Machine Profiles

Grounded in [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md)
(Excerpts 1 and 2). Rules are tagged **U** (universal domain invariant) or **S**
(site/machine-specific configuration policy).

---

## 1. Consistent Canonical Fleet Identifier

1. **[U] Single name across operational surfaces:** Whatever canonical fleet
   name the operator chooses must match consistently across every local and
   background operational surface on each machine:
   - the local working copy directory of the desired-state repository,
   - the dedicated machine authentication key used to pull desired state,
   - the local reconciliation state directory, and
   - the background scheduler job label
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 1;
   see open hotspot `Q1` in
   [problem-statements-and-tensions.md](problem-statements-and-tensions.md)).
2. **[U] Tool-neutral longevity:** Fleet naming and domain boundaries should age
   gracefully as machines are added—including additional workstations or a
   second operating system family—without coupling the repository's purpose to a
   single machine role or transient tool
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 1).

---

## 2. Machine Profiles & Resource Selection

1. **[U] Profile-scoped resource filtering:** Every declared resource in the
   Desired State Catalog specifies the set of machine profiles to which it
   applies. During reconciliation, a machine detects its active profile and
   evaluates only resources whose profile set contains that active profile
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
2. **[S] Multi-machine fleet:** The operator manages multiple personal machines
   (such as a primary portable workstation and a secondary always-on compact
   host) from one shared Desired State Catalog and expects to inspect status
   locally or remotely across any machine in the fleet
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpts 1–2).
3. **[S] Future fleet expansion:** Adding a third machine or a machine running a
   different operating system family must fit the profile model without
   restructuring the core reconciliation loop (see open hotspot `Q4` in
   [problem-statements-and-tensions.md](problem-statements-and-tensions.md))
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 1).
