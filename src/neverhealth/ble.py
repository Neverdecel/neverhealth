"""Normalise the data that the phone app reads from the band (Polar BLE SDK 9).

The app writes one envelope per kind and day. Its `data` is the SDK result serialised by Gson:
a list with one item per day (one item per PPI block for ble_ppi247). Training sessions hold
the Polar protobuf files of the band as base64; `_pb_fields` reads them without Polar code.
The field numbers come from the generated classes in the SDK (fi.polar.remote.representation).

The functions fill the same tables as the AccessLink normalisers in build.py, plus `activity_met`.
`build.merge_sources` combines the two sources. The table `ppi_247` (only from the band) comes from
`ppi_rows`, one record at a time, because of its size.

Checked against AccessLink (one night, two trainings):
- sleep times, deep and REM, interruptions >= 90 s ("long"): equal. Light sleep and total
  interruption differ by one 30-second epoch.
- Nightly Recharge HRV, beat-to-beat, heart rate, breathing rate: equal.
- training start, duration, calories, HR average and maximum, time in each zone: equal.
Not checked yet: the recharge status and ANS rate scales, and the calorie definitions of the
daily summary. `uv run neverhealth compare` shows the differences on days that both sources have.
"""

from __future__ import annotations

import base64
import struct
from collections import Counter
from collections.abc import Iterator
from datetime import date, datetime, time, timedelta
from typing import Any

from .store import RawStore
from .timeutil import sleep_clock, time_of_day, to_date, wallclock

SOURCE = "ble"
Rows = dict[str, list[dict[str, Any]]]

# SDK SleepWakeState -> the hypnogram codes of AccessLink. The band does not split N1 and N2;
# AccessLink shows that night as stage 3 (light_nrem), so NONREM12 maps to 3.
SLEEP_STAGES = {"WAKE": (0, "wake"), "REM": (1, "rem"), "NONREM12": (3, "light_nrem"), "NONREM3": (4, "deep_nrem")}
UNKNOWN_STAGE = (5, "unknown")
LONG_INTERRUPTION_S = 90  # gives the same long/short split as Polar Flow

# The band splits moderate and vigorous activity into continuous and intermittent.
ACTIVITY_ZONES = {
    "CONTINUOUS_MODERATE": "MODERATE", "INTERMITTENT_MODERATE": "MODERATE",
    "CONTINUOUS_VIGOROUS": "VIGOROUS", "INTERMITTENT_VIGOROUS": "VIGOROUS",
}


def _num(v: Any) -> float | None:
    try:
        return None if v is None else float(v)
    except (TypeError, ValueError):
        return None


def _pos(v: Any) -> float | None:
    """Polar writes -1 (or -100, -1000) for "not available" in fields that cannot be negative."""
    f = _num(v)
    return f if f is not None and f > 0 else None


def _scale(v: Any, low: int, high: int) -> int | None:
    f = _num(v)
    return int(f) if f is not None and low <= f <= high else None


def _hms(d: dict[str, Any] | None) -> float | None:
    if not d:
        return None
    return d.get("hours", 0) * 3600 + d.get("minutes", 0) * 60 + d.get("seconds", 0) + d.get("millis", 0) / 1000


def _items(store: RawStore, kind: str) -> Iterator[tuple[str, dict[str, Any]]]:
    for key, data in store.iter_data(kind):
        for item in data if isinstance(data, list) else [data]:
            if isinstance(item, dict) and item:
                yield key, item


def _midnight(d: date) -> datetime:
    return datetime.combine(d, time())


# --- Protobuf wire format ----------------------------------------------------------------------

def _varint(buf: bytes, i: int) -> tuple[int, int]:
    result = shift = 0
    while True:
        b = buf[i]
        i += 1
        result |= (b & 0x7F) << shift
        shift += 7
        if b < 0x80:
            return result, i


def _pb_fields(buf: bytes) -> dict[int, list[Any]]:
    """Field number -> values. Varints are ints, length-delimited and fixed fields are bytes."""
    out: dict[int, list[Any]] = {}
    i = 0
    while i < len(buf):
        key, i = _varint(buf, i)
        number, wire = key >> 3, key & 7
        if wire == 0:
            value, i = _varint(buf, i)
        elif wire == 1:
            value, i = buf[i:i + 8], i + 8
        elif wire == 2:
            n, i = _varint(buf, i)
            value, i = buf[i:i + n], i + n
        elif wire == 5:
            value, i = buf[i:i + 4], i + 4
        else:
            raise ValueError(f"protobuf wire type {wire} not supported")
        out.setdefault(number, []).append(value)
    return out


def _pb(value: Any) -> dict[int, list[Any]]:
    if isinstance(value, str):
        value = base64.b64decode(value)
    return _pb_fields(value) if value else {}


def _one(msg: dict[int, list[Any]], number: int, default: Any = None) -> Any:
    return msg.get(number, [default])[0]


def _uints(msg: dict[int, list[Any]], number: int) -> list[int]:
    """A repeated uint32, packed (bytes) or not (ints)."""
    out: list[int] = []
    for v in msg.get(number, []):
        if isinstance(v, int):
            out.append(v)
            continue
        i = 0
        while i < len(v):
            x, i = _varint(v, i)
            out.append(x)
    return out


def _float(msg: dict[int, list[Any]], number: int) -> float | None:
    v = _one(msg, number)
    return struct.unpack("<f", v)[0] if isinstance(v, bytes) and len(v) == 4 else None


def _pb_duration(v: Any) -> float | None:
    if v is None:
        return None
    m = _pb(v)
    return _one(m, 1, 0) * 3600 + _one(m, 2, 0) * 60 + _one(m, 3, 0) + _one(m, 4, 0) / 1000


def _pb_local_time(v: Any) -> tuple[datetime | None, int | None]:
    """PbLocalDateTime -> (naive local time, UTC offset in minutes)."""
    if v is None:
        return None, None
    m = _pb(v)
    d, t = _pb(_one(m, 1, b"")), _pb(_one(m, 2, b""))
    try:
        ts = datetime(_one(d, 1), _one(d, 2), _one(d, 3), _one(t, 1, 0), _one(t, 2, 0), _one(t, 3, 0),
                      _one(t, 4, 0) * 1000)
    except (TypeError, ValueError):
        return None, None
    offset = _one(m, 4)
    if offset is not None and offset >= 1 << 31:  # int32 sent as a 64-bit varint
        offset -= 1 << 64
    return ts, offset


# --- Normalisers -------------------------------------------------------------------------------

def _sleep(store: RawStore, out: Rows) -> None:
    for key, item in _items(store, "ble_sleep"):
        r = item.get("result") or {}
        d = to_date(r.get("sleepResultDate") or item.get("date") or key)
        start, end = wallclock(r.get("sleepStartTime")), wallclock(r.get("sleepEndTime"))
        if d is None or start is None or end is None or end <= start:
            continue
        span = (end - start).total_seconds()
        phases = sorted(
            (p["secondsFromSleepStart"], p.get("state"))
            for p in r.get("sleepWakePhases") or [] if p.get("secondsFromSleepStart") is not None
        )
        totals: Counter[str] = Counter()
        short = long = 0.0
        for idx, (offset, state) in enumerate(phases):
            seg_end = min(phases[idx + 1][0] if idx + 1 < len(phases) else span, span)
            if seg_end <= offset:
                continue
            dur = seg_end - offset
            totals[state] += dur
            if state == "WAKE":
                if dur >= LONG_INTERRUPTION_S:
                    long += dur
                else:
                    short += dur
            stage, name = SLEEP_STAGES.get(state, UNKNOWN_STAGE)
            out["sleep_hypnogram"].append({
                "date": d, "ts_start": start + timedelta(seconds=offset), "ts_end": start + timedelta(seconds=seg_end),
                "duration_s": dur, "stage": stage, "stage_name": name,
            })
        light, deep, rem = totals["NONREM12"], totals["NONREM3"], totals["REM"]
        unknown = sum(v for k, v in totals.items() if k not in SLEEP_STAGES)
        goal = _pos(r.get("sleepGoalMinutes"))
        out["sleep"].append({
            "date": d, "sleep_start": start, "sleep_end": end, "sleep_span_s": span,
            "sleep_s": light + deep + rem if phases else None,
            "light_s": light if phases else None, "deep_s": deep if phases else None, "rem_s": rem if phases else None,
            "unrecognized_s": unknown if phases else None,
            "total_interruption_s": short + long if phases else None,
            "short_interruption_s": short if phases else None, "long_interruption_s": long if phases else None,
            "sleep_goal_s": goal * 60 if goal else None,
            # The last cycle entry (depth 0) marks the end, not a cycle.
            "sleep_cycles": sum(1 for c in r.get("sleepCycles") or [] if (_num(c.get("sleepDepthStart")) or 0) > 0),
            **sleep_clock(d, start, end),
            "device_id": r.get("deviceId"), "source": SOURCE,
        })
        skin = r.get("sleepSkinTemperatureResult") or {}
        temp = _pos(skin.get("sleepSkinTemperatureCelsius"))
        if temp is not None:
            dev = _num(skin.get("deviationFromBaseLine"))
            out["skin_temperature"].append({
                "date": to_date(skin.get("sleepResultDate")) or d, "skin_temp_c": temp,
                "deviation_c": dev if dev is not None and abs(dev) < 100 else None, "source": SOURCE,
            })


def _recharge(store: RawStore, out: Rows) -> None:
    for key, r in _items(store, "ble_nightly_recharge"):
        d = to_date(r.get("sleepResultDate") or key)
        if d is None:
            continue
        rri, resp = _pos(r.get("meanNightlyRecoveryRRI")), _pos(r.get("meanNightlyRecoveryRespirationInterval"))
        ans = _num(r.get("ansStatus"))
        out["nightly_recharge"].append({
            "date": d,
            # AccessLink reports whole beats per minute; 60000 / mean RRI matched it to the beat.
            "hr_avg": float(round(60000 / rri)) if rri else None, "beat_to_beat_avg_ms": rri,
            "hrv_rmssd_ms": _pos(r.get("meanNightlyRecoveryRMSSD")),
            "breathing_rate_avg": round(60000 / resp, 1) if resp else None,
            "nightly_recharge_status": _scale(r.get("recoveryIndicator"), 1, 6),
            "ans_charge_status": _scale(r.get("ansRate"), 1, 5),
            # Not AccessLink's ans_charge (-10..+10): the SDK documents -15.7..+15.7. -100 = not available.
            "ans_status": ans if ans is not None and abs(ans) <= 16 else None,
            "source": SOURCE,
        })


def _hr247(store: RawStore, out: Rows) -> None:
    for key, item in _items(store, "ble_hr247"):
        d = to_date(item.get("date") or key)
        if d is None:
            continue
        for block in item.get("samples") or []:
            if not block.get("startTime"):
                continue
            # Whole seconds, as AccessLink: "08:00:05.250" and AccessLink "08:00:05" are the same sample.
            t0 = (_midnight(d) + time_of_day(block["startTime"])).replace(microsecond=0)
            for i, hr in enumerate(block.get("hrSamples") or []):
                if hr:
                    out["continuous_hr"].append({"date": d, "ts": t0 + timedelta(seconds=i), "hr": float(hr), "source": SOURCE})


def ppi_rows(store: RawStore) -> Iterator[list[dict[str, Any]]]:
    """The rows of the table `ppi_247`, one list for each record (one day).

    A day has approximately 80 000 intervals. Thus `normalize` does not return them: build.py writes each list to
    the database before it reads the next record, and the memory of the build does not grow with the history.
    The intervals come only from the band, thus no merge with AccessLink is necessary.
    """
    for key, data in store.iter_data("ble_ppi247"):
        rows: list[dict[str, Any]] = []
        for item in data if isinstance(data, list) else [data]:
            if isinstance(item, dict) and item:
                _ppi_block(key, item, rows)
        if rows:
            yield rows


def _ppi_block(key: str, item: dict[str, Any], rows: list[dict[str, Any]]) -> None:
    d = to_date(item.get("date") or key)
    block = item.get("samples") or {}
    if d is not None and block.get("startTime"):
        t = _midnight(d) + time_of_day(block["startTime"])
        trigger = str(block.get("triggerType") or "").removeprefix("TRIGGER_TYPE_") or None
        errors, statuses = block.get("ppiErrorEstimateList") or [], block.get("statusList") or []
        for i, ppi in enumerate(block.get("ppiValueList") or []):
            st = statuses[i] if i < len(statuses) else {}
            rows.append({
                "date": d, "ts": t, "ppi_ms": float(ppi), "error_ms": _num(errors[i]) if i < len(errors) else None,
                "skin_contact": st.get("skinContact") == "SKIN_CONTACT_DETECTED" if st else None,
                "moving": st.get("movement") not in (None, "NO_MOVING_DETECTED") if st else None,
                # An offline interval is a gap in the recording, not a beat.
                "offline": st.get("intervalStatus") == "INTERVAL_DENOTES_OFFLINE_PERIOD" if st else None,
                "trigger": trigger,
            })
            t += timedelta(milliseconds=ppi)


def _activity_samples(store: RawStore, out: Rows) -> dict[date, tuple[datetime, int, float]]:
    """Steps, MET values and activity classes. Returns per date: end of the data, step total, step interval."""
    ends: dict[date, tuple[datetime, int, float]] = {}
    for _, item in _items(store, "ble_activity_samples"):
        for block in item.get("polarActivitySamplesDataList") or []:
            start = wallclock(block.get("startTime"))
            if start is None:
                continue
            met_iv, step_iv = _pos(block.get("metRecordingInterval")) or 30, _pos(block.get("stepRecordingInterval")) or 60
            mets, steps = block.get("metSamples") or [], block.get("stepSamples") or []
            end = start + timedelta(seconds=max(len(mets) * met_iv, len(steps) * step_iv))
            d = start.date()
            prev_end, prev_steps, _ = ends.get(d, (end, 0, step_iv))
            ends[d] = (max(prev_end, end), prev_steps + sum(int(n) for n in steps), step_iv)
            for i, met in enumerate(mets):
                ts = start + timedelta(seconds=i * met_iv)
                out["activity_met"].append({"date": ts.date(), "ts": ts, "met": _num(met)})
            for i, n in enumerate(steps):
                ts = start + timedelta(seconds=i * step_iv)
                out["activity_steps"].append({"date": ts.date(), "ts": ts, "steps": int(n), "filled": False})
            classes = sorted(
                (ts, c.get("activityClass"))
                for c in block.get("activityInfoList") or [] if (ts := wallclock(c.get("timeStamp"))) is not None
            )
            for idx, (ts, cls) in enumerate(classes):
                ts_end = classes[idx + 1][0] if idx + 1 < len(classes) else end
                if ts_end <= ts:
                    continue
                out["activity_zones"].append({
                    "date": ts.date(), "ts_start": ts, "ts_end": ts_end, "duration_s": (ts_end - ts).total_seconds(),
                    "zone": ACTIVITY_ZONES.get(cls, cls),
                })
    return ends


def _daily_summary(store: RawStore, out: Rows, ends: dict[date, tuple[datetime, int, float]]) -> None:
    for key, s in _items(store, "ble_daily_summary"):
        d = to_date(s.get("date") or key)
        if d is None:
            continue
        ct = s.get("activityClassTimes") or {}
        light = _hms(ct.get("timeLightActivity"))
        moderate = sum(_hms(ct.get(k)) or 0 for k in ("timeContinuousModerateActivity", "timeIntermittentModerateActivity"))
        vigorous = sum(_hms(ct.get(k)) or 0 for k in ("timeContinuousVigorousActivity", "timeIntermittentVigorousActivity"))
        goal = s.get("activityGoalSummary") or {}
        achieved, target = _num(goal.get("achievedActivity")), _pos(goal.get("activityGoal"))
        act, training, bmr = (_num(s.get(k)) for k in ("activityCalories", "trainingCalories", "bmrCalories"))
        end, step_total, step_iv = ends.get(d, (None, None, None))
        out["daily_activity"].append({
            "date": d, "start_time": _midnight(d), "end_time": end,
            "steps_total_reported": step_total, "steps_interval_s": step_iv,
            "active_s": (light or 0) + moderate + vigorous if ct else None, "inactive_s": _hms(ct.get("timeSedentary")),
            "daily_activity": achieved / target * 100 if achieved is not None and target else None,
            "calories": act + training + bmr if None not in (act, training, bmr) else None,
            "active_calories": act + training if None not in (act, training) else None,
            "steps": int(s["steps"]) if s.get("steps") is not None else None,
            "distance_from_steps_m": _num(s.get("activityDistance")),
            "sedentary_s": _hms(ct.get("timeSedentary")), "light_activity_s": light,
            "moderate_activity_s": moderate if ct else None, "vigorous_activity_s": vigorous if ct else None,
            "nonwear_s": _hms(ct.get("timeNonWear")), "bmr_calories": bmr, "training_calories": training,
            "source": SOURCE,
        })


def _skin_temp(store: RawStore, out: Rows) -> None:
    for key, item in _items(store, "ble_skin_temp"):
        d = to_date(item.get("date") or key)
        r = item.get("result") or {}
        if d is None:
            continue
        # recordingTimeDeltaMs counts from local midnight of the date: a file can start later,
        # when the band went on during the day.
        for s in r.get("skinTemperatureList") or []:
            delta, temp = _num(s.get("recordingTimeDeltaMs")), _num(s.get("temperature"))
            if delta is None or temp is None:
                continue
            out["body_temperature"].append({
                "period_start": _midnight(d), "ts": _midnight(d) + timedelta(milliseconds=delta), "temperature_c": temp,
                "measurement_type": r.get("measurementType"), "sensor_location": r.get("sensorLocation"),
            })


def _training(store: RawStore, out: Rows) -> None:
    for key, session in store.iter_data("ble_training"):
        if not isinstance(session, dict):
            continue
        summary = _pb(session.get("sessionSummary"))
        exercises = session.get("exercises") or []
        model = _one(summary, 4)
        hr = _pb(_one(summary, 8))
        zones = [_pb_duration(z) for z in summary.get(9, [])]
        for ex in exercises:
            base = _pb(ex.get("exerciseSummary"))
            start, offset = _pb_local_time(_one(base, 1))
            if start is None:
                continue
            ex_id = f"ble-{start:%Y%m%d-%H%M%S}"
            samples = _pb(ex.get("samples"))
            interval = _pb_duration(_one(samples, 1)) or 1.0
            offline = [(_one(_pb(o), 1, 0), _one(_pb(o), 2, 0)) for o in samples.get(3, [])]
            hr_samples = [
                (i * interval, v) for i, v in enumerate(_uints(samples, 2))
                if v and not any(a <= i <= b for a, b in offline)
            ]
            load = _pb(_one(base, 6))
            # Session statistics cover all exercises; with more than one, use the samples.
            single = len(exercises) == 1
            values = [v for _, v in hr_samples]
            out["exercises"].append({
                "id": ex_id, "start_time": start, "utc_offset_min": offset,
                "device": model.decode() if isinstance(model, bytes) else None,
                "sport_id": _one(_pb(_one(base, 3)), 1), "duration_s": _pb_duration(_one(base, 2)),
                "distance_m": _float(base, 4), "calories": _num(_one(base, 5)),
                "hr_avg": _num(_one(hr, 1)) if single and hr else (round(sum(values) / len(values)) if values else None),
                "hr_max": _num(_one(hr, 2)) if single and hr else (max(values) if values else None),
                "training_load": _num(_one(load, 1)),
                "carbohydrate_pct": _num(_one(load, 3)), "protein_pct": _num(_one(load, 4)), "fat_pct": _num(_one(load, 5)),
                "has_route": bool(ex.get("route") or ex.get("routeAdvanced")),
                "source": SOURCE,
            })
            for offset_s, v in hr_samples:
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": 0, "sample_name": "heart_rate", "unit": "bpm",
                    "t_offset_s": offset_s, "ts": start + timedelta(seconds=offset_s), "value": float(v),
                })
            elapsed = 0.0
            for rr in _uints(_pb(_one(samples, 28)), 1):
                elapsed += rr
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": 11, "sample_name": "rr_interval", "unit": "ms",
                    "t_offset_s": elapsed / 1000, "ts": start + timedelta(milliseconds=elapsed), "value": float(rr),
                })
            if single:
                for idx, in_zone in enumerate(zones):
                    out["exercise_hr_zones"].append({"exercise_id": ex_id, "zone_index": idx, "in_zone_s": in_zone})


# The sport of a phone recording, in the words of the AccessLink exercises.
PHONE_SPORTS = {"ride": "CYCLING", "workout": "OTHER"}


def _phone_training(store: RawStore, out: Rows) -> None:
    """The recordings of the training mode of the phone app (kind ``phone_training``).

    Heart rate each second and, for a ride, the GPS speed and the distance. The record holds no
    position. When a training file of the band overlaps the recording, the band file is the training:
    the recording only adds the speed, the distance, the skin temperature, the PPI and the placement
    of the band to it. Without a band file, the recording is its own training, with its heart rate.
    The phone applies the same rule (``Days.trainingsOf``), so the Load is the same on the two sides.
    """
    band = [e for e in out["exercises"] if e.get("start_time") is not None and e.get("duration_s")]
    for _key, rec in store.iter_data("phone_training"):
        if not isinstance(rec, dict):
            continue
        try:
            start = datetime.fromisoformat(str(rec.get("start")))
        except ValueError:
            continue
        duration = _num(rec.get("duration_s"))
        if not duration:
            continue
        end = start + timedelta(seconds=duration)
        step = _num(rec.get("interval_s")) or 1.0
        host = next((e for e in band
                     if e["start_time"] < end and start < e["start_time"] + timedelta(seconds=e["duration_s"])), None)
        if host is None:
            ex_id = f"phone-{start:%Y%m%d-%H%M%S}"
            base = start
            out["exercises"].append({
                "id": ex_id, "start_time": start, "device": "neverhealth-app",
                "sport": PHONE_SPORTS.get(str(rec.get("sport")), "OTHER"), "detailed_sport_info": rec.get("sport"),
                "duration_s": duration, "distance_m": _num(rec.get("distance_m")),
                "hr_avg": _num(rec.get("hr_avg")), "hr_max": _num(rec.get("hr_max")),
                "has_route": False, "source": "phone", "placement": rec.get("placement"),
            })
            for i, v in enumerate(rec.get("hr") or []):
                if _pos(v) is not None:
                    out["exercise_samples"].append({
                        "exercise_id": ex_id, "sample_type": 0, "sample_name": "heart_rate", "unit": "bpm",
                        "t_offset_s": i * step, "ts": start + timedelta(seconds=i * step), "value": float(v),
                    })
            elapsed = 0.0
            for rr in rec.get("rr_ms") or []:
                elapsed += float(rr)
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": 11, "sample_name": "rr_interval", "unit": "ms",
                    "t_offset_s": elapsed / 1000, "ts": start + timedelta(milliseconds=elapsed), "value": float(rr),
                })
            zones = rec.get("zones") or {}
            bounds = list(zones.get("from_bpm") or [])
            for idx, in_zone in enumerate(rec.get("zone_s") or []):
                out["exercise_hr_zones"].append({
                    "exercise_id": ex_id, "zone_index": idx,
                    "lower_bpm": _num(bounds[idx]) if idx < len(bounds) else None,
                    "upper_bpm": (bounds[idx + 1] - 1) if idx + 1 < len(bounds) else _num(zones.get("max")),
                    "in_zone_s": _num(in_zone),
                })
        else:
            ex_id = host["id"]
            base = host["start_time"]
            if host.get("distance_m") is None:
                host["distance_m"] = _num(rec.get("distance_m"))
            if rec.get("placement"):
                host["placement"] = rec.get("placement")
        for stype, name, unit, values in ((1, "speed", "km/h", rec.get("speed_kmh")),
                                          (10, "distance", "m", rec.get("distance_cum_m")),
                                          (12, "skin_temperature", "C", rec.get("skin_c"))):
            for i, v in enumerate(values or []):
                if v is None:
                    continue
                ts = start + timedelta(seconds=i * step)
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": stype, "sample_name": name, "unit": unit,
                    "t_offset_s": (ts - base).total_seconds(), "ts": ts, "value": float(v),
                })
        # The PPI beats of the band, each with the time of the beat (ms after the start of the recording).
        ppi = rec.get("ppi") or {}
        times = ppi.get("t_ms") or []
        for stype, name, unit, values in ((13, "ppi", "ms", ppi.get("ms")),
                                          (14, "ppi_error", "ms", ppi.get("error_ms")),
                                          (15, "ppi_blocker", "flag", ppi.get("blocker"))):
            for t, v in zip(times, values or []):
                if t is None or v is None:
                    continue
                ts = start + timedelta(milliseconds=float(t))
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": stype, "sample_name": name, "unit": unit,
                    "t_offset_s": (ts - base).total_seconds(), "ts": ts, "value": float(v),
                })


def normalize(store: RawStore, out: Rows) -> None:
    _sleep(store, out)
    _recharge(store, out)
    _hr247(store, out)  # ppi_247: ppi_rows, one record at a time (build.py)
    ends = _activity_samples(store, out)
    _daily_summary(store, out, ends)
    _skin_temp(store, out)
    _training(store, out)
    _phone_training(store, out)  # after _training: it joins the band's training files
