"""The unusual periods and the notes of the phone. PeriodsTest.kt and NoteStoreTest.kt run the same cases."""

import json
from dataclasses import replace
from datetime import date, timedelta
from pathlib import Path

import duckdb
import pyarrow as pa
import pytest

from neverhealth import flags, notes, scores
from neverhealth.build import build_database
from neverhealth.config import load_settings
from neverhealth.demo import generate
from neverhealth.store import RawStore

FIXTURES = Path(__file__).parent / "fixtures"
CASES = json.loads((FIXTURES / "periods" / "cases.json").read_text())
NOTES = json.loads((FIXTURES / "notes" / "cases.json").read_text())


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["name"])
def test_shared_cases(case):
    rows = [{name: None for name, _ in scores.SCORE_COLUMNS} | r | {"date": date.fromisoformat(r["date"])} for r in case["rows"]]
    con = duckdb.connect()
    con.register("_s", pa.Table.from_pylist(rows, schema=pa.schema(scores.SCORE_COLUMNS)))
    con.execute("CREATE TABLE scores AS SELECT * FROM _s")
    con.execute(flags.views_sql())
    found = flags.episodes(flags.load_flags(con), [])
    assert [(e.start.isoformat(), e.end.isoformat()) for e in found] == [(p["start"], p["end"]) for p in case["periods"]]
    for episode, expected in zip(found, case["periods"]):
        worst = {f.metric.name: (f.value, f.baseline, f.z) for f in episode.flags if f in episode.worst_per_metric()}
        assert worst.keys() == {w["metric"] for w in expected["worst"]}
        for w in expected["worst"]:
            assert worst[w["metric"]] == pytest.approx((w["value"], w["normal"], w["z"]), abs=1e-6)


def test_phone_notes_shared_cases():
    found = notes.from_phone(NOTES["hostile"] + NOTES["records"])
    assert [(n.start.isoformat(), n.end.isoformat(), n.text) for n in found] == [(n["from"], n["to"], n["line"]) for n in NOTES["notes"]]
    assert notes.from_phone(reversed(NOTES["records"])) == found  # the order of the records has no effect
    assert found[0].tags == ["laat", "ziek"]


def test_a_tag_in_the_text_is_not_added_again():
    record = NOTES["records"][0] | {"text": "Flu #Ziek"}
    assert [n.text for n in notes.from_phone([record])] == ["Flu #Ziek"]


def test_a_phone_note_explains_the_period_on_the_laptop(tmp_path, capsys):
    """The record from the bucket gets to `daily`, to the review and to the list of the notes, and never to notes.txt."""
    from neverhealth import cli

    data = tmp_path / "data"
    store = RawStore(data / "raw")
    today = date.today()
    generate(store, days=90, end=today)
    settings = replace(load_settings(), data_dir=data)
    build_database(store, settings.db_path, settings.notes_path)
    before = cli._open_episodes(settings, recent_days=60)
    cold = next(e for e in before if e.start <= today - timedelta(days=18) <= e.end)

    record = {"id": "n1", "from": cold.start.isoformat(), "to": cold.end.isoformat(), "text": "A cold", "tags": ["ziek"],
              "written": "2026-11-10T09:15:30.123Z"}
    store.put(notes.PHONE_KIND, "2026-11-10T09-15-30.123Z", record, source="neverhealth-app")
    build_database(store, settings.db_path, settings.notes_path)
    con = duckdb.connect(str(settings.db_path), read_only=True)
    assert con.execute("SELECT note, tags FROM daily WHERE date = ?", [cold.start]).fetchone() == ("A cold #ziek", ["ziek"])
    con.close()
    after = cli._open_episodes(settings, recent_days=60)
    assert [e.start for e in after] == [e.start for e in before if e.start != cold.start]
    cli.main(["--data-dir", str(data), "note"])
    assert "A cold #ziek" in capsys.readouterr().out
    assert not settings.notes_path.exists()

    # The user removes the note on the phone: the period is open again.
    store.put(notes.PHONE_KIND, "2026-11-11T09-15-30.123Z", record | {"text": "", "tags": [], "written": "2026-11-11T09:15:30.123Z"},
              source="neverhealth-app")
    assert [e.start for e in cli._open_episodes(settings, recent_days=60)] == [e.start for e in before]
