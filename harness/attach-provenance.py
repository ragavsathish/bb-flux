#!/usr/bin/env python3
"""
OCI 1.1 Provenance Referrer Sealer & Offline Verifier via `oras` (inspired by ragavsathish/loyly cycle-oci.md §4b).

Redacts host paths, secret-scans every Builder/Grader session transcript & cycle audit file,
attaches them as a standard OCI 1.1 referrer via `oras attach --oci-layout`, and verifies the
referrer graph offline via `oras discover --oci-layout`.
"""

import argparse
import gzip
import hashlib
import io
import json
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EV_DIR = ROOT / "evidence"
OCI_DIR = EV_DIR / "oci-layout"
OCI_RECEIPT = EV_DIR / "oci.json"

PROVENANCE_ARTIFACT_TYPE = "application/vnd.loyly.pi-provenance.v1"
PROVENANCE_JSON_MEDIA_TYPE = "application/vnd.loyly.cycle-provenance.v1+json"
TRANSCRIPTS_TAR_MEDIA_TYPE = "application/vnd.loyly.session-transcripts.v1.tar+gzip"

SECRET_PATTERNS = [
    ("github-pat", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b")),
    ("github-fine-pat", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b")),
    ("openai-key", re.compile(r"\bsk-(?:proj-|live-|test-)?[A-Za-z0-9_-]{24,}\b")),
    ("anthropic-key", re.compile(r"\bsk-ant-[A-Za-z0-9_-]{20,}\b")),
    ("aws-access-key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("slack-token", re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b")),
    ("private-key", re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
    ("bearer-token", re.compile(r"Bearer\s+[A-Za-z0-9._-]{24,}")),
    ("plugin-token-path", re.compile(r"/opt/antigravity/tokens/[^\s\"']+")),
]

HOST_PATH_REDACTIONS = [
    (re.compile(r"/home/antigravity/\.gemini/jetski/brain/[^\s\"'\]\)]+"), "<BRAIN_DIR>/<redacted>"),
    (re.compile(r"/home/antigravity/ragavsathish/bb-flux"), "<REPO>"),
    (re.compile(r"/home/antigravity"), "<HOME>"),
    (re.compile(r"/Users/[A-Za-z0-9._-]+"), "<USER_HOME>"),
    (re.compile(r"/tmp/bb-flux-cycle-(\d+)"), r"<TMP>/bb-flux-cycle-\1"),
    (re.compile(r"/tmp/bb-flux-[A-Za-z0-9._-]+"), "<TMP>/<sandbox>"),
]


def find_oras() -> str:
    for cand in (shutil.which("oras"), str(Path.home() / ".local" / "bin" / "oras")):
        if cand and Path(cand).is_file():
            return cand
    raise FileNotFoundError("oras binary not found on PATH or ~/.local/bin/oras")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def redact_host_paths(text: str) -> str:
    for pat, repl in HOST_PATH_REDACTIONS:
        text = pat.sub(repl, text)
    return text


def scan_secrets(text: str, label: str) -> list[str]:
    return [f"{label}: matched secret pattern '{name}'" for name, pat in SECRET_PATTERNS if pat.search(text)]


def make_deterministic_tar_gz(entries: dict[str, bytes]) -> bytes:
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=buf, mtime=0) as gz:
        with tarfile.open(fileobj=gz, mode="w", format=tarfile.PAX_FORMAT) as tf:
            for arc_name in sorted(entries):
                data = entries[arc_name]
                ti = tarfile.TarInfo(name=arc_name)
                ti.size = len(data)
                ti.mtime = 0
                ti.uid = 0
                ti.gid = 0
                ti.uname = ""
                ti.gname = ""
                ti.mode = 0o644
                tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def collect_provenance_files(staging_dir: Path) -> tuple[dict[str, bytes], list[dict], list[str]]:
    entries: dict[str, bytes] = {}
    records: list[dict] = []
    errors: list[str] = []

    if not staging_dir.is_dir():
        return entries, records, [f"provenance staging dir not found: {staging_dir}"]

    for p in sorted(staging_dir.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(staging_dir).as_posix()
        redacted = redact_host_paths(p.read_text(encoding="utf-8"))
        secret_hits = scan_secrets(redacted, rel)
        errors.extend(secret_hits)

        if rel.endswith(".jsonl"):
            lines = [ln for ln in redacted.splitlines() if ln.strip()]
            for i, ln in enumerate(lines, 1):
                try:
                    json.loads(ln)
                except ValueError as exc:
                    errors.append(f"{rel}:{i}: invalid JSONL line ({exc})")
            line_count = len(lines)
        else:
            line_count = len(redacted.splitlines())

        data = redacted.encode("utf-8")
        entries[f"provenance/{rel}"] = data
        parts = rel.split("/")
        cycle = parts[0] if len(parts) > 1 else "unknown"
        fname = parts[-1]
        role = "builder" if "builder" in fname else ("grader" if "grader" in fname else "audit")
        kind = "session-transcript" if fname.endswith(".jsonl") else "cycle-audit-record"
        records.append(
            {
                "path": rel,
                "cycle": cycle,
                "role": role,
                "kind": kind,
                "lines": line_count,
                "bytes": len(data),
                "sha256": sha256_bytes(data),
                "secret_scan": "clean" if not secret_hits else "blocked",
            }
        )

    if not records:
        errors.append(f"no provenance files found under {staging_dir}")
    return entries, records, errors


def attach_and_verify(staging_dir: Path) -> dict:
    if not OCI_DIR.is_dir() or not OCI_RECEIPT.is_file():
        print("FAIL: evidence/oci-layout/ or evidence/oci.json missing (run ./harness/verify.sh first)", file=sys.stderr)
        sys.exit(1)

    oras_bin = find_oras()
    receipt = json.loads(OCI_RECEIPT.read_text(encoding="utf-8"))
    primary_digest = receipt["manifest_digest"]

    entries, records, errors = collect_provenance_files(staging_dir)
    if errors:
        print("PROVENANCE GATE BLOCKED:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        sys.exit(1)

    tar_bytes = make_deterministic_tar_gz(entries)
    provenance_doc = {
        "schema": "loyly.cycle-provenance.v1",
        "subject_digest": primary_digest,
        "source_commit": receipt["source_commit"],
        "worktree_dirty": receipt["worktree_dirty"],
        "secret_scanner": "regex",
        "host_paths_redacted": True,
        "transcripts_tar_sha256": sha256_bytes(tar_bytes),
        "artifacts": records,
    }
    prov_bytes = (json.dumps(provenance_doc, indent=2, sort_keys=True) + "\n").encode("utf-8")

    with tempfile.TemporaryDirectory(prefix="bb-flux-prov-") as tmp:
        td = Path(tmp)
        (td / "provenance.json").write_bytes(prov_bytes)
        (td / "provenance-sessions.tar.gz").write_bytes(tar_bytes)

        cmd = [
            oras_bin, "attach", "--oci-layout",
            "--artifact-type", PROVENANCE_ARTIFACT_TYPE,
            "--annotation", "org.opencontainers.image.source=https://github.com/ragavsathish/bb-flux",
            "--annotation", f"org.opencontainers.image.revision={receipt['source_commit']}",
            "--annotation", f"io.loyly.provenance.roles={','.join(sorted({r['role'] for r in records}))}",
            "--annotation", f"io.loyly.provenance.cycles={','.join(sorted({r['cycle'] for r in records}))}",
            "--format", "json",
            f"{OCI_DIR}@{primary_digest}",
            f"provenance.json:{PROVENANCE_JSON_MEDIA_TYPE}",
            f"provenance-sessions.tar.gz:{TRANSCRIPTS_TAR_MEDIA_TYPE}",
        ]
        r = subprocess.run(cmd, cwd=td, capture_output=True, text=True)
        if r.returncode != 0:
            print(f"FAIL: oras attach --oci-layout failed: {r.stderr.strip() or r.stdout.strip()}", file=sys.stderr)
            sys.exit(1)
        attach_out = json.loads(r.stdout)

    ref_digest = attach_out["digest"]

    # Offline verification via `oras discover --oci-layout` + sealed tarball re-scan
    disc = subprocess.run(
        [oras_bin, "discover", "--oci-layout", "--format", "json", f"{OCI_DIR}@{primary_digest}"],
        capture_output=True, text=True,
    )
    if disc.returncode != 0:
        print(f"FAIL: oras discover failed: {disc.stderr.strip()}", file=sys.stderr)
        sys.exit(1)
    disc_obj = json.loads(disc.stdout)
    referrers = disc_obj.get("referrers", [])
    if not any(m.get("digest") == ref_digest and m.get("artifactType") == PROVENANCE_ARTIFACT_TYPE for m in referrers):
        print(f"FAIL: oras discover did not return attached provenance referrer {ref_digest}", file=sys.stderr)
        sys.exit(1)

    # Re-scan sealed tarball bytes to prove zero host-path or secret leaks
    with tarfile.open(fileobj=io.BytesIO(tar_bytes), mode="r:gz") as tf:
        for member in tf.getmembers():
            if member.isfile():
                body = tf.extractfile(member).read().decode("utf-8")
                if "/home/antigravity" in body or scan_secrets(body, member.name):
                    print(f"FAIL: sealed tarball leaked host path or secret in {member.name}", file=sys.stderr)
                    sys.exit(1)

    receipt["provenance_manifest_digest"] = ref_digest
    receipt["provenance_json_sha256"] = sha256_bytes(prov_bytes)
    receipt["provenance_tar_sha256"] = sha256_bytes(tar_bytes)
    receipt["provenance_artifacts"] = records
    OCI_RECEIPT.write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")

    sessions = [r for r in records if r["kind"] == "session-transcript"]
    audits = [r for r in records if r["kind"] == "cycle-audit-record"]
    print(
        f"Attached & verified via oras discover: {ref_digest[:19]}… "
        f"-> subject {primary_digest[:19]}… "
        f"({len(sessions)} session transcript(s), {len(audits)} cycle audit record(s), secret_scan=clean)"
    )
    return receipt


def main():
    ap = argparse.ArgumentParser(description="Attach & verify OCI 1.1 provenance referrer via oras.")
    ap.add_argument("--staging-dir", type=Path, required=True)
    args = ap.parse_args()
    attach_and_verify(args.staging_dir)


if __name__ == "__main__":
    main()
