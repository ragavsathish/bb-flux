#!/usr/bin/env python3
"""
Disposable Technical Discovery Spike 01 (Löyly Discovery §7)
Tests three concrete technical risks for bb-flux:
  1. Runtime cold-start floor (native vs git vs python3 vs JVM floor)
  2. Atomic status persistence + journaling inventory across partial failure & idempotent retry
  3. Deterministic per-profile Brewfile generation with static Q9 elevation guard
"""

import json
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path


def bench_cold_start():
    print("=== Spike 1A: Cold-Start Floor (5 runs each) ===")
    cases = [
        ("native binary (/bin/true)", ["/bin/true"]),
        ("git rev-parse --short HEAD", ["git", "rev-parse", "--short", "HEAD"]),
        ("python3 -c pass", ["python3", "-c", "pass"]),
        ("java -version (JVM floor)", ["java", "-version"]),
    ]
    for label, cmd in cases:
        if not shutil.which(cmd[0]):
            print(f"  skip {label} (not installed)")
            continue
        samples = []
        for _ in range(5):
            t0 = time.perf_counter()
            subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
            samples.append((time.perf_counter() - t0) * 1000.0)
        print(f"  {label:30s} min={min(samples):5.1f}ms avg={sum(samples)/len(samples):5.1f}ms")


def atomic_write_json(path: Path, data: dict):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def spike_journaling_and_idempotency():
    print("\n=== Spike 1B: Atomic Status + Journaling Inventory + Idempotency ===")
    with tempfile.TemporaryDirectory(prefix="bb-flux-spike-") as td:
        root = Path(td)
        status_path = root / "state" / "status.json"
        home = root / "home"
        home.mkdir()

        # Unmanaged file must never be touched
        unmanaged = home / "personal.txt"
        unmanaged.write_text("keep-me\n", encoding="utf-8")

        status = {"ready": False, "suspended": False, "last_applied_rev": None, "inventory": []}
        atomic_write_json(status_path, status)

        # Simulate rev-2: valid file A followed by unwritable target B (directory in place of file)
        file_a = home / "aliases.sh"
        broken_b = home / "broken_dir"
        broken_b.mkdir()  # writing a file to a directory path fails with IsADirectoryError

        def reconcile(rev, resources):
            st = json.loads(status_path.read_text(encoding="utf-8"))
            inv = set(st["inventory"])
            writes = 0
            try:
                for res in resources:
                    p = Path(res["path"])
                    if p.exists() and p.is_file() and p.read_text(encoding="utf-8") == res["content"]:
                        inv.add(str(p))
                        continue
                    p.write_text(res["content"], encoding="utf-8")
                    writes += 1
                    # Journal immediately into persisted inventory (D4)
                    inv.add(str(p))
                    st["inventory"] = sorted(inv)
                    atomic_write_json(status_path, st)
                target_inv = {res["path"] for res in resources}
                pruned = []
                for orphan in sorted(inv - target_inv):
                    op = Path(orphan)
                    if op.exists():
                        op.unlink()
                        pruned.append(orphan)
                st.update({
                    "ready": True,
                    "last_applied_rev": rev,
                    "last_attempted_rev": rev,
                    "inventory": sorted(target_inv),
                    "error": None,
                })
                atomic_write_json(status_path, st)
                return True, writes, pruned
            except Exception as exc:
                st.update({
                    "ready": False,
                    "last_attempted_rev": rev,
                    "inventory": sorted(inv),
                    "error": str(exc),
                })
                atomic_write_json(status_path, st)
                return False, writes, []

        ok1, w1, _ = reconcile("rev-102", [
            {"path": str(file_a), "content": "alias ll='ls -la'\n"},
            {"path": str(broken_b), "content": "cannot-write\n"},
        ])
        st1 = json.loads(status_path.read_text(encoding="utf-8"))
        assert not ok1 and w1 == 1
        assert st1["ready"] is False
        assert st1["last_applied_rev"] is None
        assert str(file_a) in st1["inventory"], "file_a must be journaled even after partial failure"
        print("  ok  partial failure preserved last_applied_rev=None and journaled file_a")

        # Next revision removes broken_b AND file_a -> file_a must be pruned cleanly!
        ok2, w2, pruned2 = reconcile("rev-103", [])
        st2 = json.loads(status_path.read_text(encoding="utf-8"))
        assert ok2 and not file_a.exists() and str(file_a) in pruned2
        assert unmanaged.exists() and unmanaged.read_text(encoding="utf-8") == "keep-me\n"
        print("  ok  retry pruned journaled file_a while leaving unmanaged personal.txt untouched")

        # Idempotency check: apply twice -> second pass has 0 writes
        file_c = home / "env.sh"
        ok3, w3, _ = reconcile("rev-104", [{"path": str(file_c), "content": "export EDITOR=nvim\n"}])
        ok4, w4, _ = reconcile("rev-104", [{"path": str(file_c), "content": "export EDITOR=nvim\n"}])
        assert ok3 and w3 == 1 and ok4 and w4 == 0
        print("  ok  idempotency verified: pass 1 writes=1, pass 2 writes=0")


def spike_brewfile_and_q9_guard():
    print("\n=== Spike 1C: Deterministic Per-Profile Brewfile + Q9 Elevation Guard ===")
    catalog = [
        {"kind": "tap", "name": "borkdude/brew", "profiles": {"workstation", "compact"}},
        {"kind": "brew", "name": "borkdude/brew/babashka", "profiles": {"workstation", "compact"}},
        {"kind": "brew", "name": "ripgrep", "profiles": {"workstation", "compact"}},
        {"kind": "cask", "name": "ghostty", "profiles": {"workstation"}, "requires_elevation": False},
        {"kind": "cask", "name": "some-pkg-driver", "profiles": {"workstation"}, "requires_elevation": True},
    ]

    def generate_brewfile(items, profile, allow_manual=False):
        matched = [r for r in items if profile in r["profiles"]]
        elevated = [r["name"] for r in matched if r.get("requires_elevation")]
        if elevated and not allow_manual:
            raise PermissionError(f"Q9 refusal: elevated resource(s) {elevated} must be installed manually")
        lines = []
        order = {"tap": 0, "brew": 1, "cask": 2}
        for r in sorted(matched, key=lambda x: (order[x["kind"]], x["name"])):
            if not r.get("requires_elevation"):
                lines.append(f'{r["kind"]} "{r["name"]}"')
        return "\n".join(lines) + "\n"

    # Workstation profile contains elevated pkg cask -> must refuse before touching disk
    try:
        generate_brewfile(catalog, "workstation")
        raise AssertionError("expected Q9 refusal")
    except PermissionError as err:
        print(f"  ok  workstation pre-flight rejected elevated cask: {err}")

    # Compact profile has only unprivileged entries -> deterministic Brewfile generated
    bf1 = generate_brewfile(catalog, "compact")
    bf2 = generate_brewfile(catalog, "compact")
    assert bf1 == bf2
    assert 'tap "borkdude/brew"' in bf1 and 'brew "ripgrep"' in bf1 and "ghostty" not in bf1
    print("  ok  compact profile produced deterministic unprivileged Brewfile:")
    for line in bf1.strip().splitlines():
        print(f"      {line}")


if __name__ == "__main__":
    bench_cold_start()
    spike_journaling_and_idempotency()
    spike_brewfile_and_q9_guard()
    print("\nALL SPIKE CHECKS PASSED")
