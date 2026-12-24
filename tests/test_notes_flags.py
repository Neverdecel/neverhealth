from datetime import date, timedelta

import duckdb
import pytest

from neverhealth import flags, notes
from neverhealth.build import build_database
from neverhealth.demo import generate
from neverhealth.review import SKIP, QUIT, interpret, run_review
from neverhealth.store import RawStore

TODAY = date(2026, 12, 7)


def test_parse_span():
    assert notes.parse_span("gisteren", TODAY) == (date(2026, 12, 6), date(2026, 12, 6))
    assert notes.parse_span("2026-12-01..2026-12-03", TODAY) == (date(2026, 12, 1), date(2026, 12, 3))
    assert notes.parse_span("eergisteren..vandaag", TODAY) == (date(2026, 12, 5), TODAY)
    with pytest.raises(ValueError):
        notes.parse_span("2026-12-03..2026-12-01", TODAY)
    with pytest.raises(ValueError):
        notes.parse_span("dinsdag", TODAY)


def test_notes_roundtrip_and_tolerance(tmp_path):
    path = tmp_path / "notes.txt"
    notes.add(path, date(2026, 10, 3), date(2026, 10, 3), "concert  #Eten #laat")
    notes.add(path, date(2026, 10, 5), date(2026, 10, 7), "verkouden #ziek")
    with path.open("a") as fh:
        fh.write("dit is geen datum\n2026-13-01 kapotte datum\n2026-10-10 ?")  # no trailing newline
    notes.add(path, date(2026, 10, 11), date(2026, 10, 11), "stress #stress")

    loaded = notes.load(path)
    assert [n.text for n in loaded] == ["concert #Eten #laat", "verkouden #ziek", "?", "stress #stress"]
    assert loaded[0].tags == ["eten", "laat"]
    assert loaded[2].unknown
    assert loaded[1].covers(date(2026, 10, 7), date(2026, 10, 9))
    assert not loaded[1].covers(date(2026, 10, 8), date(2026, 10, 9))
    assert path.read_text().startswith("# neverhealth notities")


def test_interpret():
    assert interpret("") is SKIP
    assert interpret("q") is QUIT
    assert interpret("?") == "?"
    assert interpret("2 3 concert buiten") == "concert buiten #alcohol #laat"
    assert interpret("1 1") == "#ziek"
    assert interpret("99 rare dag") == "99 rare dag"


def _flag(d, name, z):
    return flags.Flag(d, flags.BY_NAME[name], 0.0, 0.0, z)


def test_alert_rule_and_grouping():
    d = date(2026, 12, 1)
    fl = [
        _flag(d, "sleep", -2.4),  # single weak flag: ignored
        _flag(d + timedelta(days=5), "night_hrv", -2.1), _flag(d + timedelta(days=5), "night_hr", 2.2),
        _flag(d + timedelta(days=7), "night_hr", 3.4),  # strong single, 2 days later: same episode
        _flag(d + timedelta(days=20), "skin_temp", 3.1),
    ]
    eps = flags.episodes(fl, [notes.Note(d + timedelta(days=20), d + timedelta(days=20), "?")])
    assert [(e.start.day, e.end.day) for e in eps] == [(6, 8), (21, 21)]
    assert eps[0].worst_per_metric()[0].metric.name == "night_hr"
    assert eps[1].annotated and not eps[0].annotated
    assert flags.open_episodes(eps, today=date(2026, 12, 25)) == [eps[0]]
    assert flags.open_episodes(eps, today=date(2027, 1, 30)) == []  # too old to remember


def test_demo_detects_planted_cold_and_notes_flow(tmp_path):
    store = RawStore(tmp_path / "raw")
    generate(store, days=90, end=TODAY)
    notes_path = tmp_path / "notes.txt"
    db = tmp_path / "db.duckdb"
    build_database(store, db, notes_path)
    con = duckdb.connect(str(db), read_only=True)
    eps = flags.episodes(flags.load_flags(con), [])
    con.close()
    cold = {TODAY - timedelta(days=k) for k in (19, 18, 17)}
    cold_eps = [e for e in eps if any(e.start <= c <= e.end for c in cold)]
    assert len(cold_eps) == 1
    assert {f.metric.name for f in cold_eps[0].flags} >= {"night_hr", "night_breathing", "night_hrv"}

    answers = iter(["1 snotverkouden", ""] + ["q"] * 10)
    out = []
    saved = run_review(flags.open_episodes(eps, today=TODAY, recent_days=60), notes_path,
                       ask=lambda _: next(answers), out=out.append)
    assert saved == 1
    first = flags.open_episodes(eps, today=TODAY, recent_days=60)[0]
    note = notes.load(notes_path)[0]
    assert (note.start, note.end, note.tags) == (first.start, first.end, ["ziek"])

    build_database(store, db, notes_path)
    con = duckdb.connect(str(db), read_only=True)
    row = con.execute("SELECT note, tags FROM daily WHERE date = ?", [first.start]).fetchone()
    assert row == ("snotverkouden #ziek", ["ziek"])


def test_note_during_a_sync_is_kept(tmp_path, monkeypatch, capsys):
    """A sync holds the lock: the note waits, then is saved without the build, and the command says so."""
    import fcntl

    from neverhealth import cli

    data = tmp_path / "data"
    data.mkdir()
    monkeypatch.setattr(cli, "LOCK_WAIT_S", 0)
    with open(data / ".lock", "w") as held:
        fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)  # the running sync
        cli.main(["--data-dir", str(data), "note", "2026-10-03", "laat naar bed #laat"])
    captured = capsys.readouterr()
    assert "laat naar bed" in (data / "notes.txt").read_text()
    assert "volgende sync" in captured.err
    # Without a sync, the note gets the lock at once.
    cli.main(["--data-dir", str(data), "note", "2026-10-02", "ziek #ziek"])
    assert "volgende sync" not in capsys.readouterr().err
