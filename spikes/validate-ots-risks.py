#!/usr/bin/env python3
"""
Lean OTS Risk Validator (Technical Discovery — inspired by scope-impact/rdm).
Inspired by the mechanics of scope-impact/rdm (.pi/spec/risk/allium/risk.allium
and docs/use/risk-register.md) — inspiration only, not a formal compliance gate:
  1. Single declared risk_policy; levels are evaluated from policy (never typed freehand)
  2. Every control in `controls:` MUST match a real stamped `@item-NN-NNN` scenario
     in docs/plan/*/spec.feature (@guarantee MalformedRegisterBlocks)
  3. Security risks declare a valid STRIDE category; linked risk IDs resolve cleanly
  4. Residual severity defaults to initial severity; residual probability cannot increase
  5. Acceptability lookup:
     - `acceptable` -> passes
     - `justify`    -> requires `acceptance.by` and `acceptance.rationale`
     - `unacceptable` -> blocks
  6. `status: proposed` on policy or any risk is reported loudly as a warning (never silent)
  7. Markdown frontmatter twin (ots-risk-policy.md + ots-risk-register.md) stays in sync
"""

import json
import re
import sys
from pathlib import Path

SPIKES = Path(__file__).resolve().parent
REPO = SPIKES.parent
SCHEMA_PATH = SPIKES / "ots-risk.schema.json"
REG_PATH = SPIKES / "ots-risk-register.json"
EDN_PATH = SPIKES / "ots-risk-register.edn"
POLICY_MD = SPIKES / "ots-risk-policy.md"
REG_MD = SPIKES / "ots-risk-register.md"

VALID_STRIDE = {
    "Spoofing",
    "Tampering",
    "Repudiation",
    "Information disclosure",
    "Denial of service",
    "Elevation of privilege",
}

EDN_TOKEN_RE = re.compile(
    r';[^\n]*'
    r'|"(?:\\.|[^"\\])*"'
    r'|[\{\}\[\]]'
    r'|:[a-zA-Z0-9._/?*+-]+'
    r'|[^\s,\{\}\[\]"]+'
)


def parse_edn(text: str):
    tokens = [t for t in EDN_TOKEN_RE.findall(text) if not t.startswith(";")]
    pos = 0

    def read_form():
        nonlocal pos
        tok = tokens[pos]
        pos += 1
        if tok == "{":
            m = {}
            while tokens[pos] != "}":
                k = read_form()
                v = read_form()
                m[k] = v
            pos += 1
            return m
        if tok == "[":
            arr = []
            while tokens[pos] != "]":
                arr.append(read_form())
            pos += 1
            return arr
        if tok.startswith('"'):
            return json.loads(tok)
        if tok.startswith(":"):
            return tok  # keep leading ':' for keyword normalization
        if tok == "true":
            return True
        if tok == "false":
            return False
        if tok == "nil":
            return None
        return tok

    val = read_form()
    if pos != len(tokens):
        raise ValueError(f"trailing EDN tokens at {pos}")
    return val


def norm_key(k: str) -> str:
    return k.lstrip(":").replace("-", "_").lower()


def norm_val(v):
    if isinstance(v, dict):
        return {norm_key(k): norm_val(val) for k, val in v.items()}
    if isinstance(v, list):
        return [norm_val(x) for x in v]
    if isinstance(v, str):
        if v.startswith(":"):
            return v[1:].replace("-", " ").lower()
        return v.replace("-", " ").lower() if v in VALID_STRIDE or v in {
            "Critical", "Serious", "Minor", "Negligible",
            "Rare", "Unlikely", "Possible", "Likely",
            "Low", "Medium", "High", "Block",
            "accept-with-controls",
        } else v
    return v


def load_spec_item_ids() -> set[str]:
    ids = set()
    for sf in (REPO / "docs" / "plan").glob("*/spec.feature"):
        text = sf.read_text(encoding="utf-8")
        for m in re.findall(r"@(item-\d{2}-\d{3})\b", text):
            ids.add(m)
    return ids


def eval_level(policy: dict, sev: str, prob: str) -> str:
    idx = policy["probabilities"].index(prob)
    return policy["levels"][sev][idx]


def main():
    schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    data = json.loads(REG_PATH.read_text(encoding="utf-8"))
    spec_items = load_spec_item_ids()

    errors = []
    warnings = []

    if not EDN_PATH.exists():
        errors.append(f"missing EDN register: {EDN_PATH.name}")
    else:
        try:
            edn_data = parse_edn(EDN_PATH.read_text(encoding="utf-8"))
            if norm_val(edn_data) != norm_val(data):
                errors.append("ots-risk-register.edn does not match ots-risk-register.json 1-to-1")
        except Exception as exc:
            errors.append(f"failed to parse ots-risk-register.edn: {exc}")

    if data.get("schema_version") != schema["properties"]["schema_version"]["const"]:
        errors.append("schema_version mismatch")

    policy = data["risk_policy"]
    sevs = policy["severities"]
    probs = policy["probabilities"]
    acc_map = policy["acceptability"]

    if data["policy_status"] != "approved":
        warnings.append(f"policy {data['policy_id']} has status={data['policy_status']} (awaiting human approval)")

    ots_by_id = {o["id"]: o for o in data["ots_inventory"]}
    reg = data["register"]
    if reg.get("kind") != "risk":
        errors.append("register.kind must be 'risk'")
    if reg["status"] != "approved":
        warnings.append(f"register {reg['id']} has document status={reg['status']} (awaiting human approval)")

    risks = reg["risks"]
    seen_ids = set()
    all_risk_ids = {r["id"] for r in risks}

    # Verify Markdown frontmatter twin exists and lists same risk IDs
    for md_path in (POLICY_MD, REG_MD):
        if not md_path.exists():
            errors.append(f"missing scope-impact/rdm markdown twin: {md_path.name}")
    if REG_MD.exists():
        md_text = REG_MD.read_text(encoding="utf-8")
        md_ids = set(re.findall(r"^\s*-\s*id:\s*(RISK-[A-Z]+-\d{3})\s*$", md_text, re.M))
        if md_ids != all_risk_ids:
            errors.append(f"ots-risk-register.md risk IDs {sorted(md_ids)} != JSON {sorted(all_risk_ids)}")

    print(f"Policy:   {data['policy_id']} ({data['policy_status']})")
    print(f"Register: {reg['id']} — {reg['title']} ({reg['status']})")
    print(f"Spec IDs: {len(spec_items)} stamped @item-NN-NNN scenarios found in docs/plan/\n")
    print(f"{'RISK':<13} {'OTS':<7} {'CAT':<9} {'INITIAL':<24} {'RESIDUAL':<24} {'DECISION':<13} {'CONTROLS'}")
    print("-" * 116)

    for r in risks:
        rid = r["id"]
        if rid in seen_ids:
            errors.append(f"duplicate risk id: {rid}")
        seen_ids.add(rid)

        if r["ots_id"] not in ots_by_id:
            errors.append(f"{rid}: unknown ots_id {r['ots_id']}")

        cat = r["category"]
        if cat not in {"safety", "security"}:
            errors.append(f"{rid}: invalid category {cat}")
        if cat == "security" and r.get("stride") not in VALID_STRIDE:
            errors.append(f"{rid}: security risk missing valid stride category")

        for lnk in r.get("linked", []):
            if lnk not in all_risk_ids or lnk == rid:
                errors.append(f"{rid}: invalid linked risk {lnk}")

        sev, prob = r["severity"], r["probability"]
        if sev not in sevs or prob not in probs:
            errors.append(f"{rid}: invalid severity/probability ({sev}, {prob})")
            continue
        init_lvl = eval_level(policy, sev, prob)

        controls = r.get("controls", [])
        if not controls:
            errors.append(f"{rid}: must have at least one controlling requirement id")
        for cid in controls:
            if cid not in spec_items:
                errors.append(f"{rid}: control '{cid}' is not a stamped @item-NN-NNN in docs/plan/*/spec.feature")

        res = r["residual"]
        res_sev = res.get("severity", sev)
        res_prob = res["probability"]
        if res_sev not in sevs or res_prob not in probs:
            errors.append(f"{rid}: invalid residual ({res_sev}, {res_prob})")
            continue
        # Probability index order in scope-impact/rdm: Rare(0) < Unlikely(1) < Possible(2) < Likely(3)
        if probs.index(res_prob) > probs.index(prob):
            errors.append(f"{rid}: residual probability increased ({prob} -> {res_prob})")

        res_lvl = eval_level(policy, res_sev, res_prob)
        decision = acc_map[res_lvl]

        if decision == "unacceptable":
            errors.append(f"{rid}: residual level {res_lvl} is unacceptable per policy")
        elif decision == "justify":
            acc = r.get("acceptance")
            if not acc or not acc.get("by") or not acc.get("rationale"):
                errors.append(f"{rid}: residual level {res_lvl} requires acceptance.by and acceptance.rationale")

        r_status = r.get("status", reg["status"])
        if r_status != "approved":
            warnings.append(f"{rid}: status={r_status} (agent-proposed rating awaiting human sign-off)")

        init_s = f"{sev}/{prob}={init_lvl}"
        res_s = f"{res_sev}/{res_prob}={res_lvl}"
        print(f"{rid:<13} {r['ots_id']:<7} {cat:<9} {init_s:<24} {res_s:<24} {decision:<13} {','.join(controls)}")

    if warnings:
        print(f"\nWARNINGS ({len(warnings)} — per scope-impact/rdm, proposed ratings never pass silently):")
        for w in warnings[:4]:
            print(f"  ! {w}")
        if len(warnings) > 4:
            print(f"  ! ... and {len(warnings) - 4} more proposed risk ratings")

    if errors:
        print("\nGATE BLOCKED:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        sys.exit(1)

    print(f"\nOK: {len(ots_by_id)} OTS items, {len(risks)} risks validated against scope-impact/rdm rules and docs/plan/ spec IDs.")


if __name__ == "__main__":
    main()
