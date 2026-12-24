"""Stress while still (docs/scores.md, "Stress while still"). The shared cases in tests/fixtures/scores/stress/
also run in StressTest.kt."""

import json
from datetime import date, datetime
from pathlib import Path

import pytest

from neverhealth import stress

DIR = Path(__file__).parent / "fixtures" / "scores" / "stress"


def _case(name: str) -> dict:
    return json.loads((DIR / f"{name}.json").read_text())


def _still(rows: list) -> list[stress.Period]:
    return [stress.Period(datetime.fromisoformat(t), h, r) for t, h, r in rows]


def test_periods() -> None:
    c = _case("periods")
    beats = [(datetime.fromisoformat(t), p, e, s, o) for t, p, e, s, o in c["beats"]]
    got = stress.periods(beats)
    want = c["expect"]["periods"]
    assert [p.start.isoformat() for p in got] == [t for t, _, _ in want]
    for p, (_, hr, rmssd) in zip(got, want):
        assert p.hr == pytest.approx(hr, abs=1e-9)
        assert p.rmssd == pytest.approx(rmssd, abs=1e-9)


@pytest.mark.parametrize("name", ["day", "few"])
def test_day(name: str) -> None:
    c = _case(name)
    d = date.fromisoformat(c["date"])
    by_date = {date.fromisoformat(k): _still(v) for k, v in c["still"].items()}
    r = stress.day(by_date[d], stress.before(d, by_date))
    exp = c["expect"]
    for key in ("calm_hr", "calm_rmssd", "still_min", "stress_min"):
        assert getattr(r, key) == (pytest.approx(exp[key], abs=1e-9) if exp[key] is not None else None), key
    assert [t.isoformat() for t in r.stress] == exp["stress"]


def test_no_beat_data_gives_no_values() -> None:
    r = stress.day(None, [])
    assert (r.still_min, r.stress_min, r.calm_hr, r.calm_rmssd) == (None, None, None, None)
