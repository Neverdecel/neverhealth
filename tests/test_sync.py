"""End-to-end sync against a fake AccessLink, with synthetic answers."""

from datetime import date

import httpx
import pytest

from neverhealth.build import build_database
from neverhealth.client import AccessLink, AuthError
from neverhealth.store import RawStore
from neverhealth.sync import sync_all

TODAY = date(2026, 12, 7)

NIGHT = {
    "polar_user": "https://www.polaraccesslink.com/v3/users/1",
    "date": "2026-12-07",
    "sleep_start_time": "2026-12-06T23:39:07+01:00",
    "sleep_end_time": "2026-12-07T07:12:00+01:00",
    "device_id": "TESTDEV1",
    "continuity": 2.1, "continuity_class": 2,
    "light_sleep": 16000, "deep_sleep": 5000, "rem_sleep": 4000, "unrecognized_sleep_stage": 0,
    "sleep_score": 78, "total_interruption_duration": 1200,
    "hypnogram": {"23:39": 2, "00:50": 4, "01:23": 1, "06:59": 0},
    "heart_rate_samples": {"23:41": 66, "00:46": 58, "06:51": 61},
}
RECHARGE = {
    "date": "2026-12-07", "heart_rate_avg": 55, "beat_to_beat_avg": 1090, "heart_rate_variability_avg": 41,
    "breathing_rate_avg": 14.1, "nightly_recharge_status": 4, "ans_charge": 1.5, "ans_charge_status": 3,
    "hrv_samples": {"00:09": 40, "00:14": 43}, "breathing_samples": {"00:09": 14.0},
}
EXERCISE = {
    "id": "TESTEX1", "upload_time": "2026-12-06T18:30:00Z", "device": "Polar Loop",
    "start_time": "2026-12-06T17:00:00", "start_time_utc_offset": 60, "duration": "PT30M",
    "calories": 300, "heart_rate": {"average": 140, "maximum": 171}, "training_load": 60.0,
    "sport": "RUNNING", "has_route": False,
}


def fake_api(fail: dict[str, int] | None = None):
    calls = []
    fail = fail or {}

    def handler(req: httpx.Request) -> httpx.Response:
        path = req.url.path
        calls.append(path)
        if path in fail:
            return httpx.Response(fail[path])
        if path == "/v3/users/sleep":
            return httpx.Response(200, json={"nights": [NIGHT]})
        if path == "/v3/users/nightly-recharge":
            return httpx.Response(200, json={"recharges": [RECHARGE]})
        if path == "/v3/exercises":
            return httpx.Response(200, json=[EXERCISE])
        if path == "/v3/exercises/TESTEX1":
            assert req.url.params["samples"] == "true"
            return httpx.Response(200, json={**EXERCISE, "samples": [
                # The live API uses underscores and integer types; the spec says "sample-type": "0". Test both.
                {"recording_rate": 5, "sample_type": 0, "data": "100,,120,130"},
                {"recording-rate": None, "sample-type": "11", "data": "500,510,null,520"},
            ], "heart_rate_zones": [{"index": 0, "lower_limit": 100, "upper_limit": 120, "in_zone": "PT5M"}]})
        if path == "/v3/exercises/TESTEX1/fit":
            return httpx.Response(200, content=b"FITDATA")
        if path == "/v3/users/continuous-heart-rate/2026-12-06":
            return httpx.Response(200, json={"date": "2026-12-06", "heart_rate_samples": [
                {"heart_rate": 63, "sample_time": "00:02:00"}, {"heart_rate": 62, "sample_time": "00:07:00"}]})
        if path == "/v3/users/cardio-load/date":
            assert req.url.params["from"] == "2026-11-10"
            return httpx.Response(200, json=[{"date": "2026-12-06", "cardio_load_status": "MAINTAINING",
                                              "cardio_load": 60.0, "strain": 50.0, "tolerance": 55.0,
                                              "cardio_load_ratio": 0.9, "cardio_load_level": {"very-high": 150}}])
        if path == "/v3/users/physical-info":
            return httpx.Response(200, json={"weight": 80.0, "vo2_max": 45, "modified": "2026-12-01T10:00:00"})
        return httpx.Response(204)

    return handler, calls


def test_sync_and_build(tmp_path):
    handler, calls = fake_api(fail={"/v3/users/biosensing/ecg": 403})
    store = RawStore(tmp_path / "raw")
    with AccessLink("tok", 1, transport=httpx.MockTransport(handler), sleep=lambda s: None) as client:
        report = sync_all(client, store, today=TODAY, log=lambda m: None)

    assert report.counts["sleep"]["new"] == 1
    assert report.counts["exercise_fit"]["new"] == 1
    assert "ecg" in report.errors  # 403 on one resource does not stop the rest
    assert store.read("sleep", "2026-12-07")["data"]["sleep_score"] == 78
    assert (tmp_path / "raw/exercise_fit/TESTEX1.fit").read_bytes() == b"FITDATA"
    assert sum(1 for c in calls if c.startswith("/v3/users/continuous-heart-rate/")) == 28

    counts = build_database(store, tmp_path / "db.duckdb")
    assert counts["sleep"] == 1
    assert counts["sleep_hypnogram"] == 4
    assert counts["exercise_samples"] == 3 + 3  # nulls skipped
    assert counts["continuous_hr"] == 2

    import duckdb

    con = duckdb.connect(str(tmp_path / "db.duckdb"), read_only=True)
    hyp = con.execute("SELECT ts_start::VARCHAR, ts_end::VARCHAR, stage_name FROM sleep_hypnogram ORDER BY ts_start").fetchall()
    assert hyp[0] == ("2026-12-06 23:39:00", "2026-12-07 00:50:00", "lighter_nrem")
    assert hyp[-1] == ("2026-12-07 06:59:00", "2026-12-07 07:12:00", "wake")
    rr = con.execute("SELECT t_offset_s FROM exercise_samples WHERE sample_name='rr_interval' ORDER BY 1").fetchall()
    assert [r[0] for r in rr] == [0.5, 1.01, 1.53]
    hr = con.execute("SELECT t_offset_s FROM exercise_samples WHERE sample_name='heart_rate' ORDER BY 1").fetchall()
    assert [r[0] for r in hr] == [0, 10, 15]
    assert con.execute("SELECT lower_bpm, in_zone_s FROM exercise_hr_zones").fetchone() == (100.0, 300.0)
    hrv = con.execute("SELECT min(ts)::VARCHAR FROM recharge_hrv").fetchone()[0]
    assert hrv == "2026-12-07 00:09:00"
    row = con.execute("SELECT sleep_score, night_hrv_rmssd_ms FROM daily WHERE date = '2026-12-07'").fetchone()
    assert row == (78.0, 41.0)
    assert con.execute("SELECT level_very_high FROM cardio_load").fetchone()[0] == 150.0


def test_second_sync_skips_known_exercises(tmp_path):
    handler, calls = fake_api()
    store = RawStore(tmp_path / "raw")
    with AccessLink("tok", 1, transport=httpx.MockTransport(handler), sleep=lambda s: None) as client:
        sync_all(client, store, today=TODAY, log=lambda m: None)
        calls.clear()
        report = sync_all(client, store, today=TODAY, log=lambda m: None)
    assert "/v3/exercises/TESTEX1" not in calls
    assert "/v3/exercises/TESTEX1/fit" not in calls
    assert report.counts["sleep"]["unchanged"] == 1


def test_auth_error_aborts(tmp_path):
    handler, _ = fake_api(fail={"/v3/users/physical-info": 401})
    with AccessLink("tok", 1, transport=httpx.MockTransport(handler), sleep=lambda s: None) as client:
        with pytest.raises(AuthError):
            sync_all(client, RawStore(tmp_path / "raw"), today=TODAY, log=lambda m: None)
