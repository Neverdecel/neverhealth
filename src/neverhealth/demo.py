"""Synthetic data in AccessLink response format, for testing the pipeline and
notebooks before real data exists. Written to a separate data dir (data-demo).

The generator plants a few relationships (high cardio load -> lower HRV the
next night; late bedtime -> lower sleep score) so analyses have something to find.
"""

from __future__ import annotations

import math
import random
from datetime import date, datetime, time, timedelta

from .store import RawStore

SOURCE = "demo"


def _iso(ts: datetime) -> str:
    return ts.strftime("%Y-%m-%dT%H:%M:%S.000")


def _dur(seconds: float) -> str:
    h, rem = divmod(int(seconds), 3600)
    m, s = divmod(rem, 60)
    return f"PT{h}H{m}M{s}S"


def _hypnogram(start: datetime, end: datetime, rng: random.Random) -> tuple[dict[str, int], dict[str, int]]:
    """Stage change points ("HH:MM" -> stage) and seconds per stage."""
    stages: dict[str, int] = {}
    totals = {1: 0, 2: 0, 3: 0, 4: 0, 0: 0}
    t = start
    cycle_pos = 0
    while t < end:
        cycle_min = (t - start).total_seconds() / 60 % 90
        early = (t - start) < timedelta(hours=3.5)
        if cycle_min < 10:
            stage = 2
        elif cycle_min < 45:
            stage = 4 if early and rng.random() < 0.7 else 3
        elif cycle_min < 70:
            stage = 3
        else:
            stage = 1
        if rng.random() < 0.04:
            stage = 0
        seg = timedelta(minutes=rng.randint(4, 14))
        seg_end = min(t + seg, end)
        key = t.strftime("%H:%M")
        stages[key] = stage
        totals[stage] += int((seg_end - t).total_seconds())
        t = seg_end
        cycle_pos += 1
    return stages, totals


def generate(store: RawStore, days: int = 90, end: date | None = None, seed: int = 7) -> None:
    rng = random.Random(seed)
    end = end or date.today()
    start = end - timedelta(days=days - 1)
    strain = 300.0
    tolerance = 300.0
    prev_load = 0.0
    # Planted episodes for `review`: a 3-day cold and two nights after drinking.
    sick = {end - timedelta(days=k) for k in (19, 18, 17)}
    drinks = {end - timedelta(days=k) for k in (9, 37)}
    store.put("physical_info", end.isoformat(), {
        "weight": 78.0, "height": 182.0, "maximum_heart_rate": 188, "resting_heart_rate": 54,
        "aerobic_threshold": 132, "anaerobic_threshold": 160, "vo2_max": 47, "gender": "MALE",
        "birthday": "1990-05-01", "training_background": "REGULAR", "typical_day": "MOSTLY_SITTING",
        "modified": _iso(datetime.combine(end, time(8))), "weight_source": "SOURCE_USER",
    }, source=SOURCE)

    d = start
    while d <= end:
        weekend = d.isoweekday() >= 6
        # ---- night ending on d ----
        bed = datetime.combine(d - timedelta(days=1), time(23, 10)) + timedelta(
            minutes=rng.gauss(55 if weekend else 0, 30))
        wake = bed + timedelta(hours=rng.gauss(7.4 if weekend else 7.0, 0.5))
        hyp, totals = _hypnogram(bed, wake, rng)
        late_min = max(0.0, (bed - datetime.combine(d - timedelta(days=1), time(23, 30))).total_seconds() / 60)
        hit = 1.0 if d in sick else 0.7 if d in drinks else 0.0
        score = max(30, min(98, round(rng.gauss(80 - 0.15 * late_min, 6) - 18 * hit)))
        night_hr = {}
        t = bed
        while t < wake:
            frac = (t - bed) / (wake - bed)
            night_hr[t.strftime("%H:%M")] = round(52 + 7 * hit + 6 * math.cos(math.pi * frac) + rng.gauss(0, 1.5))
            t += timedelta(minutes=5)
        store.put("sleep", d.isoformat(), {
            "polar_user": "https://www.polaraccesslink.com/v3/users/1", "date": d.isoformat(),
            "sleep_start_time": bed.strftime("%Y-%m-%dT%H:%M:%S+01:00"),
            "sleep_end_time": wake.strftime("%Y-%m-%dT%H:%M:%S+01:00"), "device_id": "DEMO0001",
            "continuity": round(rng.uniform(2.5, 4.5), 1), "continuity_class": rng.randint(2, 5),
            "light_sleep": totals[2] + totals[3], "deep_sleep": totals[4], "rem_sleep": totals[1],
            "unrecognized_sleep_stage": 0, "sleep_score": score, "total_interruption_duration": totals[0],
            "sleep_charge": rng.randint(2, 4), "sleep_goal": 28800, "sleep_rating": rng.randint(2, 5),
            "short_interruption_duration": totals[0] // 2, "long_interruption_duration": totals[0] // 2,
            "sleep_cycles": max(3, round((wake - bed).total_seconds() / 5400)),
            "group_duration_score": float(score), "group_solidity_score": float(score - 3),
            "group_regeneration_score": float(score + 2), "hypnogram": hyp, "heart_rate_samples": night_hr,
        }, source=SOURCE)

        hrv = max(15.0, rng.gauss(48 - 0.08 * prev_load, 5) - 18 * hit)
        hrv_samples, breathing = {}, {}
        t = bed + timedelta(minutes=30)
        while t < bed + timedelta(hours=4, minutes=30):
            hrv_samples[t.strftime("%H:%M")] = round(hrv + rng.gauss(0, 4))
            breathing[t.strftime("%H:%M")] = round(rng.gauss(14.2, 0.4), 1)
            t += timedelta(minutes=5)
        ans = max(-10.0, min(10.0, (hrv - 45) / 2 + rng.gauss(0, 1)))
        store.put("nightly_recharge", d.isoformat(), {
            "polar_user": "https://www.polaraccesslink.com/v3/users/1", "date": d.isoformat(),
            "heart_rate_avg": round(53 + 6 * hit - (hrv - 45) / 6), "beat_to_beat_avg": round(60000 / (53 + 6 * hit - (hrv - 45) / 6)),
            "heart_rate_variability_avg": round(hrv), "breathing_rate_avg": round(rng.gauss(14.2, 0.3) + (1.5 if d in sick else 0), 1),
            "nightly_recharge_status": max(1, min(6, round(3.5 + ans / 3))), "ans_charge": round(ans, 1),
            "ans_charge_status": max(1, min(5, round(3 + ans / 4))),
            "hrv_samples": hrv_samples, "breathing_samples": breathing,
        }, source=SOURCE)

        # ---- exercise on d ----
        load = 0.0
        if rng.random() < (0.35 if not weekend else 0.6):
            ex_start = datetime.combine(d, time(18, 0) if not weekend else time(10, 0)) + timedelta(
                minutes=rng.randint(-30, 30))
            minutes = rng.randint(30, 80)
            intensity = rng.uniform(0.6, 1.0)
            hr_series = [round(95 + 60 * intensity * min(1, i / 300) + rng.gauss(0, 3)) for i in range(minutes * 60)]
            load = round(minutes * intensity * 2.2, 1)
            ex_id = f"demo{d.strftime('%Y%m%d')}"
            store.put("exercises", ex_id, {
                "id": ex_id, "upload_time": _iso(ex_start + timedelta(minutes=minutes + 5)),
                "device": "Polar Loop", "start_time": _iso(ex_start), "start_time_utc_offset": 60,
                "duration": _dur(minutes * 60), "calories": round(minutes * 9 * intensity),
                "distance": round(minutes * 160 * intensity, 1),
                "heart_rate": {"average": round(sum(hr_series) / len(hr_series)), "maximum": max(hr_series)},
                "training_load": load, "sport": rng.choice(["RUNNING", "CYCLING", "STRENGTH_TRAINING"]),
                "has_route": False,
                "heart_rate_zones": [
                    {"index": i, "lower_limit": 94 + 19 * i, "upper_limit": 113 + 19 * i,
                     "in_zone": _dur(sum(1 for h in hr_series if 94 + 19 * i <= h < 113 + 19 * i))}
                    for i in range(5)
                ],
                "samples": [{"recording_rate": 1, "sample_type": 0, "data": ",".join(map(str, hr_series))}],
            }, source=SOURCE)

        # ---- daily activity + continuous HR on d ----
        steps_target = rng.randint(4000, 14000) + (3000 if load else 0)
        weights = [0.0] * 1440
        for minute in range(7 * 60, 23 * 60):
            weights[minute] = rng.random() ** 3
        total_w = sum(weights)
        per_min = [round(steps_target * w / total_w) for w in weights]
        samples, prev = [], None
        for minute, value in enumerate(per_min):
            if value != prev or minute == 1439:
                samples.append({"steps": value, "timestamp": _iso(datetime.combine(d, time()) + timedelta(minutes=minute))})
            prev = value
        zones, prev_zone = [], None
        for minute in range(0, 1440, 15):
            v = sum(per_min[minute:minute + 15])
            zone = ("SLEEP" if minute < 7 * 60 else "SEDENTARY" if v < 50 else "LIGHT" if v < 600
                    else "MODERATE" if v < 1200 else "VIGOROUS")
            if zone != prev_zone:
                zones.append({"zone": zone, "timestamp": _iso(datetime.combine(d, time()) + timedelta(minutes=minute))})
            prev_zone = zone
        total_steps = sum(per_min)
        store.put("activities", d.isoformat(), {
            "start_time": _iso(datetime.combine(d, time())), "end_time": _iso(datetime.combine(d, time(23, 59, 59))),
            "active_duration": _dur(total_steps / 100 * 60), "inactive_duration": _dur(36000),
            "daily_activity": round(min(200.0, total_steps / 100), 1), "calories": 2200 + total_steps // 25,
            "active_calories": total_steps // 25, "steps": total_steps, "inactivity_alert_count": rng.randint(0, 3),
            "distance_from_steps": round(total_steps * 0.75, 1),
            "samples": {
                "date": d.isoformat(),
                "steps": {"interval_ms": 60000, "total_steps": total_steps, "samples": samples},
                "activity_zones": {"samples": zones},
                "inactivity_stamps": {"samples": [{"stamp": _iso(datetime.combine(d, time(15, 12)))}]},
            },
        }, source=SOURCE)

        # MET each 30 s, as the band writes it (ble_activity_samples): 0.9 asleep, else from the steps. Load
        # (method version 4) uses the MET of the band.
        met = []
        for minute, value in enumerate(per_min):
            m = 0.9 if minute < 7 * 60 else round(1.3 + value / 45, 2)
            met += [m, m]
        store.put("ble_activity_samples", d.isoformat(), [{"polarActivitySamplesDataList": [{
            "startTime": f"{d.isoformat()}T00:00", "metRecordingInterval": 30, "stepRecordingInterval": 60,
            "metSamples": met, "stepSamples": [],
        }]}], source=SOURCE)

        chr_samples = []
        t = datetime.combine(d, time(0, 2, 8))
        while t.date() == d:
            minute = t.hour * 60 + t.minute
            active = sum(per_min[max(0, minute - 5):minute + 1])
            chr_samples.append({"heart_rate": round(58 + active / 25 + rng.gauss(0, 3)), "sample_time": t.strftime("%H:%M:%S")})
            t += timedelta(minutes=5)
        store.put("continuous_hr", d.isoformat(), {
            "polar_user": "https://www.polaraccesslink.com/v3/users/1", "date": d.isoformat(),
            "heart_rate_samples": chr_samples,
        }, source=SOURCE)

        # ---- cardio load, skin temperature ----
        strain += (load - strain) / 7
        tolerance += (load - tolerance) / 28
        ratio = strain / tolerance if tolerance else 0
        status = "DETRAINING" if ratio < 0.8 else "MAINTAINING" if ratio < 1.0 else "PRODUCTIVE" if ratio < 1.5 else "OVERREACHING"
        store.put("cardio_load", d.isoformat(), {
            "date": d.isoformat(), "cardio_load_status": status, "cardio_load": load, "strain": round(strain, 1),
            "tolerance": round(tolerance, 1), "cardio_load_ratio": round(ratio, 2),
            "cardio_load_level": {"very_low": 30, "low": 60, "medium": 90, "high": 120, "very_high": 150},
        }, source=SOURCE)
        store.put("skin_temperature", d.isoformat(), {
            "sleep_time_skin_temperature_celsius": round(rng.gauss(34.1, 0.2), 2),
            "deviation_from_baseline_celsius": round(rng.gauss(0, 0.2), 2), "sleep_date": d.isoformat(),
        }, source=SOURCE)

        prev_load = load
        d += timedelta(days=1)
