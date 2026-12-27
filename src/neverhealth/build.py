"""Rebuild the DuckDB database from the raw store.

Every run builds a fresh database file next to the old one and swaps it in, so
open read-only notebook connections never block a rebuild. All timestamp
columns are naive local wall-clock time (see timeutil).
"""

from __future__ import annotations

import os
from collections.abc import Callable
from datetime import date, datetime, time, timedelta
from pathlib import Path
from typing import Any

import duckdb
import pyarrow as pa

from . import ble, body, flags, notes, scores
from .store import RawStore
from .timeutil import (
    anchor, duration_s, epoch_to_local, night_ref, sleep_clock, time_of_day, to_date, utc_to_local, wallclock,
)

ACCESSLINK = "accesslink"

D, TS, I, F, S, B = pa.date32(), pa.timestamp("us"), pa.int64(), pa.float64(), pa.string(), pa.bool_()

SCHEMAS: dict[str, list[tuple[str, pa.DataType]]] = {
    "sleep": [
        ("date", D), ("sleep_start", TS), ("sleep_end", TS), ("sleep_span_s", F), ("sleep_s", F),
        ("light_s", F), ("deep_s", F), ("rem_s", F), ("unrecognized_s", F),
        ("total_interruption_s", F), ("short_interruption_s", F), ("long_interruption_s", F),
        ("continuity", F), ("continuity_class", I), ("sleep_score", F), ("sleep_charge", I),
        ("sleep_goal_s", F), ("sleep_rating", I), ("sleep_cycles", I),
        ("group_duration_score", F), ("group_solidity_score", F), ("group_regeneration_score", F),
        ("bedtime_h", F), ("waketime_h", F), ("midpoint_h", F), ("device_id", S), ("source", S),
    ],
    "sleep_hypnogram": [
        ("date", D), ("ts_start", TS), ("ts_end", TS), ("duration_s", F), ("stage", I), ("stage_name", S),
    ],
    "sleep_hr": [("date", D), ("ts", TS), ("hr", F)],
    "nightly_recharge": [
        ("date", D), ("hr_avg", F), ("beat_to_beat_avg_ms", F), ("hrv_rmssd_ms", F), ("breathing_rate_avg", F),
        ("nightly_recharge_status", I), ("ans_charge", F), ("ans_charge_status", I),
        ("ans_status", F), ("source", S),
    ],
    "recharge_hrv": [("date", D), ("ts", TS), ("hrv_ms", F)],
    "recharge_breathing": [("date", D), ("ts", TS), ("breaths_per_min", F)],
    "daily_activity": [
        ("date", D), ("start_time", TS), ("end_time", TS), ("active_s", F), ("inactive_s", F),
        ("daily_activity", F), ("calories", F), ("active_calories", F), ("steps", I),
        ("inactivity_alert_count", I), ("distance_from_steps_m", F), ("steps_total_reported", I),
        ("steps_interval_s", F),
        # Only from the band:
        ("sedentary_s", F), ("light_activity_s", F), ("moderate_activity_s", F), ("vigorous_activity_s", F),
        ("nonwear_s", F), ("bmr_calories", F), ("training_calories", F), ("source", S),
    ],
    "activity_steps": [("date", D), ("ts", TS), ("steps", I), ("filled", B)],
    "activity_zones": [("date", D), ("ts_start", TS), ("ts_end", TS), ("duration_s", F), ("zone", S)],
    "inactivity_stamps": [("date", D), ("ts", TS)],
    "continuous_hr": [("date", D), ("ts", TS), ("hr", F), ("source", S)],
    # Only from the band: MET value every 30 s, and 24/7 beat-to-beat intervals.
    "activity_met": [("date", D), ("ts", TS), ("met", F)],
    "ppi_247": [
        ("date", D), ("ts", TS), ("ppi_ms", F), ("error_ms", F), ("skin_contact", B), ("moving", B),
        ("offline", B), ("trigger", S),
    ],
    "exercises": [
        ("id", S), ("start_time", TS), ("utc_offset_min", I), ("upload_time", TS), ("device", S),
        ("sport", S), ("detailed_sport_info", S), ("duration_s", F), ("distance_m", F), ("calories", F),
        ("hr_avg", F), ("hr_max", F), ("training_load", F), ("running_index", F),
        ("fat_pct", F), ("carbohydrate_pct", F), ("protein_pct", F), ("has_route", B),
        ("tlp_cardio_load", F), ("tlp_muscle_load", F), ("tlp_perceived_load", F),
        ("tlp_cardio_interpretation", S), ("tlp_user_rpe", S), ("sport_id", I), ("source", S),
        ("placement", S),
    ],
    "exercise_samples": [
        ("exercise_id", S), ("sample_type", I), ("sample_name", S), ("unit", S),
        ("t_offset_s", F), ("ts", TS), ("value", F),
    ],
    "exercise_hr_zones": [
        ("exercise_id", S), ("zone_index", I), ("lower_bpm", F), ("upper_bpm", F), ("in_zone_s", F),
    ],
    "exercise_route": [
        ("exercise_id", S), ("ts", TS), ("latitude", F), ("longitude", F), ("satellites", I), ("fix", I),
    ],
    "cardio_load": [
        ("date", D), ("status", S), ("cardio_load", F), ("strain", F), ("tolerance", F),
        ("cardio_load_ratio", F), ("level_very_low", F), ("level_low", F), ("level_medium", F),
        ("level_high", F), ("level_very_high", F),
    ],
    "sleepwise_alertness": [
        ("sleep_period_start", TS), ("sleep_period_end", TS), ("period_start", TS), ("period_end", TS),
        ("grade", F), ("grade_type", S), ("grade_classification", S), ("validity", S),
        ("sleep_inertia", S), ("sleep_type", S), ("result_type", S),
    ],
    "sleepwise_alertness_hourly": [
        ("sleep_period_start", TS), ("ts_start", TS), ("ts_end", TS), ("alertness_level", S), ("validity", S),
    ],
    "sleepwise_circadian_bedtime": [
        ("period_start", TS), ("period_end", TS), ("preferred_sleep_start", TS), ("preferred_sleep_end", TS),
        ("sleep_gate_start", TS), ("sleep_gate_end", TS), ("quality", S), ("validity", S), ("result_type", S),
    ],
    "skin_temperature": [("date", D), ("skin_temp_c", F), ("deviation_c", F), ("source", S)],
    "body_temperature": [
        ("period_start", TS), ("ts", TS), ("temperature_c", F), ("measurement_type", S), ("sensor_location", S),
    ],
    "skin_contacts": [("period_start", TS), ("ts", TS), ("on_skin", B)],
    "spo2": [
        ("test_time", TS), ("test_status", S), ("spo2_pct", F), ("spo2_class", S), ("spo2_deviation", S),
        ("quality_avg_pct", F), ("hr_avg", F), ("hrv_ms", F), ("hrv_deviation", S), ("altitude_m", F),
    ],
    "ecg": [
        ("test_time", TS), ("hr_avg", F), ("hrv_ms", F), ("hrv_level", S), ("rri_ms", F),
        ("ptt_systolic_ms", F), ("ptt_diastolic_ms", F), ("ptt_quality_index", F),
    ],
    "ecg_samples": [("test_time", TS), ("t_ms", I), ("amplitude_mv", F)],
    "physical_info": [
        ("snapshot_date", D), ("modified", TS), ("weight_kg", F), ("height_cm", F), ("birthday", D), ("gender", S),
        ("max_hr", F), ("resting_hr", F), ("aerobic_threshold", F), ("anaerobic_threshold", F), ("vo2_max", F),
        ("weight_source", S), ("training_background", S), ("typical_day", S),
    ],
    # From data/notes.txt and the notes of the phone (not the API): one row per date a note covers.
    "note_days": [("date", D), ("text", S), ("tags", pa.list_(S))],
}

HYPNOGRAM_STAGES = {0: "wake", 1: "rem", 2: "lighter_nrem", 3: "light_nrem", 4: "deep_nrem", 5: "unknown"}

# AccessLink appendix "Exercise sample types".
SAMPLE_TYPES: dict[int, tuple[str, str]] = {
    0: ("heart_rate", "bpm"), 1: ("speed", "km/h"), 2: ("cadence", "rpm"), 3: ("altitude", "m"),
    4: ("power", "W"), 5: ("power_pedaling_index", "%"), 6: ("power_lr_balance", "%"),
    7: ("air_pressure", "hPa"), 8: ("running_cadence", "spm"), 9: ("temperature", "C"),
    10: ("distance", "m"), 11: ("rr_interval", "ms"),
    # Only from the training mode of the phone app (ble.py, _phone_training): not in AccessLink.
    12: ("skin_temperature", "C"), 13: ("ppi", "ms"), 14: ("ppi_error", "ms"), 15: ("ppi_blocker", "flag"),
}
RR_SAMPLE_TYPE = 11


def _f(v: Any) -> float | None:
    if v is None or v == "" or v == "null":
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _i(v: Any) -> int | None:
    f = _f(v)
    return int(f) if f is not None else None


def _kv(d: dict[str, Any], name: str) -> Any:
    """Read a hyphenated spec key; the live API often spells it with underscores (sample_type, in_zone)."""
    v = d.get(name)
    return d.get(name.replace("-", "_")) if v is None else v


def _avail(v: Any) -> float | None:
    """Polar writes -1 for "not available" in fields that cannot be negative (loads, ratios, scales)."""
    f = _f(v)
    return None if f is None or f < 0 else f


Rows = dict[str, list[dict[str, Any]]]


def _norm_sleep(store: RawStore, out: Rows) -> dict[date, datetime]:
    starts: dict[date, datetime] = {}
    for _, n in store.iter_data("sleep"):
        d = to_date(n.get("date"))
        start, end = wallclock(n.get("sleep_start_time")), wallclock(n.get("sleep_end_time"))
        if d is None:
            continue
        if start is not None:
            starts[d] = start
        light, deep, rem = _f(n.get("light_sleep")), _f(n.get("deep_sleep")), _f(n.get("rem_sleep"))
        staged = [x for x in (light, deep, rem) if x is not None]
        out["sleep"].append({
            "date": d, "sleep_start": start, "sleep_end": end,
            "sleep_span_s": (end - start).total_seconds() if start and end else None,
            "sleep_s": sum(staged) if staged else None,
            "light_s": light, "deep_s": deep, "rem_s": rem,
            "unrecognized_s": _f(n.get("unrecognized_sleep_stage")),
            "total_interruption_s": _f(n.get("total_interruption_duration")),
            "short_interruption_s": _f(n.get("short_interruption_duration")),
            "long_interruption_s": _f(n.get("long_interruption_duration")),
            "continuity": _f(n.get("continuity")), "continuity_class": _i(n.get("continuity_class")),
            "sleep_score": _f(n.get("sleep_score")), "sleep_charge": _i(_avail(n.get("sleep_charge"))),
            "sleep_goal_s": _f(n.get("sleep_goal")), "sleep_rating": _i(n.get("sleep_rating")),
            "sleep_cycles": _i(n.get("sleep_cycles")),
            "group_duration_score": _f(n.get("group_duration_score")),
            "group_solidity_score": _f(n.get("group_solidity_score")),
            "group_regeneration_score": _f(n.get("group_regeneration_score")),
            **sleep_clock(d, start, end),
            "device_id": n.get("device_id"), "source": ACCESSLINK,
        })

        ref = start or night_ref(d)
        slack = timedelta(hours=2) if start else timedelta(0)
        points = sorted((anchor(ref, k, slack), _i(v)) for k, v in (n.get("hypnogram") or {}).items())
        for idx, (ts, stage) in enumerate(points):
            ts_end = points[idx + 1][0] if idx + 1 < len(points) else end
            if ts_end is None or ts_end <= ts:
                continue
            out["sleep_hypnogram"].append({
                "date": d, "ts_start": ts, "ts_end": ts_end, "duration_s": (ts_end - ts).total_seconds(),
                "stage": stage, "stage_name": HYPNOGRAM_STAGES.get(stage, str(stage)),
            })
        for k, v in (n.get("heart_rate_samples") or {}).items():
            out["sleep_hr"].append({"date": d, "ts": anchor(ref, k, slack), "hr": _f(v)})
    return starts


def _norm_recharge(store: RawStore, out: Rows, sleep_starts: dict[date, datetime]) -> None:
    for _, r in store.iter_data("nightly_recharge"):
        d = to_date(r.get("date"))
        if d is None:
            continue
        out["nightly_recharge"].append({
            "date": d, "hr_avg": _f(r.get("heart_rate_avg")), "beat_to_beat_avg_ms": _f(r.get("beat_to_beat_avg")),
            "hrv_rmssd_ms": _f(r.get("heart_rate_variability_avg")),
            "breathing_rate_avg": _f(r.get("breathing_rate_avg")),
            "nightly_recharge_status": _i(r.get("nightly_recharge_status")),
            "ans_charge": _f(r.get("ans_charge")), "ans_charge_status": _i(r.get("ans_charge_status")),
            "source": ACCESSLINK,
        })
        ref = sleep_starts.get(d) or night_ref(d)
        slack = timedelta(hours=2) if d in sleep_starts else timedelta(0)
        for k, v in (r.get("hrv_samples") or {}).items():
            out["recharge_hrv"].append({"date": d, "ts": anchor(ref, k, slack), "hrv_ms": _f(v)})
        for k, v in (r.get("breathing_samples") or {}).items():
            out["recharge_breathing"].append({"date": d, "ts": anchor(ref, k, slack), "breaths_per_min": _f(v)})


def _norm_activities(store: RawStore, out: Rows) -> None:
    for key, a in store.iter_data("activities"):
        samples = a.get("samples") or {}
        d = to_date(samples.get("date") or a.get("start_time") or key)
        if d is None:
            continue
        steps = samples.get("steps") or {}
        interval_ms = _i(steps.get("interval_ms"))
        out["daily_activity"].append({
            "date": d, "start_time": wallclock(a.get("start_time")), "end_time": wallclock(a.get("end_time")),
            "active_s": duration_s(a.get("active_duration")), "inactive_s": duration_s(a.get("inactive_duration")),
            "daily_activity": _f(a.get("daily_activity")), "calories": _f(a.get("calories")),
            "active_calories": _f(a.get("active_calories")), "steps": _i(a.get("steps")),
            "inactivity_alert_count": _i(a.get("inactivity_alert_count")),
            "distance_from_steps_m": _f(a.get("distance_from_steps")),
            "steps_total_reported": _i(steps.get("total_steps")),
            "steps_interval_s": interval_ms / 1000 if interval_ms else None, "source": ACCESSLINK,
        })

        # Polar drops consecutive samples with the same step count; a gap longer
        # than interval_ms means the previous value repeated. Re-expand them.
        pts = sorted(
            (ts, _i(s.get("steps")) or 0)
            for s in steps.get("samples") or []
            if (ts := wallclock(s.get("timestamp"))) is not None
        )
        step = timedelta(milliseconds=interval_ms) if interval_ms else None
        for idx, (ts, value) in enumerate(pts):
            out["activity_steps"].append({"date": d, "ts": ts, "steps": value, "filled": False})
            if step is None or idx + 1 >= len(pts):
                continue
            t = ts + step
            while t < pts[idx + 1][0]:
                out["activity_steps"].append({"date": d, "ts": t, "steps": value, "filled": True})
                t += step

        day_end = datetime.combine(d + timedelta(days=1), time())
        zones = sorted(
            (ts, z.get("zone"))
            for z in (samples.get("activity_zones") or {}).get("samples") or []
            if (ts := wallclock(z.get("timestamp"))) is not None
        )
        for idx, (ts, zone) in enumerate(zones):
            ts_end = zones[idx + 1][0] if idx + 1 < len(zones) else max(day_end, ts)
            out["activity_zones"].append({
                "date": d, "ts_start": ts, "ts_end": ts_end, "duration_s": (ts_end - ts).total_seconds(), "zone": zone,
            })
        # Spec: a list of {"stamp": ...}; the live API wraps it as {"samples": [...]} like activity_zones.
        stamps = samples.get("inactivity_stamps") or []
        if isinstance(stamps, dict):
            stamps = stamps.get("samples") or []
        for stamp in stamps:
            ts = wallclock((stamp.get("stamp") or stamp.get("timestamp")) if isinstance(stamp, dict) else stamp)
            if ts is not None:
                out["inactivity_stamps"].append({"date": d, "ts": ts})


def _norm_continuous_hr(store: RawStore, out: Rows) -> None:
    for key, c in store.iter_data("continuous_hr"):
        d = to_date(c.get("date") or key)
        if d is None:
            continue
        midnight = datetime.combine(d, time())
        for s in c.get("heart_rate_samples") or []:
            if s.get("sample_time") and s.get("heart_rate") is not None:
                out["continuous_hr"].append({
                    "date": d, "ts": midnight + time_of_day(s["sample_time"]), "hr": _f(s["heart_rate"]), "source": ACCESSLINK,
                })


def _route_time(value: Any, start: datetime | None) -> datetime | None:
    if not value:
        return None
    if isinstance(value, str) and value.startswith("P"):
        secs = duration_s(value)
        return start + timedelta(seconds=secs) if start and secs is not None else None
    try:
        return wallclock(value)
    except ValueError:
        return None


def _norm_exercises(store: RawStore, out: Rows) -> None:
    for key, ex in store.iter_data("exercises"):
        ex_id = ex.get("id") or key
        start = wallclock(ex.get("start_time"))
        hr = ex.get("heart_rate") or {}
        tlp = ex.get("training_load_pro") or {}
        out["exercises"].append({
            "id": ex_id, "start_time": start, "utc_offset_min": _i(ex.get("start_time_utc_offset")),
            "upload_time": wallclock(ex.get("upload_time")), "device": ex.get("device"),
            "sport": ex.get("sport"), "detailed_sport_info": ex.get("detailed_sport_info"),
            "duration_s": duration_s(ex.get("duration")), "distance_m": _f(ex.get("distance")),
            "calories": _f(ex.get("calories")), "hr_avg": _f(hr.get("average")), "hr_max": _f(hr.get("maximum")),
            "training_load": _f(ex.get("training_load")), "running_index": _f(_kv(ex, "running-index")),
            "fat_pct": _f(ex.get("fat_percentage")), "carbohydrate_pct": _f(ex.get("carbohydrate_percentage")),
            "protein_pct": _f(ex.get("protein_percentage")), "has_route": ex.get("has_route"),
            "tlp_cardio_load": _avail(tlp.get("cardio-load")), "tlp_muscle_load": _avail(tlp.get("muscle-load")),
            # Perceived load is RPE x duration: 0 when no RPE was entered, which is "unknown", not "no load".
            "tlp_perceived_load": None if tlp.get("user-rpe") in (None, "UNKNOWN") else _f(tlp.get("perceived-load")),
            "tlp_cardio_interpretation": tlp.get("cardio-load-interpretation"), "tlp_user_rpe": tlp.get("user-rpe"),
            "source": ACCESSLINK,
        })
        for sample in ex.get("samples") or []:
            stype = _i(_kv(sample, "sample-type"))
            name, unit = SAMPLE_TYPES.get(stype, (f"type_{stype}", None))
            rate = _f(_kv(sample, "recording-rate"))
            elapsed_ms = 0.0
            for idx, raw in enumerate(str(sample.get("data") or "").split(",")):
                value = _f(raw)
                if stype == RR_SAMPLE_TYPE or not rate:
                    if value is None:
                        continue
                    elapsed_ms += value
                    offset = elapsed_ms / 1000
                else:
                    offset = idx * rate
                if value is None:
                    continue
                out["exercise_samples"].append({
                    "exercise_id": ex_id, "sample_type": stype, "sample_name": name, "unit": unit,
                    "t_offset_s": offset, "ts": start + timedelta(seconds=offset) if start else None, "value": value,
                })
        for z in ex.get("heart_rate_zones") or []:
            out["exercise_hr_zones"].append({
                "exercise_id": ex_id, "zone_index": _i(z.get("index")), "lower_bpm": _f(_kv(z, "lower-limit")),
                "upper_bpm": _f(_kv(z, "upper-limit")), "in_zone_s": duration_s(_kv(z, "in-zone")),
            })
        for p in ex.get("route") or []:
            out["exercise_route"].append({
                "exercise_id": ex_id, "ts": _route_time(p.get("time"), start), "latitude": _f(p.get("latitude")),
                "longitude": _f(p.get("longitude")), "satellites": _i(p.get("satellites")), "fix": _i(p.get("fix")),
            })


def _norm_cardio_load(store: RawStore, out: Rows) -> None:
    for key, c in store.iter_data("cardio_load"):
        levels = c.get("cardio_load_level") or {}
        load = _avail(c.get("cardio_load"))
        strain = _avail(c.get("strain"))
        if load is None and not strain:
            strain = None  # days before the device existed: the API reports load -1, strain 0
        out["cardio_load"].append({
            "date": to_date(c.get("date") or key), "status": c.get("cardio_load_status"),
            "cardio_load": load, "strain": strain,
            "tolerance": _avail(c.get("tolerance")), "cardio_load_ratio": _avail(c.get("cardio_load_ratio")),
            "level_very_low": _f(levels.get("very_low")), "level_low": _f(levels.get("low")),
            "level_medium": _f(levels.get("medium")), "level_high": _f(levels.get("high")),
            "level_very_high": _f(levels.get("very_high", levels.get("very-high"))),
        })


def _norm_sleepwise(store: RawStore, out: Rows) -> None:
    for _, a in store.iter_data("sleepwise_alertness"):
        off = _i(a.get("sleep_timezone_offset_minutes"))
        sp_start = utc_to_local(a.get("sleep_period_start_time"), off)
        out["sleepwise_alertness"].append({
            "sleep_period_start": sp_start, "sleep_period_end": utc_to_local(a.get("sleep_period_end_time"), off),
            "period_start": utc_to_local(a.get("period_start_time"), off),
            "period_end": utc_to_local(a.get("period_end_time"), off),
            "grade": _f(a.get("grade")), "grade_type": a.get("grade_type"),
            "grade_classification": a.get("grade_classification"), "validity": a.get("validity"),
            "sleep_inertia": a.get("sleep_inertia"), "sleep_type": a.get("sleep_type"),
            "result_type": a.get("result_type"),
        })
        for h in a.get("hourly_data") or []:
            out["sleepwise_alertness_hourly"].append({
                "sleep_period_start": sp_start, "ts_start": utc_to_local(h.get("start_time"), off),
                "ts_end": utc_to_local(h.get("end_time"), off), "alertness_level": h.get("alertness_level"),
                "validity": h.get("validity"),
            })
    for _, c in store.iter_data("sleepwise_circadian_bedtime"):
        off = _i(c.get("sleep_timezone_offset_minutes"))
        out["sleepwise_circadian_bedtime"].append({
            "period_start": utc_to_local(c.get("period_start_time"), off),
            "period_end": utc_to_local(c.get("period_end_time"), off),
            "preferred_sleep_start": utc_to_local(c.get("preferred_sleep_period_start_time"), off),
            "preferred_sleep_end": utc_to_local(c.get("preferred_sleep_period_end_time"), off),
            "sleep_gate_start": utc_to_local(c.get("sleep_gate_start_time"), off),
            "sleep_gate_end": utc_to_local(c.get("sleep_gate_end_time"), off),
            "quality": c.get("quality"), "validity": c.get("validity"), "result_type": c.get("result_type"),
        })


def _norm_biosensing(store: RawStore, out: Rows) -> None:
    for key, s in store.iter_data("skin_temperature"):
        out["skin_temperature"].append({
            "date": to_date(s.get("sleep_date") or key),
            "skin_temp_c": _f(s.get("sleep_time_skin_temperature_celsius")),
            "deviation_c": _f(s.get("deviation_from_baseline_celsius")), "source": ACCESSLINK,
        })
    for _, p in store.iter_data("body_temperature"):
        start = utc_to_local(p.get("start_time"))
        for s in p.get("samples") or []:
            delta = _f(s.get("recording_time_delta_milliseconds")) or 0
            out["body_temperature"].append({
                "period_start": start, "ts": start + timedelta(milliseconds=delta) if start else None,
                "temperature_c": _f(s.get("temperature_celsius")), "measurement_type": p.get("measurement_type"),
                "sensor_location": p.get("sensor_location"),
            })
    for _, p in store.iter_data("skin_contacts"):
        start = utc_to_local(p.get("start_time"))
        for s in p.get("skin_contact_changes") or []:
            delta = _f(s.get("recording_time_delta_milliseconds")) or 0
            out["skin_contacts"].append({
                "period_start": start, "ts": start + timedelta(milliseconds=delta) if start else None,
                "on_skin": s.get("skin_contact"),
            })
    for _, t in store.iter_data("spo2"):
        out["spo2"].append({
            "test_time": epoch_to_local(_f(t.get("test_time")), _i(t.get("time_zone_offset"))),
            "test_status": t.get("test_status"), "spo2_pct": _f(t.get("blood_oxygen_percent")),
            "spo2_class": t.get("spo2_class"), "spo2_deviation": t.get("spo2_value_deviation_from_baseline"),
            "quality_avg_pct": _f(t.get("spo2_quality_average_percent")),
            "hr_avg": _f(t.get("average_heart_rate_bpm")), "hrv_ms": _f(t.get("heart_rate_variability_ms")),
            "hrv_deviation": t.get("spo2_hrv_deviation_from_baseline"), "altitude_m": _f(t.get("altitude_meters")),
        })
    for _, t in store.iter_data("ecg"):
        tt = epoch_to_local(_f(t.get("test_time")), _i(t.get("time_zone_offset")))
        out["ecg"].append({
            "test_time": tt, "hr_avg": _f(t.get("average_heart_rate_bpm")),
            "hrv_ms": _f(t.get("heart_rate_variability_ms")), "hrv_level": t.get("heart_rate_variability_level"),
            "rri_ms": _f(t.get("rri_ms")), "ptt_systolic_ms": _f(t.get("pulse_transit_time_systolic_ms")),
            "ptt_diastolic_ms": _f(t.get("pulse_transit_time_diastolic_ms")),
            "ptt_quality_index": _f(t.get("pulse_transit_time_quality_index")),
        })
        for s in t.get("samples") or []:
            out["ecg_samples"].append({
                "test_time": tt, "t_ms": _i(s.get("recording_time_delta_ms")), "amplitude_mv": _f(s.get("amplitude_mv")),
            })


def _norm_physical_info(store: RawStore, out: Rows) -> None:
    for key, p in store.iter_data("physical_info"):
        out["physical_info"].append({
            "snapshot_date": to_date(key), "modified": wallclock(p.get("modified")),
            "weight_kg": _f(p.get("weight")), "height_cm": _f(p.get("height")),
            "birthday": to_date(p.get("birthday")), "gender": p.get("gender"),
            "max_hr": _f(p.get("maximum_heart_rate")), "resting_hr": _f(p.get("resting_heart_rate")),
            "aerobic_threshold": _f(p.get("aerobic_threshold")), "anaerobic_threshold": _f(p.get("anaerobic_threshold")),
            "vo2_max": _f(p.get("vo2_max")), "weight_source": p.get("weight_source"),
            "training_background": p.get("training_background"), "typical_day": p.get("typical_day"),
        })


VIEWS_SQL = """
-- The Loop samples every 5 minutes, with 1-second bursts (workouts, spot checks). Averaging raw samples
-- would weight those bursts heavily, so day statistics are taken over 5-minute bin means instead.
CREATE VIEW continuous_hr_daily AS
WITH bins AS (
    SELECT date, time_bucket(INTERVAL 5 MINUTE, ts) AS bin, avg(hr) AS hr, max(hr) AS hr_peak, count(*) AS n
    FROM continuous_hr GROUP BY ALL
)
SELECT date, sum(n) AS hr_samples, count(*) AS hr_bins, avg(hr) AS hr_mean, min(hr) AS hr_min,
       max(hr_peak) AS hr_max, quantile_cont(hr, 0.05) AS hr_p05
FROM bins GROUP BY date;

CREATE VIEW exercise_daily AS
SELECT start_time::DATE AS date, count(*) AS exercises, sum(duration_s) AS exercise_s,
       sum(training_load) AS exercise_training_load, sum(calories) AS exercise_calories
FROM exercises GROUP BY 1;

CREATE VIEW activity_steps_check AS
SELECT a.date, a.steps AS steps_summary, a.steps_total_reported, s.steps_from_samples,
       s.steps_from_samples - a.steps_total_reported AS diff
FROM daily_activity a
LEFT JOIN (SELECT date, sum(steps) AS steps_from_samples FROM activity_steps GROUP BY date) s USING (date);

CREATE VIEW daily AS
WITH dates AS (
    SELECT date FROM daily_activity UNION SELECT date FROM sleep UNION SELECT date FROM nightly_recharge
    UNION SELECT date FROM continuous_hr_daily UNION SELECT date FROM cardio_load WHERE cardio_load IS NOT NULL
    UNION SELECT date FROM exercise_daily
)
SELECT
    d.date, dayname(d.date) AS weekday, isodow(d.date) >= 6 AS weekend,
    a.steps, a.calories, a.active_calories, a.active_s, a.daily_activity, a.distance_from_steps_m,
    s.sleep_start, s.sleep_end, s.sleep_s, s.sleep_span_s, s.light_s, s.deep_s, s.rem_s,
    s.sleep_s / nullif(s.sleep_span_s, 0) AS sleep_efficiency,
    s.sleep_score, s.continuity, s.total_interruption_s, s.sleep_charge, s.sleep_cycles,
    s.bedtime_h, s.waketime_h, s.midpoint_h,
    r.hr_avg AS night_hr_avg, r.hrv_rmssd_ms AS night_hrv_rmssd_ms, r.breathing_rate_avg AS night_breathing_rate,
    r.ans_charge, r.nightly_recharge_status,
    c.cardio_load, c.strain, c.tolerance, c.cardio_load_ratio, c.status AS cardio_load_status,
    h.hr_mean AS day_hr_mean, h.hr_min AS day_hr_min, h.hr_p05 AS day_hr_p05, h.hr_samples,
    h.hr_bins * 5 / 1440 AS hr_coverage,
    t.skin_temp_c, t.deviation_c AS skin_temp_deviation_c,
    coalesce(e.exercises, 0) AS exercises, coalesce(e.exercise_s, 0) AS exercise_s,
    coalesce(e.exercise_training_load, 0) AS exercise_training_load,
    n.note, coalesce(n.tags, []::VARCHAR[]) AS tags
FROM dates d
LEFT JOIN daily_activity a USING (date)
LEFT JOIN sleep s USING (date)
LEFT JOIN nightly_recharge r USING (date)
LEFT JOIN cardio_load c USING (date)
LEFT JOIN continuous_hr_daily h USING (date)
LEFT JOIN skin_temperature t USING (date)
LEFT JOIN exercise_daily e USING (date)
LEFT JOIN (
    SELECT date, string_agg(text, ' | ') AS note, list_distinct(flatten(list(tags))) AS tags
    FROM note_days GROUP BY date
) n USING (date)
ORDER BY d.date;
"""


def _norm_notes(notes_path: Path | None, store: RawStore, out: Rows) -> None:
    for note in notes.load_all(notes_path, store):
        d = note.start
        while d <= note.end:
            out["note_days"].append({"date": d, "text": note.text, "tags": note.tags})
            d += timedelta(days=1)


def normalize_accesslink(store: RawStore) -> Rows:
    out: Rows = {name: [] for name in SCHEMAS}
    starts = _norm_sleep(store, out)
    _norm_recharge(store, out, starts)
    steps: list[Callable[[RawStore, Rows], None]] = [
        _norm_activities, _norm_continuous_hr, _norm_exercises, _norm_cardio_load,
        _norm_sleepwise, _norm_biosensing, _norm_physical_info,
    ]
    for step in steps:
        step(store, out)
    return out


def normalize_ble(store: RawStore) -> Rows:
    out: Rows = {name: [] for name in SCHEMAS}
    ble.normalize(store, out)
    return out


# --- Two sources -------------------------------------------------------------------------------
# While Polar Flow is installed, Flow reads the band and then deletes the 24/7 files that it read.
# The band (BLE) and AccessLink then fill each other's gaps. They overlap only on some days.
# The rules:
# - One row per day (sleep, nightly_recharge, skin_temperature): field by field, AccessLink first.
#   The band fills the fields that AccessLink lacks. daily_activity: the later snapshot first.
# - Series of one day (sleep_hypnogram, activity_steps, activity_zones): one source per date.
#   The hypnogram comes from AccessLink if it has one. Steps and zones come from the source
#   with the later data.
# - Time series (continuous_hr, body_temperature): the union. AccessLink wins on the same time.
# - Exercises with the same start time: AccessLink first. The band adds samples that AccessLink
#   lacks. The sport and device name of a band-only exercise come from a pair with the same
#   sport id or model name.
# - A phone recording (phone_training, source "phone") is on the band side. ble.py already joined
#   it to an overlapping band training file; otherwise it is its own exercise with its own sport.
# - ppi_247 comes only from the band. build_database writes it from ble.ppi_rows, not from these rows.

DAY_TABLES = {"sleep": None, "nightly_recharge": None, "skin_temperature": None, "daily_activity": "end_time"}
DATE_SERIES = {"sleep_hypnogram": None, "activity_steps": "ts", "activity_zones": "ts_start"}
UNION_TABLES = ("continuous_hr", "body_temperature")


def _join(first: dict[str, Any], second: dict[str, Any]) -> dict[str, Any]:
    row = dict(second)
    row.update({k: v for k, v in first.items() if v is not None})
    row["source"] = f"{first.get('source')}+{second.get('source')}"
    return row


def _merge_days(al: list[dict[str, Any]], bl: list[dict[str, Any]], later: str | None) -> list[dict[str, Any]]:
    by_date = {r["date"]: r for r in bl}
    both = by_date.keys() & {r["date"] for r in al}
    rows = [r for r in bl if r["date"] not in both]
    for a in al:
        b = by_date.get(a["date"])
        if b is None:
            rows.append(a)
        elif later and (b.get(later) or datetime.min) > (a.get(later) or datetime.min):
            rows.append(_join(b, a))
        else:
            rows.append(_join(a, b))
    return rows


def _pick_dates(al: list[dict[str, Any]], bl: list[dict[str, Any]], ts: str | None) -> list[dict[str, Any]]:
    def last(rows: list[dict[str, Any]]) -> dict[date, Any]:
        out: dict[date, Any] = {}
        for r in rows:
            v = r[ts] if ts else 0
            out[r["date"]] = v if r["date"] not in out else max(out[r["date"]], v)
        return out

    al_last, bl_last = last(al), last(bl)
    use_ble = {d for d, t in bl_last.items() if d not in al_last or (ts and t > al_last[d])}
    return [r for r in al if r["date"] not in use_ble] + [r for r in bl if r["date"] in use_ble]


def _merge_exercises(al: Rows, bl: Rows, out: Rows) -> None:
    by_start = {r["start_time"]: r for r in al["exercises"] if r["start_time"] is not None}
    ids: dict[str, str] = {}
    sports: dict[int, tuple[Any, Any]] = {}
    devices: dict[str, str] = {}
    for b in bl["exercises"]:
        a = by_start.get(b["start_time"])
        if a is not None:
            ids[b["id"]] = a["id"]
            if b.get("sport_id") is not None and a.get("sport"):
                sports[b["sport_id"]] = (a["sport"], a.get("detailed_sport_info"))
            if b.get("device") and a.get("device"):
                devices[b["device"]] = a["device"]
    joined = {ids[b["id"]]: b for b in bl["exercises"] if b["id"] in ids}
    rows = [_join(a, joined[a["id"]]) | {"id": a["id"]} if a["id"] in joined else a for a in al["exercises"]]
    for b in bl["exercises"]:
        if b["id"] not in ids:
            sport, detail = sports.get(b.get("sport_id"), (b.get("sport"), b.get("detailed_sport_info")))
            rows.append({**b, "sport": sport, "detailed_sport_info": detail, "device": devices.get(b["device"], b["device"])})
    out["exercises"] = rows

    have = {(r["exercise_id"], r["sample_type"]) for r in al["exercise_samples"]}
    out["exercise_samples"] = al["exercise_samples"] + [
        {**r, "exercise_id": ids.get(r["exercise_id"], r["exercise_id"])} for r in bl["exercise_samples"]
        if (ids.get(r["exercise_id"], r["exercise_id"]), r["sample_type"]) not in have
    ]
    have_zones = {r["exercise_id"] for r in al["exercise_hr_zones"]}
    out["exercise_hr_zones"] = al["exercise_hr_zones"] + [
        {**r, "exercise_id": ids.get(r["exercise_id"], r["exercise_id"])} for r in bl["exercise_hr_zones"]
        if ids.get(r["exercise_id"], r["exercise_id"]) not in have_zones
    ]


def merge_sources(al: Rows, bl: Rows) -> Rows:
    out: Rows = {name: al[name] + bl[name] for name in SCHEMAS}
    for name, later in DAY_TABLES.items():
        out[name] = _merge_days(al[name], bl[name], later)
    for name, ts in DATE_SERIES.items():
        out[name] = _pick_dates(al[name], bl[name], ts)
    for name in UNION_TABLES:
        seen = {r["ts"] for r in al[name]}
        out[name] = al[name] + [r for r in bl[name] if r["ts"] not in seen]
    _merge_exercises(al, bl, out)
    return out


def normalize(store: RawStore) -> Rows:
    return merge_sources(normalize_accesslink(store), normalize_ble(store))


COMPARE_TABLES = {
    "sleep": "date", "nightly_recharge": "date", "skin_temperature": "date", "daily_activity": "date",
    "exercises": "start_time",
}


def compare_sources(store: RawStore) -> list[dict[str, Any]]:
    """Each field that both sources have, on the days (or exercises) that both sources have."""
    al, bl = normalize_accesslink(store), normalize_ble(store)
    out: list[dict[str, Any]] = []
    for table, key in COMPARE_TABLES.items():
        a_rows = {r[key]: r for r in al[table] if r.get(key) is not None}
        b_rows = {r[key]: r for r in bl[table] if r.get(key) is not None}
        for k in sorted(a_rows.keys() & b_rows.keys()):
            a, b = a_rows[k], b_rows[k]
            for name, _ in SCHEMAS[table]:
                if name in (key, "source", "id") or a.get(name) is None or b.get(name) is None:
                    continue
                va, vb = a[name], b[name]
                same = round(va, 1) == round(vb, 1) if isinstance(va, (int, float)) and isinstance(vb, (int, float)) else va == vb
                out.append({"table": table, "key": k, "field": name, "accesslink": va, "ble": vb, "same": same})
    return out


def build_database(store: RawStore, db_path: Path, notes_path: Path | None = None) -> dict[str, int]:
    rows = normalize(store)
    _norm_notes(notes_path, store, rows)
    db_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = db_path.with_name(db_path.name + ".tmp")
    for stale in (tmp, tmp.with_name(tmp.name + ".wal")):
        stale.unlink(missing_ok=True)

    con = duckdb.connect(str(tmp))
    try:
        for name, cols in SCHEMAS.items():
            schema = pa.schema(cols)
            table = pa.Table.from_pylist(rows[name], schema=schema)
            con.register("_src", table)
            con.execute(f'CREATE TABLE "{name}" AS SELECT * FROM _src')
            con.unregister("_src")
        counts = {name: len(r) for name, r in rows.items()}
        counts["ppi_247"] = _insert_ppi(con, store)
        con.execute(VIEWS_SQL)
        scores.create_table(con, body.load(store))
        con.execute(flags.views_sql())  # after the scores: the metrics are its columns
        con.execute("CREATE TABLE _meta AS SELECT now()::TIMESTAMP AS built_at")
        con.execute("CHECKPOINT")
    finally:
        con.close()

    Path(str(db_path) + ".wal").unlink(missing_ok=True)
    os.replace(tmp, db_path)
    return counts


def _insert_ppi(con: Any, store: RawStore) -> int:
    """Fill `ppi_247` one record (day) at a time: approximately 80 000 rows a day. As one list, the rows of a year
    would need more than 10 GB of memory."""
    schema = pa.schema(SCHEMAS["ppi_247"])
    n = 0
    for part in ble.ppi_rows(store):
        con.register("_ppi", pa.Table.from_pylist(part, schema=schema))
        con.execute("INSERT INTO ppi_247 SELECT * FROM _ppi")
        con.unregister("_ppi")
        n += len(part)
    return n
