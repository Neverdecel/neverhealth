"""Parity check of the scores: the phone code and the laptop code on the same band records.

Usage: uv run python -I parity.py OUT_DIR [--sample SAMPLE_DIR] [--now 2026-11-10T19:45] [--body '{"from": ..., "maxHr": ...}']
1. Without --sample, the Android test writes the synthetic person (Fixtures.kt) to OUT_DIR.
   With --sample (from sample.py), OUT_DIR gets a copy of the band records of the sample.
2. ScoreParityTest calculates the score rows with Scores.kt/ScoreRows.kt and writes them to OUT_DIR/_phone_scores.
3. The laptop adds physical_info (rest 60, max 190, VO2max 45, male, as the test), builds a database from OUT_DIR, and
   compares each column of its `scores` table with the rows of the phone.
--body is one synthetic body setting (docs/scores.md, "Body settings"). Both sides use it.
Exit 1 when a value differs. OUT_DIR can hold health data: it must be outside the repository.
"""

import argparse
import json
import math
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
TOL = 1e-6

ap = argparse.ArgumentParser()
ap.add_argument("out")
ap.add_argument("--sample")
ap.add_argument("--now")
ap.add_argument("--body")
args = ap.parse_args()

out = Path(args.out).resolve()
if out == ROOT or ROOT in out.parents:
    sys.exit(f"Refused: {out} is in the repository. Use the scratchpad.")
if out.exists():
    shutil.rmtree(out)
out.mkdir(parents=True)
if args.sample:
    for kind in sorted(Path(args.sample).glob("ble_*")):
        shutil.copytree(kind, out / kind.name)

if args.body:
    setting = json.loads(args.body)
    (out / "body_settings").mkdir()
    (out / "body_settings" / f"{setting['from']}.json").write_text(json.dumps({"key": setting["from"], "data": setting}))

java = subprocess.run(["mise", "where", "java@temurin-17"], capture_output=True, text=True, check=True).stdout.strip()
cmd = ["./gradlew", "--no-daemon", "-q", ":app:testDebugUnitTest", "--rerun", "--tests", "*ScoreParityTest*", f"-Pparity={out}"]
if args.now:
    cmd.append(f"-PsampleNow={args.now}")
subprocess.run(cmd, cwd=ROOT / "android", env={**os.environ, "JAVA_HOME": java}, check=True)

import duckdb  # noqa: E402

from neverhealth import scores  # noqa: E402
from neverhealth.build import build_database  # noqa: E402
from neverhealth.store import RawStore  # noqa: E402

store = RawStore(out)
store.put("physical_info", "2026-01-01", {"resting_heart_rate": 60, "maximum_heart_rate": 190, "vo2_max": 45, "gender": "MALE"},
          source="parity")
build_database(store, out / "parity.duckdb")
con = duckdb.connect(str(out / "parity.duckdb"), read_only=True)
cols = [c for c, _ in scores.SCORE_COLUMNS]
laptop = {r[0]: dict(zip(cols, r)) for r in con.execute(f"SELECT {', '.join(cols)} FROM scores").fetchall()}
phone = scores.phone_rows(store)


def same(a, b) -> bool:
    if a is None or b is None:
        return a is None and b is None
    return math.isclose(float(a), float(b), rel_tol=TOL, abs_tol=TOL)


diffs = []
for d in sorted(set(laptop) | set(phone)):
    if d not in laptop or d not in phone:
        diffs.append(f"{d}: only on the {'laptop' if d in laptop else 'phone'}")
        continue
    for c in cols[2:]:
        if not same(laptop[d][c], phone[d].get(c)):
            diffs.append(f"{d} {c}: laptop {laptop[d][c]!r}, phone {phone[d].get(c)!r}")

if not laptop:
    sys.exit("Parity: no rows. The phone test did not run.")
filled = {c: sum(1 for r in laptop.values() if r[c] is not None) for c in ("sleep", "readiness", "load", "sleep_low", "energy", "physical_load", "rest_day_hr")}
print(f"{len(laptop)} laptop rows, {len(phone)} phone rows; values on the laptop: {filled}")
for line in diffs:
    print("  ≠", line)
print("Parity: OK" if not diffs else f"Parity: {len(diffs)} differences")
sys.exit(1 if diffs else 0)
