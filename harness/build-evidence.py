#!/usr/bin/env python3
"""
End-to-End Traceability, Allure Evidence & OCI 1.1 Artifact Layout Gate (Stage 4 of harness/verify.sh).

Enforces and materializes a complete, machine-verified evidence chain compatible with BOTH:
  - ragavsathish/loyly (`allure-lifecycle-result.schema.json` + `cycle-oci.md` OCI 1.1 invariants)
  - scope-impact/rdm (`rdm/evidence/allure.py` + `scripts/push-allure-oci.sh` OCI media types)

Checks enforced (gate blocks on any failure):
  1. Raw Evidence Grounding: every raw/sources/* and raw/interviews/* file is in raw/SHA256SUMS
     and cited in docs/wiki/, docs/plan/, or spikes/.
  2. 100% Spec -> Live Passing Test Traceability: every @item-NN-NNN scenario in docs/plan/*/spec.feature
     has live passing test evidence in evidence/test-results.json.
  3. 100% OTS Risk Control -> Live Passing Test Verification.
  4. 100% Adversarial Probes passing (PROBE-01..PROBE-12) + real state.edn verification ok.
  5. Allure Results Schema Validation (evidence/allure-results/*-result.json + executor.json +
     environment.properties): validates every emitted result against Loyly's Allure lifecycle schema
     (lifecycle, technique enum, tool) AND scope-impact/rdm labels (tag, commit, worktree).
  6. Offline OCI 1.1 Image Layout Sealing & Cryptographic Verification (evidence/oci-layout/ +
     evidence/oci.json): packs raw allure-results tarball (application/vnd.qameta.allure.results.v1.tar+gzip),
     traceability.json, evidence-report.md, and ots-risk-register.json into a content-addressed
     OCI 1.1 layout with empty OCI config, artifactType, and honest pushed=false receipt, then
     verifies every blob digest and size offline.
"""

import gzip
import hashlib
import io
import json
import re
import shutil
import sys
import tarfile
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RAW_DIR = ROOT / "raw"
PLAN_DIR = ROOT / "docs" / "plan"
WIKI_DIR = ROOT / "docs" / "wiki"
SPIKES_DIR = ROOT / "spikes"
EV_DIR = ROOT / "evidence"
ALLURE_DIR = EV_DIR / "allure-results"
OCI_DIR = EV_DIR / "oci-layout"
OCI_RECEIPT = EV_DIR / "oci.json"
TEST_RESULTS = EV_DIR / "test-results.json"
OTS_REG = SPIKES_DIR / "ots-risk-register.json"

# Exact enums from ragavsathish/loyly/harness/pi-durable/allure-lifecycle-result.schema.json
ALLURE_STATUSES = {"passed", "failed", "broken", "skipped", "unknown"}
ALLURE_STAGES = {"scheduled", "running", "finished", "pending", "interrupted"}
ALLURE_LIFECYCLES = {"pre-production", "deploy", "release", "post-release"}
ALLURE_TECHNIQUES = {
    "lint", "type-check", "unit", "functional", "component", "integration",
    "database-integration", "http-record-replay", "consumer-contract", "api-spec",
    "property-based", "fuzz", "mutation", "coverage", "formal-verification",
    "acceptance", "mobile-acceptance", "regression", "smoke", "usability", "ui-ux",
    "threat-modeling", "authorization", "penetration-test", "benchmark", "performance",
    "configuration", "load", "soak", "traffic-mirroring", "tap-compare", "canary",
    "traffic-shaping", "promotion-analysis", "feature-flag", "exception-tracking",
    "monitoring", "metrics", "logs", "tracing", "dynamic-exploration", "profiling",
    "real-user-monitoring", "ab-test", "chaos", "audit-trail", "alerting", "on-call",
    "incident-recovery", "recovery-verification", "cluster-policy", "workload-health",
    "network-connectivity", "network-isolation", "runtime-process-activity",
    "runtime-file-activity", "kernel-diagnostics", "service-latency",
    "continuous-profiling", "kubernetes-api-audit", "restore-verification",
}
COMMIT_SHA_RE = re.compile(r"^[0-9a-f]{7,40}$")
DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")

PROBE_TECHNIQUES = {
    "PROBE-01": "smoke",
    "PROBE-02": "chaos",
    "PROBE-03": "penetration-test",
    "PROBE-04": "authorization",
    "PROBE-05": "penetration-test",
    "PROBE-06": "fuzz",
    "PROBE-07": "smoke",
    "PROBE-08": "fuzz",
    "PROBE-09": "recovery-verification",
    "PROBE-10": "configuration",
    "PROBE-11": "recovery-verification",
    "PROBE-12": "integration",
}

OCI_EMPTY_MEDIA_TYPE = "application/vnd.oci.empty.v1+json"
OCI_MANIFEST_MEDIA_TYPE = "application/vnd.oci.image.manifest.v1+json"
OCI_INDEX_MEDIA_TYPE = "application/vnd.oci.image.index.v1+json"
OCI_ARTIFACT_TYPE = "application/vnd.bb-flux.allure-evidence.v1"
ALLURE_TAR_MEDIA_TYPE = "application/vnd.qameta.allure.results.v1.tar+gzip"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def parse_sha256sums() -> dict[str, str]:
    sums = {}
    for line in (RAW_DIR / "SHA256SUMS").read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        digest, rel = re.split(r"\s+", line, maxsplit=1)
        sums[rel] = digest
    return sums


def collect_citations() -> dict[str, list[str]]:
    search_files = (
        sorted(WIKI_DIR.glob("*.md"))
        + sorted(PLAN_DIR.glob("*/*.md"))
        + sorted(SPIKES_DIR.glob("*.md"))
    )
    corpus = {f.relative_to(ROOT).as_posix(): f.read_text(encoding="utf-8") for f in search_files}
    cited = {}
    for rf in sorted(RAW_DIR.glob("*/*.md")):
        rel = rf.relative_to(ROOT).as_posix()
        cited[rel] = [doc for doc, text in corpus.items() if rel in text]
    return cited


def parse_spec_scenarios() -> list[dict]:
    scenarios = []
    for sf in sorted(PLAN_DIR.glob("*/spec.feature")):
        slice_slug = sf.parent.name
        pending = None
        for lineno, line in enumerate(sf.read_text(encoding="utf-8").splitlines(), 1):
            s = line.strip()
            if s.startswith("@"):
                tags = re.findall(r"@(item-\d{2}-\d{3})\b", s)
                if tags:
                    pending = tags[-1]
            elif re.match(r"^\s*Rule:", line):
                pending = None
            elif m := re.match(r"^\s*Scenario(?: Outline)?:\s*(.+?)\s*$", line):
                if pending:
                    scenarios.append(
                        {
                            "item": pending,
                            "slice": slice_slug,
                            "title": m.group(1),
                            "spec_file": sf.relative_to(ROOT).as_posix(),
                            "line": lineno,
                        }
                    )
                pending = None
    return scenarios


def eval_level(policy: dict, sev: str, prob: str) -> str:
    return policy["levels"][sev][policy["probabilities"].index(prob)]


def emit_and_validate_allure(tr: dict, errors: list[str]) -> dict:
    """Emit Allure *-result.json, executor.json, and environment.properties and validate schema."""
    if ALLURE_DIR.exists():
        shutil.rmtree(ALLURE_DIR)
    ALLURE_DIR.mkdir(parents=True, exist_ok=True)

    git = tr["git"]
    commit_sha = git.get("sha", "")
    dirty = bool(git.get("dirty?"))
    runtime_ver = f"{tr['runtime']['tool']} v{tr['runtime']['version']}"
    results_written = []

    def build_result(name: str, full_name: str, suite: str, status: str, technique: str,
                     start_ms: int, stop_ms: int, items: list[str], params: list[dict],
                     probe_id: str | None = None) -> dict:
        labels = [
            {"name": "lifecycle", "value": "pre-production"},
            {"name": "technique", "value": technique},
            {"name": "tool", "value": "babashka"},
            {"name": "suite", "value": suite},
            {"name": "framework", "value": "clojure.test"},
            {"name": "language", "value": "clojure"},
        ]
        if COMMIT_SHA_RE.match(commit_sha):
            labels.append({"name": "commit", "value": commit_sha})
        if dirty:
            labels.append({"name": "worktree", "value": "dirty"})
        for item_id in items:
            labels.append({"name": "tag", "value": item_id})
        if probe_id:
            labels.append({"name": "tag", "value": probe_id})

        hist = sha256_bytes(full_name.encode("utf-8"))[:32]
        res_uuid = str(uuid.uuid5(uuid.NAMESPACE_URL, f"bb-flux:{commit_sha}:{full_name}"))
        return {
            "uuid": res_uuid,
            "historyId": hist,
            "testCaseId": hist,
            "fullName": full_name,
            "name": name,
            "status": status,
            "stage": "finished",
            "start": max(0, int(start_ms)),
            "stop": max(int(start_ms), int(stop_ms)),
            "parameters": params,
            "labels": labels,
            "steps": [],
            "attachments": [],
            "links": [],
        }

    for t in tr["tests"]:
        probe_id = t.get("probe")
        items = t.get("items", [])
        if probe_id:
            technique = PROBE_TECHNIQUES.get(probe_id, "smoke")
            display_name = f"{probe_id}: {t.get('probe-title', t['test'])}"
        elif items:
            technique = "acceptance"
            display_name = t["test"]
        else:
            technique = "unit"
            display_name = t["test"]
        status = "passed" if t["verdict"] == "pass" else ("broken" if t.get("error", 0) > 0 else "failed")
        full_name = f"{t['ns']}#{t['test']}"
        start_ms = t.get("start-ms", 0)
        stop_ms = t.get("stop-ms", start_ms)
        rec = build_result(
            name=display_name,
            full_name=full_name,
            suite=t["ns"],
            status=status,
            technique=technique,
            start_ms=start_ms,
            stop_ms=stop_ms,
            items=items,
            params=[
                {"name": "assertions", "value": str(t["pass"])},
                {"name": "duration_ms", "value": str(t["duration-ms"])},
            ],
            probe_id=probe_id,
        )
        out_path = ALLURE_DIR / f"{rec['uuid']}-result.json"
        out_path.write_text(json.dumps(rec, indent=2) + "\n", encoding="utf-8")
        results_written.append(out_path)

    # Emit Allure executor.json + environment.properties (per scope-impact/rdm write_run_facts)
    executor = {
        "name": "bb-flux local verify harness",
        "type": "local",
        "buildName": f"verify@{git.get('short-sha', 'unknown')}",
        "buildOrder": tr["generated-at"],
    }
    (ALLURE_DIR / "executor.json").write_text(json.dumps(executor, indent=2) + "\n", encoding="utf-8")
    env_lines = [
        f"runtime={runtime_ver}",
        f"commit={commit_sha}",
        f"worktree={'dirty' if dirty else 'clean'}",
        "slices=01-reconciliation-core,02-bootstrap-enrollment-and-fleet,03-convergers-vars-and-manual-push",
    ]
    (ALLURE_DIR / "environment.properties").write_text("\n".join(env_lines) + "\n", encoding="utf-8")

    # Validate every emitted *-result.json against Loyly + scope-impact/rdm schema contracts
    if (EV_DIR / "allure-report").exists():
        errors.append("Löyly invariant #5 violated: derived evidence/allure-report/ must not be archived")

    validated = 0
    seen_uuids = set()
    for rf in sorted(ALLURE_DIR.glob("*-result.json")):
        data = json.loads(rf.read_text(encoding="utf-8"))
        uid = data.get("uuid")
        if not isinstance(uid, str) or not uid or uid in seen_uuids:
            errors.append(f"Allure schema invalid/duplicate uuid in {rf.name}")
        seen_uuids.add(uid)
        if not isinstance(data.get("name"), str) or not data["name"]:
            errors.append(f"Allure schema missing name in {rf.name}")
        if data.get("status") not in ALLURE_STATUSES:
            errors.append(f"Allure schema invalid status in {rf.name}: {data.get('status')}")
        if data.get("stage") not in ALLURE_STAGES:
            errors.append(f"Allure schema invalid stage in {rf.name}: {data.get('stage')}")
        if not isinstance(data.get("start"), int) or data["start"] < 0:
            errors.append(f"Allure schema invalid start timestamp in {rf.name}")
        if not isinstance(data.get("stop"), int) or data["stop"] < data.get("start", 0):
            errors.append(f"Allure schema invalid stop timestamp in {rf.name}")
        labels = data.get("labels")
        if not isinstance(labels, list) or not all(
            isinstance(l, dict) and isinstance(l.get("name"), str) and isinstance(l.get("value"), str)
            for l in labels
        ):
            errors.append(f"Allure schema invalid labels array in {rf.name}")
            continue
        lifecycles = [l["value"] for l in labels if l["name"] == "lifecycle"]
        techniques = [l["value"] for l in labels if l["name"] == "technique"]
        tools = [l["value"] for l in labels if l["name"] == "tool"]
        commits = [l["value"] for l in labels if l["name"] == "commit"]
        if len(lifecycles) != 1 or lifecycles[0] not in ALLURE_LIFECYCLES:
            errors.append(f"Löyly Allure schema requires exactly 1 valid lifecycle label in {rf.name}: {lifecycles}")
        if not techniques or any(tc not in ALLURE_TECHNIQUES for tc in techniques):
            errors.append(f"Löyly Allure schema invalid technique label in {rf.name}: {techniques}")
        if not tools or any(not tl for tl in tools):
            errors.append(f"Löyly Allure schema requires >=1 non-empty tool label in {rf.name}")
        if not commits or not COMMIT_SHA_RE.match(commits[0]):
            errors.append(f"RDM Allure contract missing valid commit label in {rf.name}")
        validated += 1

    return {
        "results_count": validated,
        "schema_profile": "loyly/allure-lifecycle-result + scope-impact/rdm",
        "has_executor": (ALLURE_DIR / "executor.json").is_file(),
        "has_environment": (ALLURE_DIR / "environment.properties").is_file(),
    }


def make_deterministic_tar_gz(src_dir: Path, arc_prefix: str) -> bytes:
    """Create a byte-deterministic gzipped tarball (fixed mtime=0, uid=0, gid=0, sorted paths)."""
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=buf, mtime=0) as gz:
        with tarfile.open(fileobj=gz, mode="w", format=tarfile.PAX_FORMAT) as tf:
            for p in sorted(src_dir.rglob("*")):
                if p.is_file():
                    data = p.read_bytes()
                    ti = tarfile.TarInfo(name=f"{arc_prefix}/{p.relative_to(src_dir).as_posix()}")
                    ti.size = len(data)
                    ti.mtime = 0
                    ti.uid = 0
                    ti.gid = 0
                    ti.uname = ""
                    ti.gname = ""
                    ti.mode = 0o644
                    tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def seal_and_verify_oci_layout(tr: dict, outcome_ok: bool, errors: list[str]) -> dict:
    """Seal raw Allure results + traceability + report + OTS register into OCI 1.1 Image Layout and verify offline."""
    if OCI_DIR.exists():
        shutil.rmtree(OCI_DIR)
    blobs_dir = OCI_DIR / "blobs" / "sha256"
    blobs_dir.mkdir(parents=True, exist_ok=True)

    def put_blob(data: bytes, media_type: str, title: str | None = None) -> dict:
        digest = sha256_bytes(data)
        (blobs_dir / digest).write_bytes(data)
        desc = {"mediaType": media_type, "digest": f"sha256:{digest}", "size": len(data)}
        if title:
            desc["annotations"] = {"org.opencontainers.image.title": title}
        return desc

    # 1. OCI 1.1 empty config descriptor
    empty_cfg_desc = put_blob(b"{}", OCI_EMPTY_MEDIA_TYPE)

    # 2. Layers (raw allure-results tarball + machine/human evidence artifacts)
    allure_tar = make_deterministic_tar_gz(ALLURE_DIR, "allure-results")
    trace_bytes = (EV_DIR / "traceability.json").read_bytes()
    report_bytes = (EV_DIR / "evidence-report.md").read_bytes()
    ots_bytes = OTS_REG.read_bytes()

    layers = [
        put_blob(allure_tar, ALLURE_TAR_MEDIA_TYPE, "allure-results.tar.gz"),
        put_blob(trace_bytes, "application/json", "traceability.json"),
        put_blob(report_bytes, "text/markdown", "evidence-report.md"),
        put_blob(ots_bytes, "application/json", "ots-risk-register.json"),
    ]

    # 3. OCI 1.1 Image Manifest
    git = tr["git"]
    manifest = {
        "schemaVersion": 2,
        "mediaType": OCI_MANIFEST_MEDIA_TYPE,
        "artifactType": OCI_ARTIFACT_TYPE,
        "config": empty_cfg_desc,
        "layers": layers,
        "annotations": {
            "org.opencontainers.image.source": "https://github.com/ragavsathish/bb-flux",
            "org.opencontainers.image.revision": git.get("sha", "unknown"),
            "org.opencontainers.image.created": tr["generated-at"],
            "fi.scopeimpact.test.outcome": "success" if outcome_ok else "failure",
        },
    }
    manifest_bytes = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode("utf-8")
    manifest_desc = put_blob(manifest_bytes, OCI_MANIFEST_MEDIA_TYPE)
    manifest_desc["artifactType"] = OCI_ARTIFACT_TYPE
    manifest_desc["annotations"] = {"org.opencontainers.image.ref.name": f"sha-{git.get('short-sha', 'unknown')}"}

    # 4. OCI Layout marker + index.json
    (OCI_DIR / "oci-layout").write_text(json.dumps({"imageLayoutVersion": "1.0.0"}, indent=2) + "\n", encoding="utf-8")
    index = {
        "schemaVersion": 2,
        "mediaType": OCI_INDEX_MEDIA_TYPE,
        "manifests": [manifest_desc],
    }
    (OCI_DIR / "index.json").write_text(json.dumps(index, indent=2) + "\n", encoding="utf-8")

    # 5. Honest receipt (evidence/oci.json) — pushed MUST stay false unless a registry digest was returned
    receipt = {
        "schema": "bb-flux.evidence-oci.v1",
        "artifact_type": OCI_ARTIFACT_TYPE,
        "source_commit": git.get("sha", "unknown"),
        "worktree_dirty": bool(git.get("dirty?")),
        "manifest_digest": manifest_desc["digest"],
        "config_digest": empty_cfg_desc["digest"],
        "allure_results_tar_sha256": sha256_bytes(allure_tar),
        "traceability_sha256": sha256_bytes(trace_bytes),
        "report_sha256": sha256_bytes(report_bytes),
        "ots_register_sha256": sha256_bytes(ots_bytes),
        "layer_count": len(layers),
        "pushed": False,
    }
    OCI_RECEIPT.write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")

    # 6. Offline Cryptographic Verification of the OCI 1.1 Layout
    layout_meta = json.loads((OCI_DIR / "oci-layout").read_text(encoding="utf-8"))
    if layout_meta.get("imageLayoutVersion") != "1.0.0":
        errors.append("OCI layout invalid imageLayoutVersion")
    idx_loaded = json.loads((OCI_DIR / "index.json").read_text(encoding="utf-8"))
    if idx_loaded.get("schemaVersion") != 2 or not idx_loaded.get("manifests"):
        errors.append("OCI index.json invalid schemaVersion or empty manifests")
    else:
        m_ref = idx_loaded["manifests"][0]
        if not DIGEST_RE.match(m_ref.get("digest", "")):
            errors.append(f"OCI invalid manifest digest: {m_ref.get('digest')}")
        else:
            m_hex = m_ref["digest"].split(":", 1)[1]
            m_blob = blobs_dir / m_hex
            if not m_blob.is_file() or sha256_bytes(m_blob.read_bytes()) != m_hex or m_blob.stat().st_size != m_ref["size"]:
                errors.append("OCI manifest blob digest or size mismatch")
            else:
                m_obj = json.loads(m_blob.read_text(encoding="utf-8"))
                if m_obj.get("artifactType") != OCI_ARTIFACT_TYPE:
                    errors.append("OCI manifest artifactType mismatch")
                if m_obj["config"]["digest"] != "sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a":
                    errors.append("OCI manifest empty config digest mismatch")
                for desc in [m_obj["config"], *m_obj["layers"]]:
                    d_hex = desc["digest"].split(":", 1)[1]
                    bp = blobs_dir / d_hex
                    if not bp.is_file() or sha256_bytes(bp.read_bytes()) != d_hex or bp.stat().st_size != desc["size"]:
                        errors.append(f"OCI blob verification failed for {desc['digest']}")
    if receipt["pushed"] and not DIGEST_RE.match(receipt.get("image_digest", "")):
        errors.append("Löyly invariant #4 violated: pushed=true without valid registry digest")

    return receipt


def main():
    errors = []

    if not TEST_RESULTS.exists():
        print(f"FAIL: missing {TEST_RESULTS.relative_to(ROOT)} (run bb test-evidence first)", file=sys.stderr)
        sys.exit(1)

    tr = json.loads(TEST_RESULTS.read_text(encoding="utf-8"))
    ots_data = json.loads(OTS_REG.read_text(encoding="utf-8"))
    sums = parse_sha256sums()
    citations = collect_citations()
    scenarios = parse_spec_scenarios()

    # 1. Raw evidence grounding check
    raw_rows = []
    for rel, citing_docs in citations.items():
        sub_rel = rel.removeprefix("raw/")
        sha = sums.get(sub_rel)
        if not sha:
            errors.append(f"raw file missing from SHA256SUMS: {rel}")
        if not citing_docs:
            errors.append(f"orphaned raw evidence (not cited in docs/wiki/, docs/plan/, or spikes/): {rel}")
        raw_rows.append({"file": rel, "sha256": sha or "MISSING", "cited_by": citing_docs})

    # 2. Index live test results by item ID
    item_tests: dict[str, list[dict]] = {}
    for t in tr["tests"]:
        for item_id in t.get("items", []):
            item_tests.setdefault(item_id, []).append(t)

    spec_rows = []
    spec_item_set = set()
    for sc in scenarios:
        iid = sc["item"]
        spec_item_set.add(iid)
        matched = item_tests.get(iid, [])
        passing = [t for t in matched if t["verdict"] == "pass"]
        if not matched:
            errors.append(f"untested spec scenario: @{iid} ({sc['title']})")
        elif not passing:
            errors.append(f"failing spec scenario: @{iid} ({sc['title']})")
        spec_rows.append(
            {
                **sc,
                "tests": [
                    {
                        "ns": t["ns"],
                        "test": t["test"],
                        "pass": t["pass"],
                        "fail": t["fail"],
                        "error": t["error"],
                        "duration_ms": t["duration-ms"],
                        "verdict": t["verdict"],
                    }
                    for t in matched
                ],
                "verified": bool(passing),
            }
        )

    for iid in sorted(set(item_tests) - spec_item_set):
        errors.append(f"test references unknown spec item: @{iid}")

    # 3. OTS Risk Control -> Live Passing Test Verification
    policy = ots_data["risk_policy"]
    risk_rows = []
    for r in ots_data["register"]["risks"]:
        rid = r["id"]
        init_lvl = eval_level(policy, r["severity"], r["probability"])
        res_sev = r["residual"].get("severity", r["severity"])
        res_lvl = eval_level(policy, res_sev, r["residual"]["probability"])
        decision = policy["acceptability"][res_lvl]
        control_verdicts = []
        for cid in r["controls"]:
            passing = [t for t in item_tests.get(cid, []) if t["verdict"] == "pass"]
            if not passing:
                errors.append(f"risk {rid} control @{cid} has no live passing test evidence")
            control_verdicts.append(
                {
                    "control": cid,
                    "tests": [f"{t['ns']}/{t['test']}" for t in passing],
                    "verified": bool(passing),
                }
            )
        risk_rows.append(
            {
                "id": rid,
                "ots_id": r["ots_id"],
                "category": r["category"],
                "initial": f"{r['severity']}/{r['probability']}={init_lvl}",
                "residual": f"{res_sev}/{r['residual']['probability']}={res_lvl}",
                "decision": decision,
                "status": r.get("status", ots_data["register"]["status"]),
                "controls": control_verdicts,
                "all_controls_verified": all(c["verified"] for c in control_verdicts),
            }
        )

    # 4. Adversarial Probes verification
    probe_rows = sorted(
        [
            {
                "probe": t["probe"],
                "title": t.get("probe-title", t["test"]),
                "test": t["test"],
                "assertions": t["pass"],
                "duration_ms": t["duration-ms"],
                "verdict": t["verdict"],
            }
            for t in tr["tests"]
            if t.get("probe")
        ],
        key=lambda x: x["probe"],
    )
    for p in probe_rows:
        if p["verdict"] != "pass":
            errors.append(f"adversarial probe failed: {p['probe']} ({p['title']})")

    # 5. Real catalog check
    cat_chk = tr.get("catalog-check", {})
    if not cat_chk.get("ok?"):
        errors.append(f"real state.edn catalog check failed: {cat_chk}")

    if not tr.get("summary", {}).get("all-passed"):
        errors.append("acceptance test suite reported failures or errors")

    # 6. Emit & schema-validate Allure results (Löyly + scope-impact/rdm dual contract)
    allure_summary = emit_and_validate_allure(tr, errors)

    traceability = {
        "schema_version": "bb-flux-traceability/1.0",
        "generated_at": tr["generated-at"],
        "runtime": tr["runtime"],
        "git": tr["git"],
        "summary": {
            "raw_sources": len(raw_rows),
            "raw_cited": sum(1 for r in raw_rows if r["cited_by"]),
            "spec_scenarios": len(spec_rows),
            "spec_verified": sum(1 for s in spec_rows if s["verified"]),
            "ots_items": len(ots_data["ots_inventory"]),
            "ots_risks": len(risk_rows),
            "ots_risks_controls_verified": sum(1 for r in risk_rows if r["all_controls_verified"]),
            "adversarial_probes": len(probe_rows),
            "adversarial_probes_passed": sum(1 for p in probe_rows if p["verdict"] == "pass"),
            "allure_results_validated": allure_summary["results_count"],
            "tests_run": tr["summary"]["tests"],
            "assertions_passed": tr["summary"]["pass"],
            "failures": tr["summary"]["fail"],
            "errors": tr["summary"]["error"],
            "real_catalog_ok": bool(cat_chk.get("ok?")),
            "gate_passed": len(errors) == 0,
        },
        "allure": allure_summary,
        "catalog_check": cat_chk,
        "raw_evidence": raw_rows,
        "spec_traceability": spec_rows,
        "risk_traceability": risk_rows,
        "adversarial_probes": probe_rows,
    }

    EV_DIR.mkdir(parents=True, exist_ok=True)
    (EV_DIR / "traceability.json").write_text(json.dumps(traceability, indent=2) + "\n", encoding="utf-8")

    # Render concise, scannable Markdown audit report
    s = traceability["summary"]
    git = tr["git"]
    dirty_note = " (dirty working tree)" if git.get("dirty?") else " (clean)"
    md = [
        "# Verification & Traceability Evidence Report",
        "",
        "> Machine-generated by `./harness/verify.sh` (`impl/test/bb_flux/evidence_runner.clj` + `harness/build-evidence.py`). Do not hand-edit.",
        "> OTS risk register linkage is **inspiration only** (`scope-impact/rdm` mechanics), not a formal regulatory filing.",
        "",
        "## Provenance & Gate Summary",
        "",
        "| Dimension | Measured Evidence |",
        "|---|---|",
        f"| **Generated At (UTC)** | `{tr['generated-at']}` |",
        f"| **Git Commit** | `{git['short-sha']}` (`{git['sha']}`){dirty_note} |",
        f"| **Runtime** | `{tr['runtime']['tool']} v{tr['runtime']['version']}` |",
        f"| **Raw Evidence Grounded** | **{s['raw_cited']} / {s['raw_sources']}** SHA-256 verified & cited |",
        f"| **Spec Scenarios Verified** | **{s['spec_verified']} / {s['spec_scenarios']}** (`100%` stamped `@item-NN-NNN` -> passing test) |"
        if s["spec_verified"] == s["spec_scenarios"]
        else f"| **Spec Scenarios Verified** | **{s['spec_verified']} / {s['spec_scenarios']}** (GAPS PRESENT) |",
        f"| **OTS Risk Controls Verified** | **{s['ots_risks_controls_verified']} / {s['ots_risks']}** risks across `{s['ots_items']}` OTS items |",
        f"| **Adversarial & CLI Probes** | **{s['adversarial_probes_passed']} / {s['adversarial_probes']}** passing (`PROBE-01`..`PROBE-{s['adversarial_probes']:02d}`) |",
        f"| **Allure Results Validated** | **{allure_summary['results_count']}** `*-result.json` + `executor.json` + `environment.properties` (`{allure_summary['schema_profile']}`) |",
        f"| **Total Tests & Assertions** | **{s['tests_run']}** tests, **{s['assertions_passed']}** assertions, **{s['failures']}** failures, **{s['errors']}** errors |",
        f"| **Real `state.edn` Verification** | `ok={s['real_catalog_ok']}` (`{cat_chk.get('total-resources')}` pull resources, `{cat_chk.get('total-manual-steps')}` manual push steps, placeholder refusal=`{cat_chk.get('placeholder-refused?')}`) |",
        "",
        "## 1. Immutable Raw Evidence (`raw/` -> SHA-256 -> Citations)",
        "",
        "| Raw Source | SHA-256 (prefix) | Cited By |",
        "|---|---|---|",
    ]
    for r in raw_rows:
        cites = ", ".join(f"`{c}`" for c in r["cited_by"]) or "NONE"
        md.append(f"| `{r['file']}` | `{r['sha256'][:16]}…` | {cites} |")

    md += [
        "",
        "## 2. Spec Scenario -> Live Test Traceability Matrix (`@item-NN-NNN`)",
        "",
        "| Item | Slice | Scenario | Verified By Test(s) | Assertions | Verdict |",
        "|---|---|---|---|---:|---|",
    ]
    for row in spec_rows:
        t_names = ", ".join(f"`{t['test']}`" for t in row["tests"]) or "MISSING"
        asserts = sum(t["pass"] for t in row["tests"])
        verdict = "PASS" if row["verified"] else "FAIL"
        md.append(f"| `@{row['item']}` | `{row['slice']}` | {row['title']} | {t_names} | {asserts} | **{verdict}** |")

    md += [
        "",
        "## 3. OTS Risk -> Controlling Spec -> Live Test Evidence",
        "",
        "| Risk | OTS | Initial | Residual | Decision | Status | Verified Controls -> Tests |",
        "|---|---|---|---|---|---|---|",
    ]
    for r in risk_rows:
        ctrl_parts = []
        for c in r["controls"]:
            short_tests = ", ".join("`" + t.rsplit("/", 1)[-1] + "`" for t in c["tests"])
            ctrl_parts.append(f"`@{c['control']}` -> {short_tests}")
        ctrl_s = "; ".join(ctrl_parts)
        md.append(
            f"| `{r['id']}` | `{r['ots_id']}` | `{r['initial']}` | `{r['residual']}` | `{r['decision']}` | `{r['status']}` | {ctrl_s} |"
        )

    md += [
        "",
        "## 4. Adversarial & End-to-End Probes",
        "",
        "| Probe | Scope | Assertions | Duration (ms) | Verdict |",
        "|---|---|---:|---:|---|",
    ]
    for p in probe_rows:
        md.append(
            f"| `{p['probe']}` | {p['title']} | {p['assertions']} | {p['duration_ms']:.1f} | **{p['verdict'].upper()}** |"
        )

    md.append("")
    (EV_DIR / "evidence-report.md").write_text("\n".join(md), encoding="utf-8")

    # 7. Seal & offline-verify OCI 1.1 Image Layout (evidence/oci-layout/ + evidence/oci.json)
    oci_receipt = seal_and_verify_oci_layout(tr, outcome_ok=(len(errors) == 0), errors=errors)

    print(
        f"Evidence summary: raw={s['raw_cited']}/{s['raw_sources']} | "
        f"specs={s['spec_verified']}/{s['spec_scenarios']} | "
        f"risks={s['ots_risks_controls_verified']}/{s['ots_risks']} | "
        f"probes={s['adversarial_probes_passed']}/{s['adversarial_probes']} | "
        f"allure={allure_summary['results_count']} results | "
        f"oci={oci_receipt['manifest_digest'][:19]}… (pushed={oci_receipt['pushed']})"
    )
    print("Wrote evidence/{allure-results/,oci-layout/,oci.json,traceability.json,evidence-report.md}")

    if errors:
        print("\nEVIDENCE GATE BLOCKED:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        sys.exit(1)

    print("OK: 100% raw -> spec -> risk -> probes -> Allure schema -> OCI 1.1 layout evidence chain verified.")


if __name__ == "__main__":
    main()
