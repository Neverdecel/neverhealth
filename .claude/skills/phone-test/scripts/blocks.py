"""Show the activity blocks of the band for each day: start time, first activity class, and the time
of the second class. Each sync starts a new block; the first class is often SLEEP for ~6 minutes.

Usage: python3 -I blocks.py DIR   (DIR has ble_activity_samples/: the local copy, a sample, or data/raw)
"""

import json
import sys
from pathlib import Path

for f in sorted((Path(sys.argv[1]) / "ble_activity_samples").glob("*.json")):
    items = json.loads(f.read_text())["data"]
    blocks = sorted((b for item in items for b in item.get("polarActivitySamplesDataList") or []),
                    key=lambda b: b["startTime"])
    parts = []
    for b in blocks:
        info = b.get("activityInfoList") or []
        first = info[0]["activityClass"] if info else "-"
        second = f" > {info[1]['timeStamp'][11:16]}" if len(info) > 1 else ""
        parts.append(f"{b['startTime'][11:16]} {first}{second}")
    print(f"{f.stem}: {len(blocks)} blocks")
    for p in parts:
        print(f"  {p}")
