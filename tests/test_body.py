import json
from datetime import date, timedelta
from pathlib import Path

import duckdb
import pytest

from neverhealth import body
from neverhealth.build import build_database
from neverhealth.cli import main
from neverhealth.demo import generate
from neverhealth.store import RawStore

CASES = json.loads((Path(__file__).parent / "fixtures" / "body" / "cases.json").read_text())
END = date(2026, 12, 7)


@pytest.mark.parametrize("day", CASES["expect"])
def test_shared_case(day):
    """ScoreRowsTest.sharedBodyCases on the phone runs the same file."""
    assert body.on(CASES["base"], CASES["settings"], date.fromisoformat(day)) == CASES["expect"][day]


@pytest.mark.parametrize("case", CASES["polar"], ids=lambda c: c["name"])
def test_shared_polar_case(case):
    for day, want in case["expect"].items():
        base = body.base_on(case["snapshots"], date.fromisoformat(day))
        assert body.on(base, case.get("settings", []), date.fromisoformat(day)) == want, day


def _rows(store: RawStore, db: Path) -> dict[date, dict]:
    build_database(store, db)
    con = duckdb.connect(str(db), read_only=True)
    cur = con.execute("SELECT * FROM scores ORDER BY date")
    cols = [c[0] for c in cur.description]
    return {r[0]: dict(zip(cols, r)) for r in cur.fetchall()}


def test_a_setting_applies_from_its_date(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=45, end=END)
    before = _rows(store, tmp_path / "db.duckdb")
    start = END - timedelta(days=5)

    # The values of Polar as a setting: no score changes.
    body.save(store, {"maxHr": 188, "sex": "MALE", "weightKg": 90.0}, start)
    assert _rows(store, tmp_path / "db.duckdb") == before

    body.save(store, {"maxHr": 215}, start)  # the same date: the other fields stay
    assert body.load(store) == [{"from": start.isoformat(), "maxHr": 215, "sex": "MALE", "weightKg": 90.0}]
    after = _rows(store, tmp_path / "db.duckdb")
    for d in before:
        if d < start:
            assert after[d] == before[d], d
    assert after[END]["hr_max"] == 215
    assert any(after[d]["trimp"] != before[d]["trimp"] for d in before if d >= start)


def test_a_measured_peak_stays_above_a_lower_setting(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=45, end=END)
    before = _rows(store, tmp_path / "db.duckdb")
    body.save(store, {"maxHr": 120}, END - timedelta(days=5))
    after = _rows(store, tmp_path / "db.duckdb")
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    peak = con.execute("SELECT max(hr_max) FROM exercises WHERE duration_s > 0").fetchone()[0]
    assert 120 < peak
    assert after[END]["hr_max"] == peak
    assert before[END]["hr_max"] == max(188, peak)


def _snapshot(store: RawStore, day: date, **values) -> None:
    """A Polar snapshot. A value None: Polar did not send the field."""
    data = {"gender": "MALE", "resting_heart_rate": 54, "maximum_heart_rate": 188, "vo2_max": 47} | values
    store.put("physical_info", day.isoformat(), {k: v for k, v in data.items() if v is not None}, source="test")


def _person(store: RawStore) -> None:
    generate(store, days=24, end=END)
    (store.root / "physical_info" / f"{END}.json").unlink()  # synthetic: each test writes its own snapshots


NEWER = {"gender": "FEMALE", "resting_heart_rate": 44, "maximum_heart_rate": 205, "vo2_max": 60}


@pytest.mark.parametrize("first, changed", [
    ({}, {"trimp", "hr_rest", "hr_max", "load", "physical_load"}),
    ({"vo2_max": None}, {"trimp", "hr_max", "physical_load"}),
    ({"resting_heart_rate": None}, {"trimp", "hr_rest", "hr_max"}),
    ({"maximum_heart_rate": None}, {"trimp", "hr_rest", "hr_max"}),
], ids=["all values", "the first with a VO2max", "the first with a resting heart rate", "the first with a maximum"])
def test_a_later_snapshot_changes_no_earlier_score(tmp_path, first, changed):
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _snapshot(store, END - timedelta(days=16), **first)
    before = _rows(store, db)
    start = END - timedelta(days=6)
    _snapshot(store, start, **NEWER)
    after = _rows(store, db)
    assert [d for d in before if d < start and after[d] != before[d]] == []
    # From its own date, the snapshot applies.
    assert changed <= {c for d in before if d >= start for c in before[d] if after[d][c] != before[d][c]}


def test_equal_snapshots_change_no_score(tmp_path):
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _snapshot(store, END)
    before = _rows(store, db)
    for days in (16, 6, 1):
        _snapshot(store, END - timedelta(days=days))
    assert _rows(store, db) == before


@pytest.mark.parametrize("kwargs, text", [
    ({"birth_date": "1990-02-30"}, "bestaat niet"),
    ({"birth_date": "2030-01-01"}, "leeftijd"),
    ({"height": "17"}, "Lengte"),
    ({"height": "241"}, "240"),
    ({"height": "lang"}, "geen getal"),
    ({"weight": "nan"}, "Gewicht"),
    ({"max_hr": "300"}, "Maximale hartslag"),
    ({"max_hr": "180.5"}, "geheel getal"),
    ({"max_hr": "110"}, "rusthartslag"),
    ({"sex": "x"}, "man of vrouw"),
])
def test_wrong_input(kwargs, text):
    args = dict(sex=None, birth_date=None, height=None, weight=None, max_hr=None) | kwargs
    with pytest.raises(body.BodyError, match=text):
        body.parse(**args, today=END, resting_hr=115)


def test_command(tmp_path, capsys):
    data = tmp_path / "data"
    store = RawStore(data / "raw")
    generate(store, days=3, end=date.today())
    main(["--data-dir", str(data), "body", "--weight", "81,5", "--sex", "Vrouw"])
    out = capsys.readouterr().out
    assert "geen effect op de scores" in out and "phone-setup" in out and "21 dagen" in out
    assert "uit een training" not in out
    main(["--data-dir", str(data), "body", "--max-hr", "188"])
    assert "Een hogere gemeten hartslag uit een training blijft het maximum." in capsys.readouterr().out
    main(["--data-dir", str(data), "body"])
    out = capsys.readouterr().out
    assert "Gewicht (kg): 81.5" in out and "Geslacht: vrouw" in out and "Maximale hartslag: 188" in out
    stored = body.load(store)
    with pytest.raises(SystemExit, match="bestaat niet"):
        main(["--data-dir", str(data), "body", "--birth-date", "2001-13-01", "--max-hr", "190"])
    assert body.load(store) == stored  # one wrong value: nothing is stored


def test_command_with_a_later_snapshot_without_heart_rates(tmp_path, capsys):
    data = tmp_path / "data"
    store = RawStore(data / "raw")
    today = date.today()
    _snapshot(store, today, maximum_heart_rate=None, weight=80)
    main(["--data-dir", str(data), "body", "--max-hr", "188"])
    assert "Polar gaf nog geen rusthartslag" in capsys.readouterr().out
    _snapshot(store, today - timedelta(days=3), maximum_heart_rate=191)
    (data / "raw" / body.KIND / f"{today}.json").unlink()
    main(["--data-dir", str(data), "body"])
    out = capsys.readouterr().out  # the values that the scores use, and the last weight
    assert "Maximale hartslag: 191" in out and "Gewicht (kg): 80.0" in out
    main(["--data-dir", str(data), "body", "--max-hr", "188"])
    assert "Let op" not in capsys.readouterr().out


def test_a_change_of_sex_only(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=45, end=END)
    before = _rows(store, tmp_path / "db.duckdb")
    start = END - timedelta(days=10)
    body.save(store, {"sex": "FEMALE"}, start)
    after = _rows(store, tmp_path / "db.duckdb")
    assert all(after[d] == before[d] for d in before if d < start)
    changed = [d for d in before if d >= start and after[d]["trimp"] != before[d]["trimp"]]
    assert changed
    assert all(after[d]["hr_max"] == before[d]["hr_max"] for d in before)


@pytest.mark.parametrize("content", [
    "{", '{"data": []}', '{"data": {"maxHr": 180}}', '{"data": {"from": "gisteren"}}',
    '{"data": {"from": "2026-12-01", "maxHr": "180"}}', '{"data": {"from": "2026-12-01", "sex": "M"}}',
])
def test_a_damaged_record_stops_with_its_file_name(tmp_path, content):
    data = tmp_path / "data"
    (data / "raw" / body.KIND).mkdir(parents=True)
    (data / "raw" / body.KIND / "2026-12-01.json").write_text(content)
    for command in (["build"], ["body"], ["body", "--weight", "80"]):
        with pytest.raises(SystemExit, match="Beschadigde lichaamsinstelling: .*2026-12-01.json"):
            main(["--data-dir", str(data), *command])
    assert (data / "raw" / body.KIND / "2026-12-01.json").read_text() == content


@pytest.mark.parametrize("case", CASES["polar"], ids=lambda c: c["name"])
def test_the_bases_of_the_phone_give_the_same_values(case):
    bases = body.bases(case["snapshots"])
    assert [b["from"] for b in bases[:1]] == ([body.OLDEST] if case["snapshots"] else [])
    for day in map(date.fromisoformat, case["expect"]):
        assert body.base_on(bases, day) == body.base_on(case["snapshots"], day), day


def test_equal_snapshots_are_one_base():
    first = body.snapshot("2026-11-10", sex="MALE", resting_hr=60.0, max_hr=190.0, vo2max=45.0)
    empty = body.snapshot("2026-11-12", sex=None, resting_hr=None, max_hr=None, vo2max=None)
    newer = first | {"from": "2026-11-20", "vo2Max": 46.0}
    assert body.bases([newer, first | {"from": "2026-11-15"}, empty, first]) == [first | {"from": body.OLDEST}, newer]
