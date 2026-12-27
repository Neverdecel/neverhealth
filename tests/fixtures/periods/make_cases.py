"""Write the shared cases of the unusual periods for tests/test_periods.py and PeriodsTest.kt.

Run: uv run python tests/fixtures/periods/make_cases.py

All data is synthetic. This script does NOT import neverhealth.flags. The expected periods of the small cases are written
by hand from docs/scores.md, "Unusual periods". Only the long case has calculated ones, from a separate calculation here.
The rows have the names of the columns of the table `scores`.
"""

from __future__ import annotations

import json
import random
from datetime import date, timedelta
from pathlib import Path
from statistics import median

HERE = Path(__file__).parent
DAY = date(2026, 11, 1)  # the first day after the history
USUAL = {"hrv_ms": 50.0, "rhr_bpm": 55.0, "resp_rate": 14.0, "sleep": 80, "asleep_s": 27000.0, "skin_temp_c": 34.0}
# metric: (column, divisor, direction, smallest spread)
METRICS = {
    "night_hrv": ("hrv_ms", 1, -1, 3.0), "night_hr": ("rhr_bpm", 1, 1, 1.5), "night_breathing": ("resp_rate", 1, 1, 0.4),
    "sleep": ("sleep", 1, -1, 4.0), "sleep_duration": ("asleep_s", 3600, -1, 0.4), "skin_temp": ("skin_temp_c", 1, 1, 0.15),
}


def row(d: date, **change) -> dict:
    return {"date": d.isoformat(), **USUAL, **change}


def history(n: int = 28) -> list[dict]:
    """[n] equal nights before DAY: the spread is then the smallest one of each metric."""
    return [row(DAY - timedelta(days=i)) for i in range(n, 0, -1)]


def days(changes: dict[int, dict], n: int = 10) -> list[dict]:
    """The nights from DAY on. The day number gives the change; the other nights are usual."""
    return [row(DAY + timedelta(days=i), **changes.get(i, {})) for i in range(n)]


def period(start: int, end: int, *worst: tuple[str, float, float, float]) -> dict:
    return {"start": (DAY + timedelta(days=start)).isoformat(), "end": (DAY + timedelta(days=end)).isoformat(),
            "worst": [{"metric": m, "value": v, "normal": b, "z": z} for m, v, b, z in worst]}


def calculate(rows: list[dict]) -> list[dict]:
    by_date = {date.fromisoformat(r["date"]): r for r in rows}
    flagged: dict[date, dict[str, tuple[float, float, float]]] = {}
    for d, r in by_date.items():
        for name, (column, divisor, direction, floor) in METRICS.items():
            before = [by_date[p][column] / divisor for i in range(1, 29)
                      if (p := d - timedelta(days=i)) in by_date and by_date[p].get(column) is not None]
            if r.get(column) is None or len(before) < 14:
                continue
            value, normal = r[column] / divisor, median(before)
            z = (value - normal) / max(1.4826 * median(abs(v - normal) for v in before), floor)
            if direction * z >= 2 - 1e-9:
                flagged.setdefault(d, {})[name] = (value, normal, z)
    groups: list[list[date]] = []
    for d in sorted(flagged):
        if len(flagged[d]) < 2 and max(abs(z) for _, _, z in flagged[d].values()) < 3 - 1e-9:
            continue
        if groups and (d - groups[-1][-1]).days <= 2:
            groups[-1].append(d)
        else:
            groups.append([d])
    out = []
    for g in groups:
        worst: dict[str, tuple[float, float, float]] = {}
        for d in g:
            for name, f in flagged[d].items():
                if name not in worst or abs(f[2]) > abs(worst[name][2]):
                    worst[name] = f
        out.append({"start": g[0].isoformat(), "end": g[-1].isoformat(), "worst": [
            {"metric": m, "value": v, "normal": b, "z": z} for m, (v, b, z) in sorted(worst.items(), key=lambda x: -abs(x[1][2]))]})
    return out


def long_case() -> dict:
    """200 nights with gaps, missing values and three bad times."""
    rnd = random.Random(7)
    rows = []
    for i in range(200):
        d = DAY - timedelta(days=100 - i)
        if rnd.random() < 0.06 or 60 <= i < 72:  # the band was off
            continue
        bad = 1.0 if i in (45, 46, 47, 110, 111, 150) else 0.0
        r = {
            "date": d.isoformat(), "hrv_ms": round(rnd.gauss(50, 5) - 17 * bad), "rhr_bpm": round(rnd.gauss(55, 2) + 9 * bad),
            "resp_rate": round(rnd.gauss(14, 0.3) + 1.6 * bad, 1), "sleep": max(0, min(100, round(rnd.gauss(78, 8) - 20 * bad))),
            "asleep_s": rnd.randrange(400, 500) * 60 - 3600 * bad, "skin_temp_c": round(rnd.gauss(34.2, 0.15) + 0.7 * bad, 2),
        }
        for column in list(USUAL):
            if rnd.random() < 0.04:
                r[column] = None
        rows.append(r)
    periods = calculate(rows)
    assert len(periods) >= 3, periods
    return {"name": "200 nights with gaps", "rows": rows, "periods": periods}


# In the usual history, 2 spreads are: HRV 44, heart rate 58, breathing 14.8, Sleep 72, sleep time 6.7 h, skin 34.3 °C.
CASES = [
    {"name": "a usual time has no period", "rows": history() + days({}), "periods": []},
    {"name": "one weak deviation is not enough", "rows": history() + days({2: {"hrv_ms": 43.0}}), "periods": []},
    {"name": "one strong deviation is enough", "rows": history() + days({2: {"hrv_ms": 38.0}}),
     "periods": [period(2, 2, ("night_hrv", 38.0, 50.0, -4.0))]},
    {"name": "a value exactly on the strong limit", "rows": history() + days({2: {"hrv_ms": 41.0}}),
     "periods": [period(2, 2, ("night_hrv", 41.0, 50.0, -3.0))]},
    {"name": "two weak deviations on one day", "rows": history() + days({2: {"hrv_ms": 42.5, "rhr_bpm": 58.3}}),
     "periods": [period(2, 2, ("night_hrv", 42.5, 50.0, -2.5), ("night_hr", 58.3, 55.0, 2.2))]},
    {"name": "values exactly on the weak limits, with a last digit that is not exact",
     "rows": history() + days({2: {"skin_temp_c": 34.3, "resp_rate": 14.8}}),
     "periods": [period(2, 2, ("skin_temp", 34.3, 34.0, 2.0), ("night_breathing", 14.8, 14.0, 2.0))]},
    {"name": "a better value is not a deviation",
     "rows": history() + days({2: {"hrv_ms": 80.0, "rhr_bpm": 45.0, "sleep": 100, "asleep_s": 36000.0}}), "periods": []},
    {"name": "one usual day does not split a period", "rows": history() + days({2: {"rhr_bpm": 61.0}, 4: {"rhr_bpm": 64.0}}),
     "periods": [period(2, 4, ("night_hr", 64.0, 55.0, 6.0))]},
    {"name": "two usual days split it", "rows": history() + days({2: {"rhr_bpm": 61.0}, 5: {"rhr_bpm": 64.0}}),
     "periods": [period(2, 2, ("night_hr", 61.0, 55.0, 4.0)), period(5, 5, ("night_hr", 64.0, 55.0, 6.0))]},
    {"name": "a weak day between does not count, but the period goes on",
     "rows": history() + days({2: {"rhr_bpm": 61.0}, 3: {"sleep": 71}, 4: {"sleep": 60}}),
     "periods": [period(2, 4, ("sleep", 60.0, 80.0, -5.0), ("night_hr", 61.0, 55.0, 4.0))]},
    {"name": "13 nights are not enough for a normal", "rows": history(13) + days({0: {"hrv_ms": 20.0}}, 1), "periods": []},
    {"name": "14 nights are enough", "rows": history(14) + days({0: {"hrv_ms": 20.0}}, 1),
     "periods": [period(0, 0, ("night_hrv", 20.0, 50.0, -10.0))]},
    {"name": "nights of more than 28 days ago do not count",
     "rows": history(16) + [row(DAY + timedelta(days=15), hrv_ms=20.0)], "periods": []},
    {"name": "a missing value is not a deviation", "rows": history() + days({2: {"hrv_ms": None, "rhr_bpm": 58.3}}), "periods": []},
    {"name": "a day with only a load has no night", "rows": history() + [{"date": DAY.isoformat(), "load": 90}], "periods": []},
    long_case(),
]

if __name__ == "__main__":
    text = ",\n".join(json.dumps(c, ensure_ascii=False) for c in CASES)
    (HERE / "cases.json").write_text(f"[\n{text}\n]\n")
