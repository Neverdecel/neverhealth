"""Make a sample directory from the real band data, for the screen mockups (-Psample=DIR).

Usage: uv run python -I sample.py OUT_DIR
- Copies data/raw/ble_* to OUT_DIR.
- Adds ble_hr247 records from the AccessLink continuous_hr data. While Polar Flow was installed, Flow
  deleted the 24/7 heart rate on the band; this fills the gaps.
OUT_DIR holds health data: it must be outside the repository (use the scratchpad).
"""

import json
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
RAW = ROOT / "data/raw"

out = Path(sys.argv[1]).resolve()
if out == ROOT or ROOT in out.parents:
    sys.exit(f"Refused: {out} is in the repository. Use the scratchpad.")
if out.exists():
    shutil.rmtree(out)
out.mkdir(parents=True)
for kind in sorted(RAW.glob("ble_*")):
    if kind.name == "ble_auto_raw":
        continue  # raw files of the band: the app does not read them
    shutil.copytree(kind, out / kind.name)
(out / "ble_hr247").mkdir(exist_ok=True)
for f in sorted((RAW / "continuous_hr").glob("*.json")):
    date = f.stem
    blocks = [{"hrSamples": [s["heart_rate"]], "startTime": s["sample_time"] + ".000"}
              for s in json.loads(f.read_text())["data"].get("heart_rate_samples", [])]
    own = out / "ble_hr247" / f.name
    if own.exists():
        for day in json.loads(own.read_text())["data"]:
            blocks += day.get("samples", [])
    blocks.sort(key=lambda b: b["startTime"])
    own.write_text(json.dumps({"kind": "ble_hr247", "key": date, "source": "sample",
                               "data": [{"date": date, "samples": blocks}]}))
print(f"{out}: {', '.join(sorted(p.name for p in out.iterdir()))}")
