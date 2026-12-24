import json
from datetime import date, datetime, timedelta
from pathlib import Path

import duckdb
import pytest

from neverhealth import scores
from neverhealth.build import build_database
from neverhealth.demo import generate
from neverhealth.store import RawStore

CASES = sorted((Path(__file__).parent / "fixtures" / "scores").glob("*.json"))


def _dt(s: str | None) -> datetime | None:
    return datetime.fromisoformat(s) if s else None


def _night(n: dict) -> scores.Night:
    return scores.Night(
        date=date.fromisoformat(n["date"]), hrv_rmssd_ms=n["hrv_rmssd_ms"], hr_avg=n["hr_avg"],
        breathing_rate=n["breathing_rate"], skin_temp_c=n["skin_temp_c"],
        sleep_start=_dt(n["sleep_start"]), sleep_end=_dt(n["sleep_end"]), asleep_s=n["asleep_s"],
        deep_s=n["deep_s"], rem_s=n["rem_s"], awake_s=n["awake_s"], settle_min=n.get("settle_min"),
    )


def _samples(rows: list) -> list[scores.Sample]:
    return [(datetime.fromisoformat(t), float(hr)) for t, hr in rows]


@pytest.mark.parametrize("path", CASES, ids=lambda p: p.stem)
def test_shared_case(path):
    case = json.loads(path.read_text())
    day = date.fromisoformat(case["date"])
    exp = case["expect"]
    if "nights" in case:
        nights = {n.date: n for n in map(_night, case["nights"])}
        hist = scores.window(nights, day)
        r = scores.readiness(nights[day], hist)
        if "readiness" in exp:
            assert r.score == exp["readiness"]
        if "readiness_r" in exp:
            assert r.r == pytest.approx(exp["readiness_r"], abs=1e-9)
        if "readiness_nights" in exp:
            assert r.nights == exp["readiness_nights"]
        if "readiness_early" in exp:
            assert r.early == exp["readiness_early"]
        if "sleep" in exp:
            s = scores.sleep(nights[day], hist)
            assert s.score == exp["sleep"]
            for k, v in exp.get("sleep_parts", {}).items():
                got = getattr(s, k)
                assert got == (None if v is None else pytest.approx(v, abs=1e-9)), k
    if "trimp" in exp:
        p = case["physical"]
        phys = scores.Physical(p["rest"], p["max"], p["female"])
        trainings = [
            scores.Training(_dt(t["start"]), _dt(t["end"]), tuple(_samples(t["samples"])))
            for t in case["trainings"]
        ]
        t = scores.trimp(scores.day_samples(_samples(case["hr247"]), trainings), day, phys)
        assert t == pytest.approx(exp["trimp"], abs=1e-9)


def test_round_half_up():
    assert scores.round_half_up(64.5) == 65
    assert scores.round_half_up(65.5) == 66
    assert scores.round_half_up(64.49) == 64


def test_normal_needs_14_values():
    assert scores.normal([1.0] * 13, 0.1) is None
    n = scores.normal([1.0] * 14, 0.1)
    assert n is not None and n.median == 1.0 and n.spread == 0.1


def test_load_examples_of_the_doc():
    """docs/scores.md, Load "Examples": a quiet day and a busy day, each 30-second MET sample."""
    from neverhealth import energy

    def day(met_of) -> tuple[int, float, float]:
        t0 = datetime(2026, 11, 29)
        eff = [energy.Effort(t0 + timedelta(seconds=30 * k), 30.0, met_of(k / 120), met_of(k / 120)) for k in range(2880)]
        return energy.day_load(eff)

    quiet = day(lambda h: 0.9 if h < 9 else 1.3)
    busy = day(lambda h: 0.9 if h < 9 else 3.5 if h < 12 else 1.3)
    assert (quiet[0], round(quiet[1], 6)) == (13, 4.5)
    assert (busy[0], round(busy[1], 6)) == (33, 11.1)
    assert energy.day_load([]) is None


def test_readiness_maximum():
    hist = [scores.Night(date(2026, 11, d), hrv_rmssd_ms=50.0 + d % 2, hr_avg=55.0 + d % 2,
                         breathing_rate=14.0 + d % 2 / 10, skin_temp_c=34.0) for d in range(1, 29)]
    best = scores.Night(date(2026, 11, 29), hrv_rmssd_ms=200.0, hr_avg=30.0, breathing_rate=10.0, skin_temp_c=33.0)
    assert scores.readiness(best, hist).score == 95  # 50 + 20 * (0.5 * 3 + 0.25 * 3)
    partial = scores.Night(date(2026, 11, 29), hrv_rmssd_ms=200.0, hr_avg=30.0)
    assert scores.readiness(partial, hist).score == 100  # without the one-sided inputs: 50 + 20 * 3, limited


def test_score_range_after_14_days():
    assert scores.score_range([60] * 13) is None
    assert scores.score_range([60] * 14) == (56.0, 64.0)  # spread floor 2 points


def test_build_has_scores_table(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=40, end=date(2026, 12, 7))
    build_database(store, tmp_path / "db.duckdb")
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    rows = con.execute("""
        SELECT count(*), count(sleep), count(readiness), count(load), count(readiness_low), max(method)
        FROM scores""").fetchone()
    n, n_sleep, n_ready, n_load, n_arc, method = rows
    assert n == 40 and n_sleep == 40 and n_load > 30
    assert n_ready == 40 - scores.EARLY_MIN_NIGHTS  # the first 3 nights build the early normal
    assert n_arc > 0 and method == scores.METHOD_VERSION
    lo, hi = con.execute("SELECT min(readiness), max(readiness) FROM scores").fetchone()
    assert 0 <= lo <= hi <= 95


def test_training_max_raises_hr_max(tmp_path):
    day = date(2026, 11, 29)
    t0 = datetime.combine(day, datetime.min.time()) + timedelta(hours=7)
    samples = tuple((t0 + timedelta(seconds=i), 150.0) for i in range(600))
    tr = scores.Training(t0, t0 + timedelta(minutes=10), samples)
    hr247 = [(t0 - timedelta(minutes=5), 60.0), (t0 + timedelta(minutes=5), 190.0), (t0 + timedelta(minutes=15), 60.0)]
    merged = scores.day_samples(hr247, [tr])
    assert all(hr != 190.0 for _, hr in merged)  # the 24/7 sample inside the training is replaced
    assert len(merged) == 602


def test_phone_rows_compare(tmp_path):
    store = RawStore(tmp_path / "raw")
    store.put(scores.PHONE_KIND, "2026-11-29", {"date": "2026-11-29", "sleep": 84, "readiness": None, "load": 40},
              source="neverhealth-app")
    phone = scores.phone_rows(store)
    assert list(phone) == [date(2026, 11, 29)]
    laptop = {"sleep": 84, "readiness": None, "load": 46}
    assert scores.differences(laptop, phone[date(2026, 11, 29)]) == [("load", 46, 40)]
    assert "_phone_scores" not in store.kinds()  # derived data: not a source kind for the build


def test_no_night_scores_without_sleep_record(tmp_path):
    # A day with activity but no sleep: no Sleep, no Readiness and no "building" count (as ScoreRows.kt).
    store = RawStore(tmp_path / "raw")
    generate(store, days=20, end=date(2026, 12, 7))
    (tmp_path / "raw" / "sleep" / "2026-12-07.json").unlink()
    (tmp_path / "raw" / "nightly_recharge" / "2026-12-07.json").unlink(missing_ok=True)
    build_database(store, tmp_path / "db.duckdb")
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    row = con.execute("SELECT sleep, readiness, readiness_nights, load FROM scores WHERE date = '2026-12-07'").fetchone()
    assert row[:3] == (None, None, None) and row[3] is not None


def _random_night(rnd, d: date, gaps: float) -> scores.Night:
    def maybe(v):
        return None if rnd.random() < gaps else v
    start = datetime.combine(d - timedelta(days=1), datetime.min.time()) + timedelta(minutes=rnd.randint(20 * 60, 26 * 60))
    asleep = rnd.uniform(2, 11) * 3600
    deep, rem = asleep * rnd.uniform(0, 0.3), asleep * rnd.uniform(0, 0.35)
    return scores.Night(
        d, hrv_rmssd_ms=maybe(rnd.uniform(10, 150)), hr_avg=maybe(rnd.uniform(38, 85)),
        breathing_rate=maybe(rnd.uniform(9, 22)), skin_temp_c=maybe(rnd.uniform(32, 37)),
        sleep_start=start, sleep_end=start + timedelta(seconds=asleep * rnd.uniform(1.0, 1.3)),
        asleep_s=maybe(asleep), deep_s=maybe(deep), rem_s=maybe(rem), awake_s=maybe(rnd.uniform(0, 200) * 60),
    )


def test_invariants_random_nights():
    import random

    rnd = random.Random(1)
    day = date(2026, 11, 29)
    for _ in range(500):
        gaps = rnd.choice([0.0, 0.1, 0.5])
        hist = [_random_night(rnd, day - timedelta(days=i), gaps) for i in range(1, rnd.randint(0, 28) + 1)]
        night = _random_night(rnd, day, gaps)
        s = scores.sleep(night, hist)
        assert (s.score is None) == (night.asleep_s is None)
        if s.score is not None:
            assert 0 <= s.score <= 100 and s.need_s >= 7 * 3600
            assert all(p is None or 0 <= p <= 100 for p in (s.duration, s.continuity, s.restoration, s.regularity))
        r = scores.readiness(night, hist)
        if r.score is not None:
            assert 0 <= r.score <= 100 and night.hrv_rmssd_ms is not None and r.nights >= scores.EARLY_MIN_NIGHTS
            assert r.early == (r.nights < scores.MIN_DAYS)
            if len(r.inputs) == 4:
                assert r.score <= 95
            # A higher HRV and a lower heart rate never give a lower Readiness.
            better = scores.Night(**{**night.__dict__, "hrv_rmssd_ms": night.hrv_rmssd_ms * 1.2,
                                     "hr_avg": None if night.hr_avg is None else night.hr_avg - 2})
            assert scores.readiness(better, hist).score >= r.score


def test_invariants_random_load():
    import random

    rnd = random.Random(2)
    day = date(2026, 11, 29)
    t0 = datetime.combine(day, datetime.min.time())
    for _ in range(200):
        n = rnd.randint(0, 300)
        samples = sorted((t0 + timedelta(seconds=rnd.uniform(-3600, 90000)), rnd.uniform(40, 200)) for _ in range(n))
        phys = scores.Physical(rnd.uniform(40, 70), rnd.uniform(170, 205), rnd.random() < 0.5)
        t = scores.trimp(samples, day, phys)
        assert t >= 0
        # More effort at each moment never gives a lower TRIMP. Samples of other days never count.
        harder = [(ts, hr + 10) for ts, hr in samples]
        assert scores.trimp(harder, day, phys) >= t
        assert scores.trimp([s for s in samples if s[0].date() == day], day, phys) == pytest.approx(t)


def test_scores_cli(tmp_path, capsys):
    from neverhealth.cli import main

    store = RawStore(tmp_path / "raw")
    generate(store, days=20, end=date(2026, 12, 7))
    (tmp_path / "raw" / "sleep" / "2026-12-07.json").unlink()
    main(["--data-dir", str(tmp_path), "build"])
    capsys.readouterr()
    main(["--data-dir", str(tmp_path), "scores", "--days", "20"])
    lines = {ln.split()[0]: ln for ln in capsys.readouterr().out.splitlines() if ln.strip().startswith("2026-")}
    def readiness(d: str) -> str:
        return lines[d][30:50].strip()  # the columns: 2 + date 12 + Sleep 16, then Readiness 20

    assert readiness("2026-11-18") == "opbouw 0/3"  # the first night: no history yet
    assert readiness("2026-12-07") == "–"  # no sleep record: no night scores, no "building"
    assert readiness("2026-12-06").split()[0].isdigit()  # 18 nights of history: a Readiness value
