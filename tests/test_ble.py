"""Band data (ble_* kinds) and the merge with AccessLink.

The fixtures are synthetic. They have the shapes that the band gives (Polar BLE SDK 9,
serialised by the phone app with Gson).
"""

import struct
from datetime import date, datetime

import duckdb

from neverhealth import ble
from neverhealth.build import build_database, compare_sources, normalize, normalize_ble
from neverhealth.cli import main
from neverhealth.store import RawStore

D = "2026-11-10"
SDK = "polar-ble-sdk/9.0.0"


# --- Protobuf, as the band writes it ------------------------------------------------------------

def _v(n: int) -> bytes:
    n &= (1 << 64) - 1
    out = bytearray()
    while True:
        b, n = n & 0x7F, n >> 7
        out.append(b | (0x80 if n else 0))
        if not n:
            return bytes(out)


def _msg(*fields: tuple[int, object]) -> bytes:
    out = b""
    for num, value in fields:
        if isinstance(value, int):
            out += _v(num << 3) + _v(value)
        elif isinstance(value, float):
            out += _v(num << 3 | 5) + struct.pack("<f", value)
        else:
            out += _v(num << 3 | 2) + _v(len(value)) + value
    return out


def _packed(xs: list[int]) -> bytes:
    return b"".join(_v(x) for x in xs)


def _ldt(h: int, m: int, s: int, tz: int) -> bytes:
    return _msg((1, _msg((1, 2026), (2, 11), (3, 10))), (2, _msg((1, h), (2, m), (3, s), (4, 0))), (4, tz))


def _dur(h: int, m: int, s: int) -> bytes:
    return _msg((1, h), (2, m), (3, s))


def _b64(b: bytes) -> str:
    import base64
    return base64.b64encode(b).decode()


def _session(h: int, m: int, tz: int = 60) -> dict:
    zones = [(9, _dur(0, 1, 0))] * 5
    return {
        "reference": {"date": D, "path": f"/U/0/20261110/E/{h:02d}{m:02d}00/TSESS.BPB"},
        "sessionSummary": _b64(_msg((1, _ldt(h, m, 0, tz)), (4, b"Polar_TEST"), (5, _dur(0, 0, 10)), (7, 300),
                                    (8, _msg((1, 130), (2, 170))), *zones)),
        "exercises": [{
            "index": 0,
            "exerciseSummary": _b64(_msg((1, _ldt(h, m, 0, tz)), (2, _dur(0, 0, 10)), (3, _msg((1, 83))), (5, 300),
                                         (6, _msg((3, 70), (4, 0), (5, 30))))),
            # HR every second; index 2 is 0 (no value), indices 5..6 are an offline period.
            "samples": _b64(_msg((1, _dur(0, 0, 1)), (2, _packed([120, 121, 0, 123, 124, 125, 126, 127, 128, 129])),
                                 (3, _msg((1, 5), (2, 6))), (28, _msg((1, _packed([500, 510])))))),
        }],
    }


def _put_ble(store: RawStore) -> None:
    store.put("ble_sleep", D, [{"date": D, "result": {
        "sleepResultDate": D, "deviceId": "TESTDEV1", "sleepGoalMinutes": 480,
        "sleepStartTime": "2026-11-09T23:00:00+01:00", "sleepEndTime": "2026-11-10T07:00:00+01:00",
        "sleepWakePhases": [{"secondsFromSleepStart": o, "state": s} for o, s in [
            (0, "WAKE"), (30, "NONREM12"), (3600, "NONREM3"), (7200, "REM"), (9000, "WAKE"), (9060, "NONREM12"),
            (20000, "WAKE"), (20120, "REM"), (28800, "NONREM12"), (28830, "WAKE"),
        ]],
        "sleepCycles": [{"secondsFromSleepStart": 5000, "sleepDepthStart": 0.8},
                        {"secondsFromSleepStart": 9000, "sleepDepthStart": 0.9},
                        {"secondsFromSleepStart": 30000, "sleepDepthStart": 0.0}],
        "sleepSkinTemperatureResult": {"sleepResultDate": D, "sleepSkinTemperatureCelsius": 34.5,
                                       "deviationFromBaseLine": -1000.0},
    }}], source=SDK)
    store.put("ble_nightly_recharge", D, [{
        "sleepResultDate": D, "meanNightlyRecoveryRRI": 1000, "meanNightlyRecoveryRMSSD": 50,
        "meanNightlyRecoveryRespirationInterval": 4000, "ansStatus": -100.0, "recoveryIndicator": 4, "ansRate": -1,
    }], source=SDK)
    store.put("ble_hr247", D, [{"date": D, "samples": [
        {"hrSamples": [60], "startTime": "10:00:05.900", "triggerType": "TRIGGER_TYPE_TIMED"},
        {"hrSamples": [100, 101, 0, 103], "startTime": "11:00:00.000", "triggerType": "TRIGGER_TYPE_HIGH_ACTIVITY"},
    ]}], source=SDK)
    store.put("ble_ppi247", D, [{"date": D, "samples": {
        "startTime": "03:00:00.000", "triggerType": "TRIGGER_TYPE_AUTOMATIC",
        "ppiValueList": [800, 1000], "ppiErrorEstimateList": [5, 6],
        "statusList": [
            {"skinContact": "SKIN_CONTACT_DETECTED", "movement": "NO_MOVING_DETECTED", "intervalStatus": "INTERVAL_IS_ONLINE"},
            {"skinContact": "NO_SKIN_CONTACT", "movement": "MOVING_DETECTED",
             "intervalStatus": "INTERVAL_DENOTES_OFFLINE_PERIOD"},
        ],
    }}], source=SDK)
    store.put("ble_activity_samples", "2026-11-09", [{}], source=SDK)  # a day the band no longer has
    store.put("ble_activity_samples", D, [{"polarActivitySamplesDataList": [{
        "startTime": f"{D}T00:00", "metRecordingInterval": 30, "stepRecordingInterval": 60,
        "metSamples": [1.0, 1.0, 3.5, 4.0], "stepSamples": [0, 10],
        "activityInfoList": [{"activityClass": "SLEEP", "factor": 1.0, "timeStamp": f"{D}T00:00"},
                             {"activityClass": "CONTINUOUS_MODERATE", "factor": 1.0, "timeStamp": f"{D}T00:01"}],
    }]}], source=SDK)
    store.put("ble_daily_summary", D, [{
        "date": D, "steps": 10, "activityCalories": 100, "trainingCalories": 50, "bmrCalories": 1500,
        "activityDistance": 7.0, "activityGoalSummary": {"achievedActivity": 50.0, "activityGoal": 200.0},
        "activityClassTimes": {
            "timeLightActivity": {"hours": 1, "minutes": 0, "seconds": 0, "millis": 0},
            "timeContinuousModerateActivity": {"hours": 0, "minutes": 30, "seconds": 0, "millis": 0},
            "timeIntermittentVigorousActivity": {"hours": 0, "minutes": 10, "seconds": 0, "millis": 0},
            "timeSedentary": {"hours": 5, "minutes": 0, "seconds": 0, "millis": 0},
            "timeNonWear": {"hours": 0, "minutes": 0, "seconds": 30, "millis": 0},
        },
    }], source=SDK)
    store.put("ble_skin_temp", D, [{"date": D, "result": {
        "measurementType": "TM_SKIN_TEMPERATURE", "sensorLocation": "SL_DISTAL",
        "skinTemperatureList": [{"recordingTimeDeltaMs": 3600000, "temperature": 33.0}],
    }}], source=SDK)
    store.put("ble_training", f"{D}_U-0-20261110-E-080000-TSESS.BPB", _session(8, 0), source=SDK)
    store.put("ble_training", f"{D}_U-0-20261110-E-180000-TSESS.BPB", _session(18, 0, tz=-300), source=SDK)


def _put_accesslink(store: RawStore) -> None:
    store.put("sleep", D, {
        "date": D, "sleep_start_time": "2026-11-09T23:00:00+01:00", "sleep_end_time": "2026-11-10T07:00:00+01:00",
        "light_sleep": 14000, "deep_sleep": 3600, "rem_sleep": 10480, "sleep_score": 80,
        "hypnogram": {"23:00": 0, "23:01": 3}, "heart_rate_samples": {},
    }, source="accesslink")
    store.put("activities", D, {
        "start_time": f"{D}T00:00", "end_time": f"{D}T00:01", "steps": 5,
        "samples": {"date": D, "steps": {"interval_ms": 60000, "samples": [{"timestamp": f"{D}T00:00:00", "steps": 5}]}},
    }, source="accesslink")
    store.put("continuous_hr", D, {"date": D, "heart_rate_samples": [
        {"sample_time": "09:00:00", "heart_rate": 55}, {"sample_time": "10:00:05", "heart_rate": 61},
    ]}, source="accesslink")
    store.put("exercises", "AL1", {
        "id": "AL1", "start_time": f"{D}T08:00:00", "sport": "OTHER", "detailed_sport_info": "OTHER_INDOOR",
        "device": "Polar Loop Gen 2", "duration": "PT10S", "calories": 300,
        "heart_rate": {"average": 130, "maximum": 170},
        "samples": [{"sample_type": 0, "recording_rate": 1, "data": "120,121,122"}],
    }, source="accesslink")


def test_ble_normalise(tmp_path):
    store = RawStore(tmp_path / "raw")
    _put_ble(store)
    rows = normalize_ble(store)

    (s,) = rows["sleep"]
    assert (s["light_s"], s["deep_s"], s["rem_s"]) == (14510, 3600, 10480)
    assert s["sleep_s"] == 28590 and s["sleep_span_s"] == 28800
    # Wake segments: 30 s and 60 s are short, 120 s is long. Phases at or after the end are dropped.
    assert (s["short_interruption_s"], s["long_interruption_s"]) == (90, 120)
    assert s["sleep_cycles"] == 2 and s["sleep_goal_s"] == 28800 and s["source"] == "ble"
    assert len(rows["sleep_hypnogram"]) == 8
    assert {r["stage_name"] for r in rows["sleep_hypnogram"]} == {"wake", "light_nrem", "deep_nrem", "rem"}
    assert rows["skin_temperature"] == [{"date": date(2026, 11, 10), "skin_temp_c": 34.5, "deviation_c": None, "source": "ble"}]

    (r,) = rows["nightly_recharge"]
    assert (r["hr_avg"], r["breathing_rate_avg"], r["hrv_rmssd_ms"]) == (60.0, 15.0, 50.0)
    assert (r["nightly_recharge_status"], r["ans_charge_status"], r["ans_status"]) == (4, None, None)

    hr = [(x["ts"].time().isoformat(), x["hr"]) for x in rows["continuous_hr"]]
    assert hr == [("10:00:05", 60.0), ("11:00:00", 100.0), ("11:00:01", 101.0), ("11:00:03", 103.0)]

    assert rows["ppi_247"] == []  # written one record at a time by build_database
    ppi = [r for part in ble.ppi_rows(store) for r in part]
    assert [x["ts"] for x in ppi] == [datetime(2026, 11, 10, 3), datetime(2026, 11, 10, 3, 0, 0, 800000)]
    assert (ppi[0]["skin_contact"], ppi[0]["moving"], ppi[0]["offline"], ppi[0]["trigger"]) == (True, False, False, "AUTOMATIC")
    assert (ppi[1]["skin_contact"], ppi[1]["moving"], ppi[1]["offline"]) == (False, True, True)

    assert [z["zone"] for z in rows["activity_zones"]] == ["SLEEP", "MODERATE"]
    assert rows["activity_zones"][-1]["ts_end"] == datetime(2026, 11, 10, 0, 2)
    assert len(rows["activity_met"]) == 4 and [x["steps"] for x in rows["activity_steps"]] == [0, 10]

    (a,) = rows["daily_activity"]
    assert (a["active_s"], a["inactive_s"], a["daily_activity"]) == (6000, 18000, 25.0)
    assert (a["calories"], a["active_calories"], a["steps_total_reported"]) == (1650, 150, 10)
    assert a["end_time"] == datetime(2026, 11, 10, 0, 2)

    assert rows["body_temperature"][0]["ts"] == datetime(2026, 11, 10, 1)

    ex = {e["id"]: e for e in rows["exercises"]}
    e = ex["ble-20261110-080000"]
    assert (e["duration_s"], e["calories"], e["hr_avg"], e["hr_max"], e["sport_id"]) == (10, 300, 130, 170, 83)
    assert (e["utc_offset_min"], e["device"], e["fat_pct"], e["carbohydrate_pct"]) == (60, "Polar_TEST", 30, 70)
    assert ex["ble-20261110-180000"]["utc_offset_min"] == -300
    samples = [x for x in rows["exercise_samples"] if x["exercise_id"] == e["id"]]
    assert [x["t_offset_s"] for x in samples if x["sample_type"] == 0] == [0, 1, 3, 4, 7, 8, 9]
    assert [x["t_offset_s"] for x in samples if x["sample_type"] == 11] == [0.5, 1.01]
    assert [z["in_zone_s"] for z in rows["exercise_hr_zones"] if z["exercise_id"] == e["id"]] == [60] * 5


def test_merge_with_accesslink(tmp_path):
    store = RawStore(tmp_path / "raw")
    _put_ble(store)
    _put_accesslink(store)
    rows = normalize(store)

    (s,) = rows["sleep"]
    assert s["source"] == "accesslink+ble"
    assert (s["light_s"], s["sleep_score"], s["sleep_cycles"]) == (14000, 80, 2)  # AccessLink first, band fills
    assert len(rows["sleep_hypnogram"]) == 2  # AccessLink has a hypnogram for the date

    (a,) = rows["daily_activity"]  # the band has the later snapshot
    assert (a["source"], a["steps"], a["steps_total_reported"]) == ("ble+accesslink", 10, 10)
    assert [x["steps"] for x in rows["activity_steps"]] == [0, 10]

    hr = sorted((x["ts"].time().isoformat(), x["hr"], x["source"]) for x in rows["continuous_hr"])
    assert hr[:2] == [("09:00:00", 55, "accesslink"), ("10:00:05", 61, "accesslink")]  # AccessLink wins
    assert len(hr) == 5

    ex = {e["id"]: e for e in rows["exercises"]}
    assert set(ex) == {"AL1", "ble-20261110-180000"}
    assert ex["AL1"]["source"] == "accesslink+ble" and ex["AL1"]["fat_pct"] == 30
    # A band-only exercise gets the sport and device name of the pair.
    assert (ex["ble-20261110-180000"]["sport"], ex["ble-20261110-180000"]["device"]) == ("OTHER", "Polar Loop Gen 2")
    al1 = [x for x in rows["exercise_samples"] if x["exercise_id"] == "AL1"]
    assert sum(x["sample_type"] == 0 for x in al1) == 3  # AccessLink HR kept
    assert sum(x["sample_type"] == 11 for x in al1) == 2  # band RR added

    db = tmp_path / "db.duckdb"
    counts = build_database(store, db)
    con = duckdb.connect(str(db), read_only=True)
    assert con.execute("SELECT steps, skin_temp_c, night_hrv_rmssd_ms, exercises FROM daily").fetchone() == (10, 34.5, 50.0, 2)
    # ppi_247 is written one record at a time, and the build counts it.
    assert counts["ppi_247"] == 2
    assert con.execute("SELECT ts, skin_contact, offline FROM ppi_247 ORDER BY ts").fetchall() == [
        (datetime(2026, 11, 10, 3), True, False), (datetime(2026, 11, 10, 3, 0, 0, 800000), False, True)]


def test_compare_sources(tmp_path):
    store = RawStore(tmp_path / "raw")
    _put_ble(store)
    _put_accesslink(store)
    diffs = {(d["table"], d["field"]): d for d in compare_sources(store)}
    assert diffs[("sleep", "deep_s")]["same"]
    assert not diffs[("sleep", "light_s")]["same"]
    assert diffs[("exercises", "hr_avg")]["same"]
    assert ("nightly_recharge", "hr_avg") not in diffs  # AccessLink has no recharge for the date


def test_compare_cli(tmp_path, capsys):
    data = tmp_path / "data"
    main(["--data-dir", str(data), "compare"])
    assert "Nog geen dagen" in capsys.readouterr().out
    store = RawStore(data / "raw")
    _put_ble(store)
    _put_accesslink(store)
    main(["--data-dir", str(data), "compare"])
    out = capsys.readouterr().out
    assert "≠ light_s" in out and "deep_s" not in out
    main(["--data-dir", str(data), "compare", "--all"])
    assert "= deep_s" in capsys.readouterr().out



def test_recharge_rounding_half_to_even(tmp_path):
    # Days.kt on the phone rounds the same way (Math.rint): RRI 960 ms -> 62.5 -> 62 bpm.
    store = RawStore(tmp_path / "raw")
    store.put("ble_nightly_recharge", "2026-11-10", [{"sleepResultDate": "2026-11-10", "meanNightlyRecoveryRRI": 960,
              "meanNightlyRecoveryRMSSD": 40, "meanNightlyRecoveryRespirationInterval": 4000}], source="test")
    row = normalize_ble(store)["nightly_recharge"][0]
    assert (row["hr_avg"], row["breathing_rate_avg"]) == (62.0, 15.0)


# --- The training mode of the phone app (phone_training) ----------------------------------------

APP = "neverhealth-app"

def _phone(start: str, sport: str, hr: list, kmh: list | None = None, dist: list | None = None, **extra) -> dict:
    """A record as TrainingMode.kt writes it: one sample each second, no position."""
    values = [v for v in hr if v]
    rec = {
        "sport": sport, "start": start, "duration_s": len(hr), "band_exercise": False, "app": "test",
        "zones": {"rest": 60, "max": 190, "from_bpm": [125, 138, 151, 164, 177]},
        "hr_avg": round(sum(values) / len(values)), "hr_max": max(values), "zone_s": [1, 0, 1, 1, 0],
        "interval_s": 1, "hr": hr, "rr_ms": [500, 510],
    }
    if kmh is not None:
        rec.update(distance_m=dist[-1], moving_s=3, speed_avg_kmh=25.1, speed_kmh=kmh, distance_cum_m=dist)
    rec.update(extra)
    return rec


def test_phone_training(tmp_path):
    store = RawStore(tmp_path / "raw")
    _put_ble(store)  # the band has training files at 08:00 and 18:00, of 10 s each
    # A ride without a band file: its own exercise, with its heart rate.
    store.put("phone_training", f"{D}T12-00", _phone(f"{D}T12:00", "ride", [130, None, 150, 160],
                                                     kmh=[20.0, 25.2, None, 30.0], dist=[0.0, 7.0, 14.0, 22.3]), source=APP)
    # A workout over the band file of 08:00: the band file is the training.
    store.put("phone_training", f"{D}T07-59-58", _phone(f"{D}T07:59:58", "workout", [100] * 30), source=APP)
    # A ride over the band file of 18:00: its speed and distance join the band exercise.
    # Loop on the upper arm, with the live skin temperature and the PPI (version 0.8.0).
    store.put("phone_training", f"{D}T18-00-05", _phone(
        f"{D}T18:00:05", "ride", [140, 141], kmh=[18.0, 19.0], dist=[0.0, 5.1], placement="upper_arm",
        skin_c=[31.25, None],
        ppi={"t_ms": [400, 1250], "ms": [820, 850], "error_ms": [9, 12], "blocker": [1, 0], "contact": [1, 1]},
    ), source=APP)
    rows = normalize_ble(store)

    ex = {e["id"]: e for e in rows["exercises"]}
    assert set(ex) == {"ble-20261110-080000", "ble-20261110-180000", "phone-20261110-120000"}
    p = ex["phone-20261110-120000"]
    assert (p["sport"], p["duration_s"], p["distance_m"], p["hr_avg"], p["source"], p["has_route"]) == \
        ("CYCLING", 4, 22.3, 147, "phone", False)

    def samples(ex_id: str, stype: int) -> list[tuple[float, float]]:
        return [(x["t_offset_s"], x["value"]) for x in rows["exercise_samples"]
                if x["exercise_id"] == ex_id and x["sample_type"] == stype]

    assert samples(p["id"], 0) == [(0, 130), (2, 150), (3, 160)]
    assert samples(p["id"], 1) == [(0, 20.0), (1, 25.2), (3, 30.0)]
    assert samples(p["id"], 10)[-1] == (3, 22.3)
    assert samples(p["id"], 11) == [(0.5, 500), (1.01, 510)]
    zones = [(z["lower_bpm"], z["upper_bpm"], z["in_zone_s"]) for z in rows["exercise_hr_zones"] if z["exercise_id"] == p["id"]]
    assert zones == [(125, 137, 1), (138, 150, 0), (151, 163, 1), (164, 176, 1), (177, 190, 0)]

    # The band files keep their own heart rate; the ride adds speed with offsets from the band start.
    assert len(samples("ble-20261110-080000", 0)) == 7
    assert samples("ble-20261110-180000", 1) == [(5, 18.0), (6, 19.0)]
    assert ex["ble-20261110-180000"]["distance_m"] == 5.1
    assert ex["ble-20261110-180000"]["placement"] == "upper_arm"
    assert samples("ble-20261110-180000", 12) == [(5, 31.25)]
    assert samples("ble-20261110-180000", 13) == [(5.4, 820), (6.25, 850)]
    assert samples("ble-20261110-180000", 14) == [(5.4, 9), (6.25, 12)]
    assert samples("ble-20261110-180000", 15) == [(5.4, 1), (6.25, 0)]
    assert ex["phone-20261110-120000"]["placement"] is None  # a record from before version 0.8.0

    # Through the merge of the two sources, the recording keeps its sport.
    merged = {e["id"]: e for e in normalize(store)["exercises"]}
    assert merged["phone-20261110-120000"]["sport"] == "CYCLING"
