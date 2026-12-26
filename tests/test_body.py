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


@pytest.mark.parametrize("case", CASES["changes"], ids=lambda c: c["name"])
def test_shared_changes(case):
    """BodyDataTest.sharedChanges on the phone runs the same cases."""
    for settings in (case["settings"], case["settings"][::-1]):
        for day, want in case["expect"].items():
            d = date.fromisoformat(day)
            now = body.on(body.base_on(case["snapshots"], d), settings, d)
            assert {k: now[k] for k in want} == want, day
        for day, names in case["estimated"].items():
            assert body.estimated_on(settings, date.fromisoformat(day)) == set(names), day


def _app(store: RawStore, start: str, written: str, **values) -> None:
    """A change that the phone app sent (BodyStore.kt)."""
    store.put(body.PHONE_KIND, written.replace(":", "-"), {"from": start, "written": written, **values}, source="neverhealth-app")


FIRST = {"sex": "FEMALE", "birthDate": "1990-01-01", "heightCm": 172.0, "weightKg": 66.0, "maxHr": 183, "restingHr": 60,
         "vo2Max": 34, "estimated": ["maxHr", "restingHr", "vo2Max"]}


def test_the_values_of_the_app_without_polar(tmp_path):
    """The first base gives all days their heart rate part. A later change starts at its own date."""
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    without = _rows(store, db)
    assert all(r["trimp"] is None and r["physical_load"] is None for r in without.values())
    _app(store, body.OLDEST, "2026-12-07T08:00:00Z", **FIRST)
    first = _rows(store, db)
    assert all(first[d]["hr_rest"] == 60 and first[d]["hr_max"] >= 183 for d in first if first[d]["raised_hr_min"] is not None)
    assert any(r["trimp"] for r in first.values()) and any(r["physical_load"] for r in first.values())
    # A correction on the day of the first values: also the earlier days follow it.
    _app(store, body.OLDEST, "2026-12-07T08:30:00Z", restingHr=50)
    fixed = _rows(store, db)
    assert all(r["hr_rest"] == 50 for r in fixed.values() if r["raised_hr_min"] is not None)
    first = fixed
    start = END - timedelta(days=4)
    _app(store, start.isoformat(), "2026-12-07T09:00:00Z", maxHr=215, vo2Max=60, restingHr=45)
    after = _rows(store, db)
    assert [d for d in first if d < start and after[d] != first[d]] == []
    assert after[END]["hr_max"] == 215 and after[END]["hr_rest"] == 45
    assert after[END]["physical_load"] != first[END]["physical_load"]


def test_a_maximum_below_the_resting_heart_rate_does_not_count(tmp_path):
    """Two sources can give such a pair. The day then has no heart rate part, as on the phone."""
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _app(store, body.OLDEST, "2026-12-07T08:00:00Z", **{**FIRST, "maxHr": 60})
    assert all(r["hr_rest"] is None and r["trimp"] is None for r in _rows(store, db).values())


def test_a_change_of_the_app_with_polar_changes_no_earlier_score(tmp_path):
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _snapshot(store, END - timedelta(days=16))
    _snapshot(store, END - timedelta(days=9), **NEWER)
    before = _rows(store, db)
    start = END - timedelta(days=3)
    _app(store, start.isoformat(), "2026-12-04T09:00:00Z", maxHr=215, vo2Max=30, restingHr=70, sex="MALE")
    after = _rows(store, db)
    assert [d for d in before if d < start and after[d] != before[d]] == []
    assert all(after[d]["hr_max"] == 215 for d in before if d >= start and before[d]["hr_max"])


def test_the_change_of_the_app_comes_through_the_bucket(tmp_path):
    """remote.sync accepts the name of the phone, and never writes the object again."""
    from neverhealth.remote import Crypto, DirRemote, keygen, sync

    keygen(tmp_path / "storage.key")
    crypto, bucket = Crypto.from_key_file(tmp_path / "storage.key"), DirRemote(tmp_path / "bucket")
    change = {"from": "2026-12-07", "maxHr": 185, "written": "2026-12-07T09:15:30.123Z"}
    record = {"kind": body.PHONE_KIND, "key": "2026-12-07T09-15-30.123Z", "source": "neverhealth-app",
              "first_fetched_at": "2026-12-07T10:00:00Z", "fetched_at": "2026-12-07T10:00:00Z", "data": change}
    name = "raw/_phone_body/2026-12-07T09-15-30.123Z.json.nh"
    blob = crypto.seal(json.dumps(record).encode())
    bucket.put(name, blob)
    for _ in range(2):
        result = sync(tmp_path / "data", bucket, crypto)
        assert not result.rejected and not result.failed
    assert body.load(RawStore(tmp_path / "data" / "raw")) == [change]
    assert bucket.get(name) == blob


def test_the_laptop_and_the_app_on_one_date(tmp_path):
    """The laptop keeps one record for each date. A later command for another field does not bring its old value back."""
    store = RawStore(tmp_path / "raw")
    today = date.today()
    body.save(store, {"maxHr": 180}, today)
    first = body.load(store)[0]["written"]
    _app(store, today.isoformat(), body.datetime.now(body.timezone.utc).isoformat(), maxHr=185)
    body.save(store, {"weightKg": 80.0}, today)
    now = body.on({}, body.load(store), today)
    assert now == {"maxHr": 185, "weightKg": 80.0}
    assert [s["written"] for s in body.load(store)][0] == first
    body.save(store, {"maxHr": 181}, today)  # now the laptop is the last one
    assert body.on({}, body.load(store), today)["maxHr"] == 181


def test_a_laptop_record_from_before_the_times(tmp_path):
    """The time of the record counts for each field, also after a new command on the same date."""
    store = RawStore(tmp_path / "raw")
    store.put(body.KIND, "2026-12-07", {"from": "2026-12-07", "maxHr": 180}, source=body.SOURCE)
    path = store.path(body.KIND, "2026-12-07")
    path.write_text(json.dumps(json.loads(path.read_text()) | {"fetched_at": "2026-12-07T08:00:00+00:00"}))
    _app(store, "2026-12-07", "2026-12-07T07:00:00Z", maxHr=170)
    assert body.on({}, body.load(store), END)["maxHr"] == 180
    _app(store, "2026-12-07", "2026-12-07T09:00:00Z", maxHr=190)
    body.save(store, {"weightKg": 80.0}, END)
    assert body.on({}, body.load(store), END)["maxHr"] == 190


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
    assert len(body.load(store)) == 2
    now = body.on({}, body.load(store), start)
    assert now == {"maxHr": 215, "sex": "MALE", "weightKg": 90.0}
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
    assert "nog niet allebei bekend" in capsys.readouterr().out
    _snapshot(store, today - timedelta(days=3), maximum_heart_rate=191)
    (data / "raw" / body.KIND / f"{today}.json").unlink()
    main(["--data-dir", str(data), "body"])
    out = capsys.readouterr().out  # the values that the scores use, and the last weight
    assert "Maximale hartslag: 191" in out and "Gewicht (kg): 80.0" in out
    main(["--data-dir", str(data), "body", "--max-hr", "188"])
    assert "Let op" not in capsys.readouterr().out


def test_command_shows_the_values_of_the_app(tmp_path, capsys):
    data = tmp_path / "data"
    _app(RawStore(data / "raw"), body.OLDEST, "2026-12-07T08:00:00Z", **FIRST)
    main(["--data-dir", str(data), "body"])
    out = capsys.readouterr().out
    assert "Geslacht: vrouw\n" in out and "Maximale hartslag: 183 (geschat door de app)" in out and "Rusthartslag: 60 (gesch" in out
    main(["--data-dir", str(data), "body", "--max-hr", "188"])
    assert "Let op" not in capsys.readouterr().out
    main(["--data-dir", str(data), "body"])
    assert "Maximale hartslag: 188\n" in capsys.readouterr().out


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


def _hostile(root: Path, kind: str, name: str, data: str) -> Path:
    path = root / kind / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('{"fetched_at": "2026-12-05T10:00:00+00:00", "data": %s}' % data)
    return path


@pytest.mark.parametrize("data", CASES["hostile"], ids=lambda t: t[:60])
def test_a_bad_record_does_not_count_and_is_named(tmp_path, capsys, data):
    """BodyDataTest.hostileRecords on the phone reads the same records."""
    store = RawStore(tmp_path / "raw")
    _app(store, "2026-12-01", "2026-12-01T08:00:00Z", maxHr=185)
    paths = [_hostile(store.root, body.PHONE_KIND, "bad.json", data)]
    # The laptop writes `written` as a list of times, thus only the records without it.
    if '"written"' not in data:
        paths.append(_hostile(store.root, body.KIND, "2026-12-05.json", data))
    before = [p.read_text() for p in paths]
    assert body.load(store) == [{"from": "2026-12-01", "written": "2026-12-01T08:00:00Z", "maxHr": 185}]
    err = capsys.readouterr().err
    assert all(f"Beschadigde lichaamsinstelling: {p}." in err for p in paths) and err.count("\n") == len(paths)
    assert [p.read_text() for p in paths] == before


def test_correct_records_at_the_limits(tmp_path, capsys):
    store = RawStore(tmp_path / "raw")
    for i, data in enumerate(CASES["correct"]):
        _hostile(store.root, body.PHONE_KIND, f"{i}.json", data)
    assert len(body.load(store)) == len(CASES["correct"]) and capsys.readouterr().err == ""
    assert all("other" not in s for s in body.load(store))  # only known fields go to the phone


def test_bad_records_do_not_stop_the_scores(tmp_path, capsys):
    """The scores are those without the bad records, and phone-setup does not pass them on."""
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _app(store, body.OLDEST, "2026-12-01T08:00:00Z", **FIRST)
    want = _rows(store, db)
    for i, data in enumerate(CASES["hostile"]):
        _hostile(store.root, body.PHONE_KIND, f"bad{i}.json", data)
    _hostile(store.root, body.PHONE_KIND, "deep.json", "[" * 100_000)
    assert _rows(store, db) == want
    assert "deep.json" in capsys.readouterr().err


@pytest.mark.parametrize("content", ["{", '{"data": []}', '{"data": {"from": "2026-12-01", "maxHr": 180, "written": {"maxHr": "x"}}}'])
def test_a_command_never_replaces_a_damaged_record(tmp_path, capsys, content):
    data = tmp_path / "data"
    path = data / "raw" / body.KIND / f"{date.today()}.json"
    path.parent.mkdir(parents=True)
    path.write_text(content)
    main(["--data-dir", str(data), "body"])
    assert path.name in capsys.readouterr().err
    with pytest.raises(SystemExit, match=f"Beschadigde lichaamsinstelling: .*{path.name}"):
        main(["--data-dir", str(data), "body", "--weight", "80"])
    assert path.read_text() == content


def test_a_second_set_of_first_values_changes_no_earlier_score(tmp_path):
    """A new phone does not know the first values, and asks for them again."""
    store, db = RawStore(tmp_path / "raw"), tmp_path / "db.duckdb"
    _person(store)
    _app(store, body.OLDEST, "2026-11-20T08:00:00Z", **FIRST)
    middle, start = END - timedelta(days=8), END - timedelta(days=3)
    _app(store, middle.isoformat(), f"{middle}T08:00:00Z", maxHr=190)
    before = _rows(store, db)
    _app(store, body.OLDEST, f"{start}T08:00:00Z", **{**FIRST, "maxHr": 215, "vo2Max": 60, "estimated": []})
    after = _rows(store, db)
    assert [d for d in before if d < start and after[d] != before[d]] == []
    assert after[END]["hr_max"] == 215 and after[END]["physical_load"] != before[END]["physical_load"]


def test_the_laptop_wins_from_a_phone_with_its_clock_ahead(tmp_path):
    store, today = RawStore(tmp_path / "raw"), date.today()
    ahead = (body.datetime.now(body.timezone.utc) + timedelta(hours=3)).isoformat()
    _app(store, today.isoformat(), ahead, maxHr=185)
    body.save(store, {"maxHr": 181}, today)
    assert body.on({}, body.load(store), today)["maxHr"] == 181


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
