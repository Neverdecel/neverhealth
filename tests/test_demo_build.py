from datetime import date

import duckdb

from neverhealth.build import SCHEMAS, build_database
from neverhealth.demo import generate
from neverhealth.store import RawStore


def test_demo_roundtrip(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=21, end=date(2026, 12, 7))
    counts = build_database(store, tmp_path / "db.duckdb")
    assert counts["sleep"] == 21
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    tables = {r[0] for r in con.execute("SELECT table_name FROM information_schema.tables").fetchall()}
    assert set(SCHEMAS) <= tables
    assert {"daily", "continuous_hr_daily", "activity_steps_check"} <= tables
    # Step samples with dropped repeats are re-expanded exactly.
    assert con.execute("SELECT sum(abs(diff)) FROM activity_steps_check").fetchone()[0] == 0
    assert con.execute("SELECT count(*) FROM daily").fetchone()[0] == 21


def test_empty_store_builds(tmp_path):
    build_database(RawStore(tmp_path / "raw"), tmp_path / "db.duckdb")
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    assert con.execute("SELECT count(*) FROM daily").fetchone()[0] == 0


def test_rebuild_while_reader_open(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=3, end=date(2026, 12, 7))
    db = tmp_path / "db.duckdb"
    build_database(store, db)
    reader = duckdb.connect(str(db), read_only=True)
    build_database(store, db)  # must not fail on the open reader
    assert reader.execute("SELECT count(*) FROM sleep").fetchone()[0] == 3


def test_live_api_quirks(tmp_path):
    """Shapes seen from the live API with a Polar Loop (values made up)."""
    store = RawStore(tmp_path / "raw")
    # Before the device existed the API still answers, with -1 for "not available" and strain 0.
    store.put("cardio_load", "2026-10-01", {
        "date": "2026-10-01", "cardio_load_status": "LOAD_STATUS_NOT_AVAILABLE",
        "cardio_load": -1.0, "strain": 0.0, "tolerance": -1.0, "cardio_load_ratio": -1.0,
        "cardio_load_level": {"very_low": 0.0}}, source="test")
    store.put("cardio_load", "2026-10-20", {
        "date": "2026-10-20", "cardio_load_status": "LOAD_STATUS_NOT_AVAILABLE",
        "cardio_load": 56.9, "strain": 53.3, "tolerance": -1.0, "cardio_load_ratio": -1.0}, source="test")
    # A 5-minute base rate at 60 bpm plus a 1-second burst at 150 bpm during one 5-minute bin.
    samples = [{"heart_rate": 60, "sample_time": f"{h:02d}:{m:02d}:00"} for h in range(10) for m in range(0, 60, 5)]
    samples += [{"heart_rate": 150, "sample_time": f"10:00:{s:02d}"} for s in range(60)]
    store.put("continuous_hr", "2026-10-20", {"date": "2026-10-20", "heart_rate_samples": samples}, source="test")

    db = tmp_path / "db.duckdb"
    build_database(store, db)
    con = duckdb.connect(str(db), read_only=True)
    # The pre-device day is not a day, and -1 never shows up as a value.
    assert con.execute("SELECT min(date) FROM daily").fetchone()[0] == date(2026, 10, 20)
    row = con.execute("SELECT strain, tolerance, cardio_load_ratio FROM cardio_load WHERE date = '2026-10-01'").fetchone()
    assert row == (None, None, None)
    assert con.execute("SELECT tolerance FROM daily").fetchone()[0] is None
    # The burst counts as one 5-minute bin, not as 60 samples.
    mean, n = con.execute("SELECT day_hr_mean, hr_samples FROM daily").fetchone()
    assert n == 180
    assert abs(mean - (120 * 60 + 150) / 121) < 1e-9
