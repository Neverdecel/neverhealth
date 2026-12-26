"""`neverhealth test-constants` (docs/scores.md, "Test the provisional constants"). Only synthetic data."""

from __future__ import annotations

from datetime import date, datetime, timedelta

import duckdb
import numpy as np
import pandas as pd
import pytest

from neverhealth import constants, energy, scores, stress
from neverhealth.build import build_database
from neverhealth.demo import generate
from neverhealth.store import RawStore

D, WAKE = constants.TESTS[0], constants.TESTS[3]


def series(n: int, effect: float, seed: int = 1) -> pd.DataFrame:
    """[n] days on which the outcome is effect × driver + noise."""
    g = np.random.default_rng(seed)
    cols = {c: g.normal(size=n) for t in constants.TESTS for c in (t.driver, *t.controls)}
    df = pd.DataFrame(cols)
    df["excluded"] = False
    for name in ("hrv_next", "still_hr"):
        df[name] = effect * df["load" if name == "hrv_next" else "short_wakes"] + 0.5 * g.normal(size=n)
    return df


def verdict(df: pd.DataFrame, test: constants.Test) -> str:
    return next(o for o in constants.evidence(df) if o.test is test).verdict


@pytest.mark.parametrize("effect, want", [(-0.5, "exists"), (0.5, "opposite")])
def test_finds_a_planted_effect(effect, want):
    assert verdict(series(120, effect), D) == want


def test_a_missing_effect_is_small_with_much_data_and_never_exists():
    assert verdict(series(2000, 0.0), D) == "small"
    assert verdict(series(60, 0.0), D) in ("open", "small")


def test_the_short_wake_rule_is_wrong_when_the_effect_exists():
    found = next(o for o in constants.evidence(series(120, 0.5)) if o.test is WAKE)
    assert found.verdict == "exists"
    assert "spreekt tegen" in constants._conclusion(found)
    against = next(o for o in constants.evidence(series(120, -0.5)) if o.test is D)
    assert "steunt" in constants._conclusion(against)


def test_too_few_days_and_excluded_days_give_no_result():
    df = series(constants.MIN_DAYS, -0.5)
    assert constants.fit(df, D).effect is not None
    df.loc[0, "excluded"] = True
    out = constants.fit(df, D)
    assert (out.effect, out.verdict, out.n) == (None, "none", constants.MIN_DAYS - 1)


def test_a_driver_without_variation_gives_no_result():
    assert constants.fit(series(60, 0.0).assign(load=0.0), D).verdict == "none"


def test_holm_corrects_for_all_tests():
    assert constants.holm([0.04, 0.001], 5) == pytest.approx([0.16, 0.005])
    assert constants.holm([0.5, 0.4], 5) == [1.0, 1.0]


def test_parts_of_the_night():
    t = datetime(2026, 12, 1, 23)
    def m(x: float) -> datetime:
        return t + timedelta(minutes=x)
    n = energy.Night(date(2026, 12, 2), t, m(400), ((t, m(100)), (m(101), m(200)), (m(205), m(300)), (m(300), m(400))), m(50))
    assert constants._short_wakes(n) == 1  # 1 minute is short, 5 minutes is long, 0 minutes is no wake period
    assert constants._unsettled(n) == pytest.approx(50 / 394)


def test_a_constant_goes_back_after_an_error():
    with pytest.raises(RuntimeError), constants.constant(energy, "D", 99.0):
        assert energy.D == 99.0
        raise RuntimeError
    assert energy.D == 10.0


@pytest.fixture(scope="module")
def con(tmp_path_factory):
    path = tmp_path_factory.mktemp("constants")
    store = RawStore(path / "raw")
    generate(store, days=60, end=date(2026, 12, 7))
    build_database(store, path / "db.duckdb")
    return duckdb.connect(str(path / "db.duckdb"), read_only=True)


def test_the_weight_starts_from_the_scores_of_the_app(con):
    rows, nights, inp, vo2, _ = constants.load(con, ())
    days = sorted(rows)[-10:]
    low = constants.energy_low(rows, inp, vo2, days)
    assert low == {d: rows[d]["energy_low"] for d in days}
    assert constants.sleep_scores(nights, inp, days) == {d: rows[d]["sleep"] for d in days}
    with constants.constant(energy, "D", 50.0):
        assert sum(constants.energy_low(rows, inp, vo2, days).values()) < sum(low.values())


def test_the_day_frame_pairs_a_day_with_the_next_night_and_excludes_illness(con):
    rows, _, inp, _, _ = constants.load(con, ())
    d = sorted(rows)[30]
    one = timedelta(days=1)
    df = constants.day_frame(rows, inp, {d: {"ziek"}, d + 10 * one: {"laat"}})
    assert df.loc[d, "load"] == rows[d]["physical_load"]
    assert df.loc[d, "hrv_next"] == pytest.approx(np.log(rows[d + one]["hrv_ms"]))
    assert [x for x in df.index if df.loc[x, "excluded"]] == [d - one, d]


def test_report_runs_and_changes_nothing(con, monkeypatch):
    monkeypatch.setattr(constants, "WEIGHT_DAYS", 5)
    before = (energy.D, energy.K_FILL, energy.PRE_SETTLE_FILL, energy.SHORT_WAKE_S, energy.SETTLE_MARGIN)
    text = constants.report(con)
    assert all(t.constant in text for t in constants.TESTS)
    assert before == (energy.D, energy.K_FILL, energy.PRE_SETTLE_FILL, energy.SHORT_WAKE_S, energy.SETTLE_MARGIN)


def test_an_old_database_stops(con, monkeypatch):
    monkeypatch.setattr(scores, "METHOD_VERSION", 99)
    with pytest.raises(SystemExit):
        constants.report(con)


def test_the_weight_of_the_stress_limits(con, monkeypatch):
    """The demo has no beat data. Three still periods: calm, stress with each limit, and stress only with 5 bpm."""
    rows, nights, inp, vo2, _ = constants.load(con, ())
    d = max(rows)
    start = datetime(d.year, d.month, d.day, 12)
    made = [stress.Period(start, 60.0, 50.0), stress.Period(start, 80.0, 20.0), stress.Period(start, 68.0, 38.0)]
    monkeypatch.setattr(scores, "_beats", lambda _con, _d: [])
    monkeypatch.setattr(stress, "periods", lambda _beats: made)
    monkeypatch.setattr(inp, "is_rest", lambda _t: True)
    rows[d].update(calm_hr=60.0, calm_rmssd=50.0, energy_low=None)
    for x in rows:
        rows[x]["energy_low"] = None  # only the stress part
    found = {w.label: w for w in constants.weights(con, rows, nights, inp, vo2)}
    assert found["stress 3 bpm en 0,9"].typical == 0
    assert found["stress 10 bpm en 0,7"].typical == pytest.approx(100 / 3)
    assert found["D 5"].days == 0
