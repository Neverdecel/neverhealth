"""Band records from two reads: no sample may get lost (synthetic data only)."""

import itertools
import json
from pathlib import Path

import pytest

from neverhealth import records
from neverhealth.remote import SUFFIX, Crypto, DirRemote, keygen, sync
from neverhealth.store import RawStore


def act(*starts: str) -> list:
    return [{"polarActivitySamplesDataList": [
        {"startTime": s, "activityInfoList": [{"activityClass": "SEDENTARY", "timeStamp": s}], "metSamples": [1.0], "stepSamples": [3]}
        for s in starts]}]


def test_activity_after_a_reset_keeps_both_reads():
    before = act("2026-11-10T00:00", "2026-11-10T08:00")
    after_reset = act("2026-11-10T19:00")
    out = records.combine_data("ble_activity_samples", before, after_reset)
    starts = [b["startTime"] for b in out[0]["polarActivitySamplesDataList"]]
    assert starts == ["2026-11-10T00:00", "2026-11-10T08:00", "2026-11-10T19:00"]


def test_a_growing_day_takes_the_new_read():
    first = act("2026-11-10T00:00")
    later = act("2026-11-10T00:00", "2026-11-10T08:00")
    assert records.combine_data("ble_activity_samples", first, later) == later


def test_heart_rate_union_by_start_time():
    old = [{"date": "2026-11-10", "samples": [{"startTime": "00:00:10.000", "hrSamples": [60]}, {"startTime": "06:00:10.000", "hrSamples": [55]}]}]
    new = [{"date": "2026-11-10", "samples": [{"startTime": "19:00:00.000", "hrSamples": [70]}]}]
    out = records.combine_data("ble_hr247", old, new)
    assert [s["startTime"] for s in out[0]["samples"]] == ["00:00:10.000", "06:00:10.000", "19:00:00.000"]


def test_day_totals_keep_the_bigger_day():
    full, after_reset = [{"steps": 8000, "activityCalories": 300}], [{"steps": 12, "activityCalories": 0}]
    assert records.combine_data("ble_daily_summary", full, after_reset) == full
    assert records.combine_data("ble_daily_summary", after_reset, full) == full


def test_other_kinds_take_the_newer_unless_empty():
    assert records.combine_data("ble_sleep", [{"night": 1}], [{"night": 2}]) == [{"night": 2}]
    assert records.combine_data("ble_sleep", [{"night": 1}], []) == [{"night": 1}]


def test_unknown_shape_keeps_the_bigger():
    assert records.combine_data("ble_hr247", [{"x": list(range(50))}], [{"x": [1]}]) == [{"x": list(range(50))}]


def test_sync_does_not_let_a_smaller_read_win(tmp_path):
    """The laptop has the full day. The phone uploads a smaller, newer read of the same day: the phone
    does no merge, it replaces the file in the bucket."""
    key = tmp_path / "k"
    keygen(key)
    crypto, bucket = Crypto.from_key_file(key), DirRemote(tmp_path / "bucket")
    laptop, name = tmp_path / "laptop", "raw/ble_activity_samples/2026-11-10.json"
    RawStore(laptop / "raw").put("ble_activity_samples", "2026-11-10", act("2026-11-10T00:00", "2026-11-10T08:00"), source="t")
    sync(laptop, bucket, crypto)
    phone_read = {"kind": "ble_activity_samples", "key": "2026-11-10", "source": "t", "first_fetched_at": "2099-01-01T00:00:00Z",
                  "fetched_at": "2099-01-01T00:00:00Z", "data": act("2026-11-10T19:00")}
    bucket.put(name + SUFFIX, crypto.seal(json.dumps(phone_read).encode()))
    result = sync(laptop, bucket, crypto)
    assert result.merged == [name]
    env = json.loads((laptop / name).read_text())
    starts = [b["startTime"] for b in env["data"][0]["polarActivitySamplesDataList"]]
    assert starts == ["2026-11-10T00:00", "2026-11-10T08:00", "2026-11-10T19:00"]
    stored = json.loads(crypto.open(bucket.get(name + SUFFIX)))  # and the bucket has the merged version again
    assert len(stored["data"][0]["polarActivitySamplesDataList"]) == 3


def test_the_same_samples_keep_their_form():
    """The heart rate blocks of one day stay separate blocks; an empty day stays as it is."""
    hr = [{"date": "2026-11-10", "samples": [{"startTime": f"0{i}:00:00.000", "hrSamples": [60]}]} for i in range(3)]
    assert records.combine_data("ble_hr247", hr, hr) == hr
    ppi = [{"date": "2026-11-09", "samples": {"startTime": t, "ppiValueList": [800]}} for t in ("10:00", "09:00")]
    assert records.combine_data("ble_ppi247", ppi, ppi) == ppi
    assert records.combine_data("ble_activity_samples", [{}], [{}]) == [{}]


def test_a_training_without_samples_does_not_replace_the_full_one():
    """The Polar SDK can return a training without the files that failed (docs/phone-app.md, "Hidden read errors")."""
    full = {"sessionSummary": "AAAA", "exercises": [{"index": 0, "exerciseSummary": "BBBB", "samples": "CCCCCCCC"}]}
    part = {"sessionSummary": "AAAA", "exercises": [{"index": 0, "exerciseSummary": "BBBB"}]}
    assert records.combine_data("ble_training", full, part) == full
    assert records.combine_data("ble_training", part, full) == full


def test_a_night_keeps_its_skin_temperature():
    skin = {"sleepSkinTemperatureCelsius": 34.5}
    old = [{"date": "2026-11-10", "result": {"sleepGoalMinutes": 480, "sleepSkinTemperatureResult": skin}}]
    new = [{"date": "2026-11-10", "result": {"sleepGoalMinutes": 450}}]
    assert records.combine_data("ble_sleep", old, new) == [
        {"date": "2026-11-10", "result": {"sleepGoalMinutes": 450, "sleepSkinTemperatureResult": skin}}]
    assert records.combine_data("ble_sleep", new, old) == old


# The same cases run on the phone (BandMergeTest).
CASES = json.loads((Path(__file__).parent / "fixtures/merge/cases.json").read_text())


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["name"])
def test_the_order_of_the_merge_does_not_matter(case):
    """The laptop can get the versions in each order: a part of the phone can be older or newer than the record."""
    reads = [{**r, "first_fetched_at": r["fetched_at"]} for r in case["reads"]]
    for order in itertools.permutations(reads):
        out = order[0]
        for read in order[1:]:
            out = records.combine(case["kind"], out, read)
        assert out["data"] == case["expect"], [r["fetched_at"] for r in order]
        assert out["first_fetched_at"] == reads[0]["fetched_at"]


def test_the_phone_training_with_more_samples_stays():
    full = {"start": "2026-11-10T08:00:00", "duration_s": 50, "hr": [120] * 50, "speed_kmh": [20.0] * 50}
    short = {"start": "2026-11-10T08:00:00", "duration_s": 50, "hr": [120] + [None] * 49, "speed_kmh": [None] * 50}
    for a, b in ((full, short), (short, full)):
        assert records.combine_data("phone_training", a, b) == full
