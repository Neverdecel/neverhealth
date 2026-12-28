"""The backup file for the phone app (all data invented). BackupLaptopTest.kt takes in the same fixture."""

import io
import json
import struct
from datetime import date
from pathlib import Path

import duckdb
import pytest

from neverhealth import backup, body, cli, notes, scores
from neverhealth.build import build_database
from neverhealth.demo import generate
from neverhealth.store import RawStore

FIXTURES = Path(__file__).parent / "fixtures" / "backup"
PASSWORD = "correct horse"
WEAK = {"ops": 1, "mem_kib": 8}


def _file(*entries, password=PASSWORD):
    out = io.BytesIO()
    w = backup.Writer(out, password, **WEAK)
    for name, content in entries:
        w.entry(name, content)
    w.finish()
    return out.getvalue()


def _read(data, password=PASSWORD):
    return list(backup.read(io.BytesIO(data), password))


def _random(n):
    import random

    return random.Random(n).randbytes(n)


def test_each_size_comes_back_the_same():
    for size in (0, 1, backup.PART, 2 * backup.PART + 77):
        assert _read(_file(("a", _random(size)), ("é", b"x"))) == [("a", _random(size)), ("é", b"x")]


def test_a_changed_file_never_gives_data():
    good, h, part = _file(("a", _random(2 * backup.PART + 100))), backup.HEADER, backup.PART + backup.TAG
    assert len(_read(good)) == 1
    bad = [good[:h + 2 * part], good[:-1], good[:h + part], good + b"\0", good[:h] + good[h + part:], good[:h],
           good[:h + part] + good[h:], good[:-20] + bytes([good[-20] ^ 1]) + good[-19:], b"PK" + good, b""]
    for data in bad:
        with pytest.raises(backup.BackupError):
            _read(data)
    with pytest.raises(backup.BackupError, match="wachtwoord"):
        _read(good, "something else")
    with pytest.raises(backup.BackupError):
        _read(good[:8] + struct.pack(">I", 1 << 30) + good[12:])


def test_a_file_of_the_phone_opens_here():
    """tests/fixtures/backup/phone.nhb: made by BackupTest.kt."""
    entries = dict(_read((FIXTURES / "phone.nhb").read_bytes()))
    assert json.loads(entries["backup.json"])["format"] == backup.FORMAT
    assert json.loads(entries["raw/ble_hr247/2026-11-10"])["kind"] == "ble_hr247"
    assert entries["scores/method"].decode() == str(scores.METHOD_VERSION)


def _laptop(root, days=5):
    store = RawStore(root / "raw")
    generate(store, days=days, end=date(2026, 12, 7))
    hr = lambda d, h: [{"date": d, "samples": [{"startTime": f"{h:02d}:00:00.000", "hrSamples": [60, 61]}]}]  # noqa: E731
    for d, h in (("2026-10-01", 1), ("2026-12-07", 2)):
        store.put("ble_hr247", d, hr(d, h), source="test")
    store.put("_phone_state", "2026-12-07", {"secret": "device"}, source="test")
    (root / "notes.txt").write_text("2026-12-01 a late concert #laat\n2026-12-02..2026-12-04 #ziek\n")
    body.save(store, {"maxHr": 188}, date(2026, 12, 3))
    build_database(store, root / "db.duckdb", root / "notes.txt")
    return store


def _write(root, store, target):
    con = duckdb.connect(str(root / "db.duckdb"), read_only=True)
    try:
        return backup.write(target, PASSWORD, store, root / "notes.txt", con, "test", **WEAK)
    finally:
        con.close()


def test_the_file_holds_the_history_and_nothing_else(tmp_path):
    store = _laptop(tmp_path)
    target = tmp_path / "x.nhb"
    (store.root / "ble_hr247" / "2026-12-06.json").write_text('{"kind":')
    made = _write(tmp_path, store, target)
    entries = dict(_read(target.read_bytes()))
    assert next(iter(entries)) == backup.INFO
    assert {n.split("/")[0] for n in entries} == {"backup.json", "raw", "body", "notes", "scores"}
    assert {n.split("/")[1] for n in entries if n.startswith("raw/")} == {"ble_activity_samples", "ble_hr247"}
    assert (made.first, made.last, made.skipped, made.notes) == ("2026-10-01", "2026-12-07", 1, 2)
    assert entries["raw/ble_hr247/2026-10-01"] == store.path("ble_hr247", "2026-10-01").read_bytes()
    assert b"secret" not in b"".join(entries.values())
    # The rows are those of the database.
    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    want = con.execute("SELECT sleep, readiness, load FROM scores WHERE date = '2026-12-07'").fetchone()
    row = json.loads(entries["scores/2026-12-07.json"])
    assert (row.get("sleep"), row.get("readiness"), row.get("load")) == want
    assert made.scores == con.execute("SELECT count(*) FROM scores").fetchone()[0]


def test_the_notes_are_changes_that_the_app_can_read(tmp_path):
    store = _laptop(tmp_path)
    made = backup.note_records(tmp_path / "notes.txt", store)
    assert [(d["from"], d["to"], d["text"], d["tags"]) for _, d in made] == [
        ("2026-12-01", "2026-12-01", "a late concert", ["laat"]), ("2026-12-02", "2026-12-04", "", ["ziek"])]
    assert [n.line() for n in notes.from_phone(d for _, d in made)] == [n.line() for n in notes.load(tmp_path / "notes.txt")]
    assert made == backup.note_records(tmp_path / "notes.txt", store)  # a second file adds nothing


def test_the_body_values_are_the_same_on_each_day(tmp_path):
    store = RawStore(tmp_path / "raw")
    store.put("physical_info", "2026-03-01", {"gender": "FEMALE", "birthday": "1995-02-03", "height": 170, "weight": 64.5,
              "resting_heart_rate": 58, "maximum_heart_rate": 187, "vo2_max": 41}, source="test")
    store.put("physical_info", "2026-05-01", {"gender": "FEMALE", "resting_heart_rate": 55, "maximum_heart_rate": 187, "vo2_max": 300}, source="test")
    body.save(store, {"maxHr": 180}, date(2026, 4, 1))
    changes = backup.body_changes(store)
    assert changes[0] == {"from": body.OLDEST, "sex": "FEMALE", "restingHr": 58, "maxHr": 187, "vo2Max": 41, "birthDate": "1995-02-03",
                          "heightCm": 170.0, "weightKg": 64.5, "written": "2026-03-01T00:00:00Z"}
    assert [c["from"] for c in changes] == [body.OLDEST, "2026-04-01", "2026-05-01"]
    for c in changes:
        body._setting(c)  # the app has the same rules
    settings, snapshots = body.load(store), body.polar(store)
    for day in (date(2026, 1, 1), date(2026, 3, 20), date(2026, 4, 1), date(2026, 5, 1), date(2027, 1, 1)):
        want = body.on(body.base_on(snapshots, day), settings, day)
        got = body.on({}, changes, day)
        for k in ("sex", "maxHr", "restingHr"):
            assert got[k] == want[k], (day, k)


def test_no_values_give_no_change(tmp_path):
    assert backup.body_changes(RawStore(tmp_path / "raw")) == []


def test_the_command(tmp_path, monkeypatch, capsys):
    _laptop(tmp_path)
    monkeypatch.setattr(backup, "OPS", 1)
    answers = iter(["short", PASSWORD, "different one", PASSWORD, PASSWORD])
    monkeypatch.setattr("getpass.getpass", lambda _: next(answers))
    target = tmp_path / "out.nhb"
    run = lambda: cli.main(["--data-dir", str(tmp_path), "phone-backup", str(target), "--no-sync"])  # noqa: E731
    for text in ("te kort", "niet gelijk"):
        with pytest.raises(SystemExit, match=text):
            run()
        assert not target.exists()
    run()
    assert "Choose a file" in capsys.readouterr().out
    before = target.read_bytes()
    assert len(_read(before)) > 5
    with pytest.raises(SystemExit, match="bestaat al"):
        run()
    assert target.read_bytes() == before
    assert not list(tmp_path.glob("*.tmp"))
