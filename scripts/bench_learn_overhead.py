#!/usr/bin/env python3
"""
Measure learn-run overhead vs baseline for each benchmark repo across all three
instrumentation modes (FULL, METHOD, MEMBER*).

For every repo × mode × run:
  1. baseline: mvn test -Dtestorder.skip=true
  2. learn:    mvn test -Dtestorder.mode=learn -Dtestorder.instrumentation.mode=<MODE>
               (index cleared between every learn run)

Results are written after every individual trial so progress survives interrupts.

CSV columns:
  repo, n_tests, mode, run, baseline_s, learn_s, overhead_pct, status

Usage:
    python3 scripts/bench_learn_overhead.py
    python3 scripts/bench_learn_overhead.py spring-petclinic jackson-core
    python3 scripts/bench_learn_overhead.py --runs 5 --out target/overhead.csv
"""
from __future__ import annotations

import argparse
import csv
import json
import os
import re
import shlex
import shutil
import statistics
import subprocess
import time
from pathlib import Path

ROOT_DIR    = Path(__file__).parent.parent.resolve()
THIRD_PARTY = ROOT_DIR / "third-party"
SCRIPTS_DIR = ROOT_DIR / "scripts"

PLUGIN_VERSION  = "0.1.0"
PLUGIN_GROUP    = "me.bechberger"
PLUGIN_ARTIFACT = "test-order-maven-plugin"

EXT_XML = """\
<?xml version="1.0" encoding="UTF-8"?>
<extensions>
  <extension>
    <groupId>{group}</groupId>
    <artifactId>{artifact}</artifactId>
    <version>{version}</version>
  </extension>
</extensions>
"""

DEFAULT_REPOS = [
    "commons-collections",
    "commons-io",
    "guava",
    "jackson-core",
    "logbook",
    "spring-ai",
    "spring-petclinic",
]

# MEMBER is the default mode (marked with * in output)
# Valid instrumentation modes: CLASS (class-level), METHOD (method-level), MEMBER (field+method, default)
MODES = ["CLASS", "METHOD", "MEMBER"]
DEFAULT_MODE = "MEMBER"

# Per-run timeout in seconds (20 min)
RUN_TIMEOUT = 20 * 60

FIELDNAMES = [
    "repo", "n_tests", "mode", "run",
    "baseline_wall_s", "learn_wall_s",
    "baseline_test_s", "learn_test_s",
    "overhead_pct", "status",
]

# ─── repo config helpers (mirrors bench_apfd.py) ─────────────────────────────

def _bash_fn(fn: str, repo: str) -> str:
    overrides_sh = SCRIPTS_DIR / "third-party-overrides.sh"
    if not overrides_sh.exists():
        return ""
    cmd = f"source {overrides_sh} && {fn} {repo}"
    r = subprocess.run(
        ["bash", "-c", cmd],
        capture_output=True, text=True,
        cwd=str(THIRD_PARTY / repo),
    )
    return r.stdout.strip()

def repo_module(repo: str) -> str:
    return _bash_fn("detect_module_override", repo)

def repo_extra_args(repo: str) -> list[str]:
    parts: list[str] = []
    for fn in ("detect_bench_extra_args", "detect_extra_mvn_args", "detect_compiler_args"):
        out = _bash_fn(fn, repo)
        if out:
            parts.append(out)
    return shlex.split(" ".join(parts)) if parts else []

def repo_java_home(repo: str) -> str:
    return _bash_fn("detect_maven_java_home", repo)

def repo_already_configured(repo: str) -> bool:
    return _bash_fn("detect_plugin_already_configured", repo) == "true"

def inject_plugin(repo: str) -> tuple[bool, str | None]:
    """Injects the test-order extension and returns (injected, original_xml).
    original_xml is the prior extensions.xml content when a pre-existing file
    was merged, else None. The caller must restore it in a finally block."""
    if repo_already_configured(repo):
        return False, None
    mvn_dir  = THIRD_PARTY / repo / ".mvn"
    ext_file = mvn_dir / "extensions.xml"
    original = ext_file.read_text() if ext_file.exists() else None
    if original is not None and PLUGIN_ARTIFACT in original:
        return False, None
    mvn_dir.mkdir(exist_ok=True)
    if original is not None:
        # Merge: preserve existing extensions, append test-order
        merged = original.replace("</extensions>",
            EXT_XML.format(group=PLUGIN_GROUP, artifact=PLUGIN_ARTIFACT,
                           version=PLUGIN_VERSION) + "\n</extensions>")
        ext_file.write_text(merged)
        return True, original
    ext_file.write_text(EXT_XML.format(
        group=PLUGIN_GROUP, artifact=PLUGIN_ARTIFACT, version=PLUGIN_VERSION,
    ))
    return True, None

def build_base_args(repo: str) -> tuple[list[str], dict]:
    module    = repo_module(repo)
    extra     = repo_extra_args(repo)
    java_home = repo_java_home(repo)

    base = [
        "-B",
        "-Denforcer.skip=true",
        "-Drat.skip=true",
        "-Djacoco.skip=true",
        "-Dmaven.build.cache.enabled=false",
        "-Dmaven.test.failure.ignore=true",
    ]
    base.extend(extra)
    if module and module != "NONE":
        base.extend(["-pl", module, "-am"])

    env: dict = {}
    if java_home:
        env["JAVA_HOME"] = java_home
    return base, env

# ─── run helpers ─────────────────────────────────────────────────────────────

def run_mvn(repo: str, args: list[str], env_extra: dict, log: Path) -> tuple[float, str]:
    """Run maven; return (wall_seconds, status) where status is 'ok', 'timeout', or 'error'."""
    log.parent.mkdir(parents=True, exist_ok=True)
    env = os.environ.copy()
    env.update(env_extra)
    t0 = time.monotonic()
    try:
        with open(log, "w") as lf:
            result = subprocess.run(
                ["mvn"] + args,
                cwd=str(THIRD_PARTY / repo),
                stdout=lf, stderr=lf,
                env=env, timeout=RUN_TIMEOUT,
            )
        elapsed = time.monotonic() - t0
        # Maven returns 0 even on test failures (maven.test.failure.ignore=true),
        # but returns non-zero on plugin errors (e.g. unsupported parallel mode).
        if result.returncode != 0:
            return elapsed, "error"
        return elapsed, "ok"
    except subprocess.TimeoutExpired:
        return time.monotonic() - t0, "timeout"

def count_tests_from_log(log: Path) -> tuple[int, float]:
    """
    Parse surefire output from a Maven log.
    Returns (n_test_classes, total_test_seconds).
    Folds Outer$Inner into their outer class (same as bench_apfd.py).
    """
    seen: set[str] = set()
    total_s = 0.0
    TIME_RE = re.compile(
        r'Tests run:.*Time elapsed:\s*([\d.]+)\s*s.*-- in\s+(\S+)', re.IGNORECASE
    )
    try:
        for line in log.read_text(errors="replace").splitlines():
            m = TIME_RE.search(line)
            if m:
                elapsed = float(m.group(1))
                cls = m.group(2)
                outer = cls.split('$')[0]
                seen.add(outer)
                total_s += elapsed
    except Exception:
        pass
    return len(seen), round(total_s, 2)

# ─── CSV flushing writer ──────────────────────────────────────────────────────

class LiveCSV:
    def __init__(self, path: Path) -> None:
        self.path = path
        path.parent.mkdir(parents=True, exist_ok=True)
        self._written_header = path.exists() and path.stat().st_size > 0
        self._fh = open(path, "a", newline="")
        self._writer = csv.DictWriter(self._fh, fieldnames=FIELDNAMES)
        if not self._written_header:
            self._writer.writeheader()
            self._fh.flush()

    def write(self, row: dict) -> None:
        self._writer.writerow(row)
        self._fh.flush()

    def close(self) -> None:
        self._fh.close()

# ─── core benchmark ──────────────────────────────────────────────────────────

def bench(repos: list[str], runs: int, out_path: Path) -> None:
    log_dir = Path("/tmp/bench-learn-overhead-logs")
    csv_out = LiveCSV(out_path)

    try:
        for repo in repos:
            repo_dir = THIRD_PARTY / repo
            # Containment: the resolved path must stay under THIRD_PARTY.
            if not repo_dir.resolve().is_relative_to(THIRD_PARTY.resolve()):
                print(f"SKIP {repo}: resolves outside third-party/")
                continue
            if not repo_dir.is_dir():
                print(f"SKIP {repo}: not found in third-party/")
                continue

            injected, original_xml = inject_plugin(repo)
            backup_dir = repo_dir / ".test-order-benchmark-backup"
            live_dir = repo_dir / ".test-order"
            try:
                # Back up pre-existing state so the benchmark can restore it.
                if live_dir.exists():
                    shutil.copytree(live_dir, backup_dir, dirs_exist_ok=True)
                base_args, env = build_base_args(repo)
                n_tests = -1

                print(f"\n{'='*60}")
                print(f"  {repo}")
                print(f"{'='*60}")

                for run_i in range(1, runs + 1):
                    # ── baseline (once per run, shared across modes) ──
                    bl_log  = log_dir / repo / f"baseline_run{run_i}.log"
                    bl_args = base_args + ["test", "-Dtestorder.skip=true"]
                    print(f"  [run {run_i}/{runs}] baseline ...", end="", flush=True)
                    bl_wall, bl_status = run_mvn(repo, bl_args, env, bl_log)
                    bl_n, bl_test_s = count_tests_from_log(bl_log)
                    if n_tests < 0 and bl_n > 0:
                        n_tests = bl_n
                    print(f" wall={bl_wall:.1f}s  tests={bl_test_s:.1f}s  ({bl_status})")

                    if bl_status in ("timeout", "error"):
                        for mode in MODES:
                            csv_out.write({
                                "repo": repo, "n_tests": n_tests, "mode": mode,
                                "run": run_i,
                                "baseline_wall_s": round(bl_wall, 2), "learn_wall_s": "",
                                "baseline_test_s": bl_test_s,         "learn_test_s": "",
                                "overhead_pct": "", "status": f"baseline_{bl_status}",
                            })
                        continue

                    # ── learn run per mode ──
                    for mode in MODES:
                        # Remove only the benchmark-created index, restoring any
                        # backed-up pre-existing state (state.lz4 has run history).
                        if backup_dir.exists():
                            if live_dir.exists():
                                shutil.rmtree(live_dir)
                            shutil.copytree(backup_dir, live_dir, dirs_exist_ok=True)
                        elif live_dir.exists():
                            shutil.rmtree(live_dir)

                        learn_log  = log_dir / repo / f"learn_{mode}_run{run_i}.log"
                        learn_args = base_args + [
                            "test",
                            "-Dtestorder.mode=learn",
                            f"-Dtestorder.instrumentation.mode={mode}",
                        ]
                        label = f"{mode}{'*' if mode == DEFAULT_MODE else ' '}"
                        print(f"  [run {run_i}/{runs}] learn {label} ...", end="", flush=True)
                        learn_wall, status = run_mvn(repo, learn_args, env, learn_log)
                        _, learn_test_s = count_tests_from_log(learn_log)

                        # overhead based on total wall time (compile + test + everything)
                        if status == "ok":
                            overhead_pct = round((learn_wall - bl_wall) / bl_wall * 100, 1)
                        else:
                            overhead_pct = ""

                        print(f" wall={learn_wall:.1f}s  tests={learn_test_s:.1f}s  overhead={overhead_pct}%  ({status})")

                        csv_out.write({
                            "repo":             repo,
                            "n_tests":          n_tests,
                            "mode":             mode,
                            "run":              run_i,
                            "baseline_wall_s":  round(bl_wall, 2),
                            "learn_wall_s":     round(learn_wall, 2) if status == "ok" else "",
                            "baseline_test_s":  bl_test_s,
                            "learn_test_s":     learn_test_s if status == "ok" else "",
                            "overhead_pct":     overhead_pct,
                            "status":           status,
                        })
            finally:
                # Restore pre-existing state after all trials for this repo.
                if backup_dir.exists():
                    if live_dir.exists():
                        shutil.rmtree(live_dir)
                    shutil.copytree(backup_dir, live_dir, dirs_exist_ok=True)
                    shutil.rmtree(backup_dir)
                # Restore the original extensions.xml if we injected.
                if injected:
                    ext_file = repo_dir / ".mvn" / "extensions.xml"
                    if original_xml is not None:
                        ext_file.write_text(original_xml)
                    else:
                        ext_file.unlink(missing_ok=True)
    finally:
        csv_out.close()

    print(f"\nDone. Results → {out_path}")
    _print_summary(out_path)


def _aggregate(out_path: Path, trim: bool = False) -> tuple[list[str], dict, dict]:
    """
    Returns (repos_ordered, n_tests_map, data) where
    data[(repo, mode)] = {"mean": float, "se": float, "n": int}.
    Uses overhead_pct from CSV (wall-clock overhead vs baseline).
    Only 'ok' rows are included.
    If trim=True, drop the single min and max value before averaging (needs ≥3 ok runs).
    """
    from collections import defaultdict
    rows: list[dict] = []
    with open(out_path) as f:
        rows = list(csv.DictReader(f))

    raw: dict[tuple[str, str], list[float]] = defaultdict(list)
    n_tests_map: dict[str, int] = {}
    repo_order: list[str] = []
    for r in rows:
        repo = r["repo"]
        if repo not in repo_order:
            repo_order.append(repo)
        if r["status"] == "ok" and r.get("overhead_pct") not in ("", None):
            raw[(repo, r["mode"])].append(float(r["overhead_pct"]))
        nt = r.get("n_tests")
        if nt not in ("", "-1", None):
            n_tests_map[repo] = int(nt)

    data: dict[tuple[str, str], dict] = {}
    for key, vals in raw.items():
        working = sorted(vals)
        if trim and len(working) >= 3:
            working = working[1:-1]  # drop min and max
        n = len(working)
        mean = sum(working) / n
        se = statistics.stdev(working) / (n ** 0.5) if n > 1 else 0.0
        data[key] = {"mean": round(mean, 2), "se": round(se, 2), "n": n}

    return repo_order, n_tests_map, data


def _print_summary(out_path: Path, trim: bool = False) -> None:
    repo_order, n_tests_map, data = _aggregate(out_path, trim=trim)
    trim_note = " (trimmed min+max)" if trim else ""
    header = f"{'repo':<25} {'tests':>6}  " + "  ".join(
        f"{'*' if m == DEFAULT_MODE else ' '}{m:<7}" for m in MODES
    )
    print()
    print(header + trim_note)
    print("-" * len(header))
    for repo in repo_order:
        n = n_tests_map.get(repo, "?")
        cols = []
        for mode in MODES:
            d = data.get((repo, mode))
            if d:
                cols.append(f"{d['mean']:>6.1f}%  ")
            else:
                cols.append(f"{'n/a':>7}  ")
        print(f"{repo:<25} {str(n):>6}  {''.join(cols)}")
    print(f"\n* = default mode ({DEFAULT_MODE})")


def export_json(csv_path: Path, json_targets: list[Path], trim: bool = False) -> None:
    """
    Read the CSV and write aggregated JSON suitable for the LearnOverheadChart
    Vue component.  Written to every path in json_targets.

    Schema:
    {
      "repos": ["commons-collections", ...],
      "modes": ["FULL", "METHOD", "MEMBER"],
      "defaultMode": "MEMBER",
      "data": {
        "commons-collections": {
          "n_tests": 321,
          "FULL":   {"mean": 8.2, "se": 0.4, "n": 3},
          "METHOD": {"mean": 11.1, "se": 0.3, "n": 3},
          "MEMBER": {"mean": 12.9, "se": 0.5, "n": 3}
        },
        ...
      }
    }
    """
    repo_order, n_tests_map, agg = _aggregate(csv_path, trim=trim)
    out: dict = {
        "repos":       repo_order,
        "modes":       MODES,
        "defaultMode": DEFAULT_MODE,
        "data":        {},
    }
    for repo in repo_order:
        entry: dict = {"n_tests": n_tests_map.get(repo, -1)}
        for mode in MODES:
            d = agg.get((repo, mode))
            entry[mode] = d if d else None
        out["data"][repo] = entry

    payload = json.dumps(out, indent=2)
    for target in json_targets:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(payload)
        print(f"JSON → {target}")


# ─── entry point ─────────────────────────────────────────────────────────────

TALKS_DIR = ROOT_DIR / "talks"

def main() -> None:
    ap = argparse.ArgumentParser(
        description="Benchmark learn-run overhead per repo and instrumentation mode."
    )
    ap.add_argument("repos", nargs="*", default=DEFAULT_REPOS,
                    help="repos to benchmark (default: all 7)")
    ap.add_argument("--runs", type=int, default=3,
                    help="runs per repo×mode (default: 3)")
    ap.add_argument("--out", default="target/bench-learn-overhead.csv",
                    help="output CSV path")
    ap.add_argument("--export-json-only", action="store_true",
                    help="skip benchmarking; just re-export JSON from existing CSV")
    ap.add_argument("--trim", action="store_true",
                    help="drop min and max overhead value per (repo, mode) before averaging (needs ≥3 ok runs)")
    args = ap.parse_args()

    out_path = Path(args.out)

    if not args.export_json_only:
        # Fresh CSV each run — don't mix results from different invocations
        if out_path.exists():
            out_path.unlink()

    json_targets = [
        d / "public" / "bench-learn-overhead.json"
        for d in TALKS_DIR.iterdir()
        if d.is_dir() and (d / "slides.md").exists()
    ]

    if args.export_json_only:
        if not out_path.exists():
            print(f"ERROR: {out_path} not found. Run without --export-json-only first.")
            raise SystemExit(1)
        export_json(out_path, json_targets, trim=args.trim)
        _print_summary(out_path, trim=args.trim)
        return

    print(f"Benchmarking {len(args.repos)} repos × {len(MODES)} modes × {args.runs} runs")
    if args.trim:
        print("Aggregation: trimmed mean (drop min+max per series)")
    print(f"Timeout per run: {RUN_TIMEOUT//60} min")
    print(f"Output: {out_path}")
    bench(args.repos, args.runs, out_path)

    export_json(out_path, json_targets, trim=args.trim)
    _print_summary(out_path, trim=args.trim)


if __name__ == "__main__":
    main()
