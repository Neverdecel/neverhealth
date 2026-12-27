"""Export a snapshot of the DuckDB database to ui/mockups/data.js for the local UI mockups.

Everything stays on this machine: the pages are plain files that load data.js with a
<script> tag (works from file://, no server, no network). data.js is gitignored.

    uv run python ui/export_data.py                  # synthetic demo data (data-demo/)
    uv run python ui/export_data.py --data-dir data  # your own data

Times inside a "row" are minutes after 12:00 on the day before the row's date, so the
night that belongs to a date (wake-up date) sits in one piece in the middle of its row.
"""

from __future__ import annotations

import argparse
import json
import math
from datetime import date, datetime, timedelta
from pathlib import Path

import duckdb

from neverhealth import flags as fl
from neverhealth import notes as nt
from neverhealth.store import RawStore

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "ui" / "mockups" / "data.js"
BIN_MIN = 5
STAGES = {"wake": 0, "rem": 1, "light": 2, "deep": 3}

DAILY = [
    "date", "steps", "active_s", "sleep_start", "sleep_end", "sleep_s", "light_s", "deep_s", "rem_s",
    "sleep_score", "continuity", "sleep_cycles", "total_interruption_s", "night_hr_avg", "night_hrv_rmssd_ms",
    "night_breathing_rate", "ans_charge", "cardio_load", "cardio_load_ratio", "cardio_load_status",
    "skin_temp_deviation_c", "exercises", "exercise_s", "note", "tags",
]


def row_origin(d: date) -> datetime:
    return datetime.combine(d - timedelta(days=1), datetime.min.time()) + timedelta(hours=12)


def minutes(ts: datetime | None, d: date) -> float | None:
    return None if ts is None else round((ts - row_origin(d)).total_seconds() / 60, 1)


def clean(v: object) -> object:
    if isinstance(v, float):
        return None if math.isnan(v) else round(v, 2)
    if isinstance(v, datetime):
        return v.strftime("%Y-%m-%dT%H:%M")
    if isinstance(v, date):
        return v.isoformat()
    if isinstance(v, list):
        return [clean(x) for x in v]
    return v


def stage_code(name: str | None) -> int:
    n = (name or "").lower()
    if "wake" in n:
        return STAGES["wake"]
    if "deep" in n:
        return STAGES["deep"]
    if n == "rem" or n.startswith("rem"):
        return STAGES["rem"]
    return STAGES["light"]


def export(data_dir: Path, out: Path) -> dict:
    con = duckdb.connect(str(data_dir / "neverhealth.duckdb"), read_only=True)
    q = lambda sql: con.execute(sql).fetchall()  # noqa: E731

    daily = []
    for row in q(f"SELECT {', '.join(DAILY)} FROM daily ORDER BY date"):
        rec = dict(zip(DAILY, row))
        d = rec["date"]
        rec["sleep_start_m"] = minutes(rec["sleep_start"], d)
        rec["sleep_end_m"] = minutes(rec["sleep_end"], d)
        daily.append({k: clean(v) for k, v in rec.items()})

    nights: dict[str, dict] = {}
    for d, start, end, stage in q("SELECT date, ts_start, ts_end, stage_name FROM sleep_hypnogram ORDER BY date, ts_start"):
        nights.setdefault(d.isoformat(), {"stages": [], "hr": [], "hrv": []})["stages"].append(
            [minutes(start, d), minutes(end, d), stage_code(stage)])
    for table, col, key in [("sleep_hr", "hr", "hr"), ("recharge_hrv", "hrv_ms", "hrv")]:
        for d, ts, v in q(f"SELECT date, ts, {col} FROM {table} WHERE {col} IS NOT NULL ORDER BY date, ts"):
            nights.setdefault(d.isoformat(), {"stages": [], "hr": [], "hrv": []})[key].append([minutes(ts, d), round(v, 1)])

    # 24/7 heart rate in 5-minute bins, one row per wake-up date (12:00 the day before -> 12:00).
    # The Loop leaves holes in continuous HR during workouts; the workout's own samples fill them.
    bins = q(f"""
        WITH hr AS (
            SELECT ts, hr FROM continuous_hr
            UNION ALL SELECT ts, value FROM exercise_samples WHERE sample_name = 'heart_rate'
        )
        SELECT CAST(ts + INTERVAL 12 HOUR AS DATE) AS row_date,
               CAST((hour(ts + INTERVAL 12 HOUR) * 60 + minute(ts + INTERVAL 12 HOUR)) // {BIN_MIN} AS INTEGER) AS bin,
               avg(hr)
        FROM hr GROUP BY ALL ORDER BY 1, 2""")
    hr_grid: dict = {"bin_min": BIN_MIN, "start": None, "rows": []}
    if bins:
        first, last = bins[0][0], bins[-1][0]
        n_days = (last - first).days + 1
        rows = [[0] * (1440 // BIN_MIN) for _ in range(n_days)]
        for d, b, hr in bins:
            rows[(d - first).days][b] = round(hr)
        hr_grid.update(start=first.isoformat(), rows=rows)

    baselines = [
        [d.isoformat(), m, clean(v), clean(b), clean(s), n]
        for d, m, v, b, s, n in q("SELECT date, metric, value, baseline, spread, n_baseline FROM day_baselines ORDER BY date")
    ]

    exercises = [
        {"start": clean(s), "duration_s": clean(dur), "sport": sport, "hr_avg": clean(hr), "load": clean(load)}
        for s, dur, sport, hr, load in q(
            "SELECT start_time, duration_s, coalesce(detailed_sport_info, sport), hr_avg, training_load FROM exercises ORDER BY start_time")
    ]

    notes = nt.load_all(data_dir / "notes.txt", RawStore(data_dir / "raw"))
    episodes = [
        {
            "start": e.start.isoformat(), "end": e.end.isoformat(),
            "flags": [[f.metric.name, round(f.value, 2), round(f.baseline, 2), round(f.z, 2)] for f in e.worst_per_metric()],
            "notes": [n.text for n in e.notes],
        }
        for e in fl.episodes(fl.load_flags(con), notes)
    ]

    payload = {
        "source": "demo" if data_dir.name == "data-demo" else "eigen data",
        "generated_at": datetime.now().strftime("%Y-%m-%dT%H:%M"),
        "metrics": {
            m.name: {"label": m.label, "unit": m.unit, "direction": m.direction, "decimals": m.decimals}
            for m in fl.METRICS
        },
        "min_baseline_days": fl.MIN_BASELINE_DAYS,
        "threshold": fl.THRESHOLD,
        "daily": daily,
        "nights": nights,
        "hr_grid": hr_grid,
        "baselines": baselines,
        "exercises": exercises,
        "episodes": episodes,
    }
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("window.NH = " + json.dumps(payload, separators=(",", ":")) + ";\n")
    return payload


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--data-dir", default="data-demo", help="data directory holding neverhealth.duckdb (default: data-demo)")
    ap.add_argument("--out", default=str(OUT))
    args = ap.parse_args()
    data_dir = (ROOT / args.data_dir).resolve() if not Path(args.data_dir).is_absolute() else Path(args.data_dir)
    if not (data_dir / "neverhealth.duckdb").exists():
        raise SystemExit(f"Geen database in {data_dir}. Draai eerst `uv run neverhealth demo` of `uv run neverhealth build`.")
    p = export(data_dir, Path(args.out))
    size = Path(args.out).stat().st_size / 1024
    print(f"{args.out}: {len(p['daily'])} dagen, {len(p['nights'])} nachten, {len(p['episodes'])} opvallende periodes ({size:.0f} KB)")


if __name__ == "__main__":
    main()
