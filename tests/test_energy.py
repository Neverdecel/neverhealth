"""Energy (docs/scores.md, "Energy"). The shared cases in tests/fixtures/scores/energy/ also run in EnergyTest.kt."""

from __future__ import annotations

import json
from datetime import date, datetime, timedelta
from pathlib import Path

import duckdb
import pytest

from neverhealth import energy, scores
from neverhealth.build import build_database
from neverhealth.store import RawStore

CASES = sorted((Path(__file__).parent / "fixtures" / "scores" / "energy").glob("*.json"))


def ts(s: str) -> datetime:
    return datetime.fromisoformat(s)


def inputs(case: dict) -> energy.Inputs:
    nights = {
        date.fromisoformat(n["date"]): energy.Night(
            date.fromisoformat(n["date"]), ts(n["start"]), ts(n["end"]), tuple((ts(a), ts(b)) for a, b in n["asleep"]))
        for n in case["nights"]
    }
    return energy.Inputs(
        nights,
        [(ts(a), ts(b), c) for a, b, c in case["activity"]],
        [(ts(t), float(hr)) for t, hr in case["samples"]],
        [(ts(a), ts(b)) for a, b in case["trainings"]],
        {date.fromisoformat(k): v for k, v in case.get("readiness_r", {}).items()},
        [(ts(t), float(m)) for t, m in case.get("met", [])],
    )


def near(want: float | None, got: float | None) -> None:
    if want is None:
        assert got is None
    else:
        assert got == pytest.approx(want, abs=1e-9)


def test_cases_exist() -> None:
    assert len(CASES) >= 4


@pytest.mark.parametrize("path", CASES, ids=lambda p: p.stem)
def test_shared_case(path: Path) -> None:
    case = json.loads(path.read_text())
    exp = case["expect"]
    d = date.fromisoformat(case["date"])
    inp = inputs(case)
    res = energy.energy_day(d, inp, case["hr_max"], vo2max=case.get("vo2max"))
    assert res.energy == exp["energy"]
    assert res.energy_low == exp["energy_low"]
    for k in ("load",):
        if k in exp:
            assert getattr(res, k) == exp[k], k
    for k in ("active_met_h", "hr_met_h", "hr_raised_limit"):
        if k in exp:
            near(exp[k], getattr(res, k))
    near(exp["physical_load"], res.physical_load)
    near(exp["raised_hr_min"], res.raised_hr_min)
    near(exp["rest_day_hr"], res.rest_day_hr)
    by_ts = {p.ts: p.energy for p in res.curve}
    for t, want in exp["at"].items():
        near(want, by_ts[ts(t)])
    if "settle" in exp:
        n = inp.night(d)
        assert n is not None and n.settle == ts(exp["settle"])
    if "night" in exp:
        n = inp.night(d)
        assert n is not None and [n.start, n.end] == [ts(t) for t in exp["night"]]


def test_mawt_as_published() -> None:
    """Wu and Wang (2002), MAWT = 26.12 e^(−4.81 x), hours."""
    got = [round(energy.mawt(x), 2) for x in (0.2, 0.25, 0.3, 0.4, 0.5, 0.7)]
    assert got == [9.98, 7.85, 6.17, 3.81, 2.36, 0.90]


def test_body_clock_peak_and_low() -> None:
    def c(h: int, m: int = 0) -> float:
        return energy.body_clock(datetime(2026, 1, 1, h, m))

    # The 24 h rhythm has its top at 18:00. With the 12 h rhythm, the day is high and the night low.
    assert c(18) == pytest.approx(1.0)  # cos(0) + 0.5 × cos(−π/2)
    assert min(range(24), key=c) in (4, 5, 6)
    assert c(16) > 0 > c(4)


def regular_week(first: date, nights: int, sleep: int, wake: int) -> energy.Inputs:
    out = {}
    for i in range(nights):
        d = first + timedelta(days=i)
        start = datetime.combine(d, datetime.min.time()) + timedelta(hours=sleep) - (timedelta(days=1) if sleep > 12 else timedelta())
        end = datetime.combine(d, datetime.min.time()) + timedelta(hours=wake)
        out[d] = energy.Night(d, start, end, ((start, end),))
    return energy.Inputs(out, [], [], [])


def test_example_of_the_doc() -> None:
    """docs/scores.md, "Example": seven nights 23:00 to 07:00, without activity."""
    first = date(2026, 11, 23)
    d = first + timedelta(days=6)
    good = energy.energy_day(d, regular_week(first, 7, 23, 7), None, until=datetime.combine(d, datetime.min.time()) + timedelta(hours=23))
    at = {p.ts.hour: p.energy for p in good.curve if p.ts.minute == 0}
    assert [round(at[h]) for h in (7, 15, 23)] == [100, 72, 44]
    # The battery only goes down while awake (method version 4: no body clock in Energy).
    awake = [p.energy for p in good.curve if p.awake and p.ts.hour >= 7]
    assert all(b <= a for a, b in zip(awake, awake[1:]))
    short = energy.energy_day(d, regular_week(first, 7, 1, 6), None, until=datetime.combine(d, datetime.min.time()) + timedelta(hours=23))
    at_short = {p.ts.hour: p.energy for p in short.curve if p.ts.minute == 0}
    assert 28 <= at[7] - at_short[6] <= 32  # each at its wake-up
    for h in (15, 23):
        assert 28 <= at[h] - at_short[h] <= 32


def test_a_missing_night_breaks_the_run() -> None:
    first = date(2026, 11, 23)
    inp = regular_week(first, 7, 23, 7)
    del inp.recorded[first + timedelta(days=3)]
    assert energy.first_night(first + timedelta(days=6), inp).date == first + timedelta(days=4)


WAKE_CASES = json.loads((Path(__file__).parent / "fixtures" / "scores" / "wake" / "nights.json").read_text())


@pytest.mark.parametrize("case", WAKE_CASES, ids=lambda c: c["name"])
def test_short_wake_periods(case: dict, tmp_path: Path) -> None:
    """docs/scores.md, "Short wake periods": which minutes drain, fill and do not fill. A case with sleep phases
    goes through the parser of the band record."""
    d = date.fromisoformat(case["date"])
    start = datetime.combine(d, datetime.min.time()) + timedelta(hours=2)
    end = start + timedelta(minutes=case["minutes"])
    if "phases" in case:
        store = RawStore(tmp_path)
        store.put("ble_sleep", case["date"], [{"date": case["date"], "result": {
            "sleepResultDate": case["date"], "sleepStartTime": f"{start:%Y-%m-%dT%H:%M:%S}+01:00",
            "sleepEndTime": f"{end:%Y-%m-%dT%H:%M:%S}+01:00",
            "sleepWakePhases": [{"secondsFromSleepStart": s, "state": x} for s, x in case["phases"]]}}], source="test")
        build_database(store, tmp_path / "t.duckdb")
        night = scores._energy_nights(duckdb.connect(str(tmp_path / "t.duckdb"), read_only=True))[d]
    else:
        night = energy.Night(d, start, end, tuple(
            (start + timedelta(seconds=a), start + timedelta(seconds=b)) for a, b in case["asleep"]))
    # Awake for 4 hours before the night, thus the reservoir is not full.
    points = energy.curve(start - timedelta(hours=4), [night], end)
    i = next(k for k, p in enumerate(points) if p.ts == start)
    awake, no_fill = [], []
    for n in range(case["minutes"]):
        step = (points[i + n].reservoir - points[i + n - 1].reservoir) * energy.RC / 100
        if points[i + n].awake:
            awake.append(n)
            assert step == pytest.approx(-energy.K, abs=1e-9)
        elif abs(step) < 1e-9:
            no_fill.append(n)
        else:
            assert step > 0
    assert (awake, no_fill) == (case["awake"], case["no_fill"])


def test_screen_uses_a_known_rest_heart_rate() -> None:
    case = json.loads((Path(__file__).parent / "fixtures" / "scores" / "energy" / "one_night.json").read_text())
    d = date.fromisoformat(case["date"])
    exp = case["expect"]
    res = energy.energy_day(d, inputs(case), 180.0, until=datetime(2026, 11, 29, 12, 30), rest_hr=60.0,
                            raised_limit=exp["hr_raised_limit"], vo2max=case["vo2max"])
    assert res.raised_hr_min is None and res.rest_day_hr == 60.0
    assert res.load == exp["load"]
    assert res.curve[-1].ts == datetime(2026, 11, 29, 12, 30)
    assert res.curve[-1].energy == pytest.approx(case["expect"]["at"]["2026-11-29T12:30:00"], abs=1e-9)
