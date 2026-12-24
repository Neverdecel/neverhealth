"""Write the shared score test cases (JSON) for the Python tests and the Android unit tests.

Run: uv run python tests/fixtures/scores/make_cases.py

All data is synthetic. This script does NOT import neverhealth.scores: it calculates each expected value
in closed form from docs/scores.md. The history of each input has 14 nights at one value and 14 nights
at another value. Then the median is the mean of the two values, and the MAD is half their difference.
"""

from __future__ import annotations

import json
import math
from datetime import date, datetime, timedelta
from pathlib import Path

HERE = Path(__file__).parent
DAY = date(2026, 11, 29)


def iso(dt: datetime) -> str:
    return dt.strftime("%Y-%m-%dT%H:%M:%S")


def r_half_up(x: float) -> int:
    return math.floor(x + 0.5)


def two_value(lo: float, hi: float, floor: float) -> tuple[float, float]:
    """Median and spread of 14 nights at lo and 14 nights at hi."""
    return (lo + hi) / 2, max(1.4826 * (hi - lo) / 2, floor)


def z(v: float, med: float, spread: float) -> float:
    return max(-3.0, min(3.0, (v - med) / spread))


def night(d: date, hrv, hr, br, skin, start: datetime | None, end: datetime | None, asleep, deep, rem, awake,
          settle_min: float | None = None) -> dict:
    return {
        "date": d.isoformat(), "hrv_rmssd_ms": hrv, "hr_avg": hr, "breathing_rate": br, "skin_temp_c": skin,
        "sleep_start": iso(start) if start else None, "sleep_end": iso(end) if end else None,
        "asleep_s": asleep, "deep_s": deep, "rem_s": rem, "awake_s": awake, "settle_min": settle_min,
    }


def history(n: int) -> list[dict]:
    """n nights before DAY. Even and odd nights alternate between the two values of each input."""
    out = []
    for i in range(1, n + 1):
        d = DAY - timedelta(days=i)
        hi = i % 2 == 0
        prev = d - timedelta(days=1)
        if hi:
            start, end = datetime.combine(prev, datetime.min.time()) + timedelta(hours=23, minutes=20), \
                datetime.combine(d, datetime.min.time()) + timedelta(hours=7)
        else:
            start, end = datetime.combine(prev, datetime.min.time()) + timedelta(hours=23), \
                datetime.combine(d, datetime.min.time()) + timedelta(hours=6, minutes=40)
        out.append(night(d, 55.0 if hi else 45.0, 56.0 if hi else 52.0, 14.0 if hi else 13.6,
                         34.0 if hi else 33.8, start, end, 27600.0 if hi else 25200.0, 4500.0, 6300.0, 1500.0))
    return sorted(out, key=lambda x: x["date"])


def at(h: int, m: int, s: int = 0, d: date = DAY) -> datetime:
    return datetime.combine(d, datetime.min.time()) + timedelta(hours=h, minutes=m, seconds=s)


def per_min(hr: float, rest: float, mx: float, female: bool) -> float:
    a, b = (0.86, 1.67) if female else (0.64, 1.92)
    hrr = (hr - rest) / (mx - rest)
    return hrr * a * math.exp(b * hrr)


# The night of DAY in the typical case.
TONIGHT = dict(hrv=60.0, hr=52.0, br=14.6, skin=34.0, start=at(22, 35, d=DAY - timedelta(days=1)), end=at(6, 40),
               asleep=27720.0, deep=4320.0, rem=7080.0, awake=1380.0)


def readiness_r(hrv: float, hr: float, br: float, skin: float | None) -> float:
    m_hrv, s_hrv = two_value(math.log(45), math.log(55), 0.05)
    m_hr, s_hr = two_value(52, 56, 1.5)
    m_br, s_br = two_value(13.6, 14.0, 0.4)
    m_sk, s_sk = two_value(33.8, 34.0, 0.15)
    parts = [(0.50, z(math.log(hrv), m_hrv, s_hrv)), (0.25, -z(hr, m_hr, s_hr)),
             (0.10, -max(0.0, z(br, m_br, s_br) - 1))]
    if skin is not None:
        parts.append((0.15, -max(0.0, z(skin, m_sk, s_sk) - 1)))
    return sum(w * p for w, p in parts) / sum(w for w, _ in parts)


# Early Readiness (method version 3): HRV and RHR only. Method version 5: the spread is the published variation
# × the normal value (at least the floor), not the own spread.
CV_HRV, CV_RHR = 0.054, 0.076


def early_r(hrv: float, hr: float, hrv_lo: float = 45, hrv_hi: float = 55, hr_lo: float = 52, hr_hi: float = 56) -> float:
    """An even history with half of the nights at each value: the median is the mean of the two values."""
    m_hrv = (math.log(hrv_lo) + math.log(hrv_hi)) / 2
    s_hrv = max(0.05, CV_HRV * m_hrv)
    m_hr = (hr_lo + hr_hi) / 2
    s_hr = max(1.5, CV_RHR * m_hr)
    return (0.50 * z(math.log(hrv), m_hrv, s_hrv) + 0.25 * -z(hr, m_hr, s_hr)) / 0.75


def typical_sleep() -> tuple[int, dict]:
    need = max(7 * 3600, (25200 + 27600) / 2)
    a = TONIGHT["asleep"]
    d = 100 * max(0, min(1, (a / need - 0.5) / 0.5))
    c = 100 * max(0, min(1, 1 - (TONIGHT["awake"] / 60 - 10) / 80))
    s = 100 * max(0, min(1, (TONIGHT["deep"] + TONIGHT["rem"]) / a / 0.4))
    # Midpoints of the history: 02:50 and 03:10 -> median 03:00 = 900 min after noon. Tonight: 02:37:30.
    g = 100 * max(0, min(1, 1 - abs(877.5 - 900) / 120))
    score = 0.45 * d + 0.20 * c + 0.20 * s + 0.15 * g
    return r_half_up(score), {"need_s": need, "duration": d, "continuity": c, "restoration": s, "regularity": g}


def typical_load() -> tuple[list, list, float]:
    """24/7 every 5 min at 75 bpm. A walk 17:00-17:30 at 105 bpm. A run 07:30-08:05, 1-min samples at
    147 bpm. The 24/7 samples inside the run read 165 bpm: the training samples must replace them."""
    hr247 = []
    for k in range(288):
        t = at(0, 0) + timedelta(minutes=5 * k)
        hr = 165.0 if at(7, 30) <= t < at(8, 5) else 105.0 if at(17, 0) <= t < at(17, 30) else 75.0
        hr247.append([iso(t), hr])
    run = [[iso(at(7, 30) + timedelta(minutes=k)), 147.0] for k in range(35)]
    trainings = [{"start": iso(at(7, 30)), "end": iso(at(8, 5)), "samples": run}]
    t = 35 * per_min(147, 60, 190, False) + 30 * per_min(105, 60, 190, False)
    return hr247, trainings, t


def write(name: str, case: dict) -> None:
    (HERE / f"{name}.json").write_text(json.dumps(case, indent=1) + "\n")


def main() -> None:
    phys = {"rest": 60.0, "max": 190.0, "female": False}
    tn = TONIGHT
    tonight = night(DAY, tn["hrv"], tn["hr"], tn["br"], tn["skin"], tn["start"], tn["end"],
                    tn["asleep"], tn["deep"], tn["rem"], tn["awake"])
    hr247, trainings, t = typical_load()
    sleep_score, sleep_parts = typical_sleep()
    r = readiness_r(tn["hrv"], tn["hr"], tn["br"], tn["skin"])
    write("typical", {
        "about": "28 nights of history. HRV above normal, RHR below, breathing 2 spreads up, skin in the dead zone. "
                 "A run replaces the 24/7 samples, plus a walk.",
        "date": DAY.isoformat(), "nights": history(28) + [tonight], "physical": phys,
        "hr247": hr247, "trainings": trainings,
        "expect": {"readiness": r_half_up(50 + 20 * r), "readiness_nights": 28, "readiness_r": r, "readiness_early": False,
                   "sleep": sleep_score, "sleep_parts": sleep_parts, "trimp": t},
    })

    no_skin = dict(tonight, skin_temp_c=None)
    r = readiness_r(tn["hrv"], tn["hr"], tn["br"], None)
    write("missing_skin", {
        "about": "Skin temperature is missing tonight: the weights of the other inputs are divided by 0.85.",
        "date": DAY.isoformat(), "nights": history(28) + [no_skin],
        "expect": {"readiness": r_half_up(50 + 20 * r), "readiness_r": r},
    })

    ill = night(DAY, 40.0, 60.0, 15.4, 34.4, tn["start"], tn["end"], tn["asleep"], tn["deep"], tn["rem"], tn["awake"])
    r = readiness_r(40.0, 60.0, 15.4, 34.4)
    write("illness", {
        "about": "HRV down, RHR up, skin and breathing far up (z limited to 3).",
        "date": DAY.isoformat(), "nights": history(28) + [ill],
        "expect": {"readiness": r_half_up(50 + 20 * r), "readiness_r": r},
    })

    short = night(DAY, 50.0, 54.0, 13.8, 33.9, at(0, 30), at(7, 30), 22680.0, 2268.0, 4536.0, 3000.0)
    d = 100 * (22680 / 25200 - 0.5) / 0.5
    c = 100 * (1 - (50 - 10) / 80)
    s = 100 * ((2268 + 4536) / 22680 / 0.4)
    write("building", {
        "about": "Only 2 nights of history: Readiness is building (3 needed), the need is 7 h, Regularity is left out.",
        "date": DAY.isoformat(), "nights": history(2) + [short],
        "expect": {"readiness": None, "readiness_nights": 2, "readiness_early": False,
                   "sleep": r_half_up((0.45 * d + 0.20 * c + 0.20 * s) / 0.85),
                   "sleep_parts": {"need_s": 25200.0, "duration": d, "continuity": c, "restoration": s,
                                   "regularity": None}},
    })

    r = early_r(tn["hrv"], tn["hr"])
    write("early", {
        "about": "10 nights of history: an early Readiness from HRV and RHR only. The spread is the published "
                 "variation. Skin and breathing do not count.",
        "date": DAY.isoformat(), "nights": history(10) + [tonight],
        "expect": {"readiness": r_half_up(50 + 20 * r), "readiness_r": r, "readiness_nights": 10,
                   "readiness_early": True},
    })

    # Method version 5: 4 earlier nights with a wide own spread (HRV 30 and 70 ms, RHR 50 and 70 bpm). The own
    # spread is not used, thus a night of HRV 40 and RHR 66 is clearly below normal.
    wide = []
    for i, h in enumerate(history(4)):
        lo = i % 2 == 0
        wide.append(dict(h, hrv_rmssd_ms=30.0 if lo else 70.0, hr_avg=70.0 if lo else 50.0))
    bad = night(DAY, 40.0, 66.0, 14.0, 34.0, tn["start"], tn["end"], tn["asleep"], tn["deep"], tn["rem"], tn["awake"])
    r = early_r(40.0, 66.0, 30, 70, 50, 70)
    write("early_wide", {
        "about": "4 nights of history with a wide own spread. Method version 5 uses only the published "
                 "variation, thus one unusual night cannot widen the normal.",
        "date": DAY.isoformat(), "nights": wide + [bad],
        "expect": {"readiness": r_half_up(50 + 20 * r), "readiness_r": r, "readiness_nights": 4,
                   "readiness_early": True},
    })

    # Method version 5: the Settle part. T = 150 min gives 100 × (1 − 120 / 240) = 50, weight 0.20.
    settled = night(DAY, tn["hrv"], tn["hr"], tn["br"], tn["skin"], tn["start"], tn["end"],
                    tn["asleep"], tn["deep"], tn["rem"], tn["awake"], settle_min=150.0)
    base_score, base_parts = typical_sleep()
    e_part = 100 * (1 - (150 - 30) / 240)
    raw = sum(w * base_parts[k] for k, w in (("duration", 0.45), ("continuity", 0.20), ("restoration", 0.20),
                                              ("regularity", 0.15)))
    write("settle", {
        "about": "The typical night with a settle time of 150 min: Settle 50 with weight 0.20. Without a "
                 "settle time (typical.json), Sleep has four parts.",
        "date": DAY.isoformat(), "nights": history(28) + [settled],
        "expect": {"sleep": r_half_up((raw + 0.20 * e_part) / 1.20),
                   "sleep_parts": dict(base_parts, settle=e_part)},
    })

    female = [[iso(at(10, 0) + timedelta(minutes=k)), 125.0] for k in range(60)] + [[iso(at(11, 0)), 75.0]]
    t = 60 * per_min(125, 60, 190, True)
    write("load_female", {
        "about": "Female coefficients: 60 min at HRr 0.5. The last sample (below the threshold) ends the hour.",
        "date": DAY.isoformat(), "physical": {"rest": 60.0, "max": 190.0, "female": True},
        "hr247": female, "trainings": [], "expect": {"trimp": t},
    })

    gap = [[iso(at(10, 0)), 155.0], [iso(at(10, 30)), 155.0], [iso(at(10, 31)), 65.0]]
    t = 11 * per_min(155, 60, 190, False)
    write("load_gap", {
        "about": "A 30-min gap counts as 10 min. The last sample of the day counts 0 min.",
        "date": DAY.isoformat(), "physical": phys, "hr247": gap, "trainings": [],
        "expect": {"trimp": t},
    })

    hard = [[iso(at(8, 0) + timedelta(minutes=10 * k)), 190.0] for k in range(61)]
    t = 600 * per_min(190, 60, 190, False)
    write("load_cap", {
        "about": "10 h at max heart rate: the TRIMP of 600 one-minute samples.",
        "date": DAY.isoformat(), "physical": phys, "hr247": hard, "trainings": [],
        "expect": {"trimp": t},
    })

    energy_cases()
    wake_cases()
    stress_cases()


# --- Energy (docs/scores.md, "Energy") -------------------------------------------------------------
# The expected values come from the equations of the doc, with a separate minute loop. With one night in the
# run, the reservoir after n awake minutes is 2880 − 0.5 n, without inertia: closed form.

RC = 2880.0


def clock(t: datetime) -> float:
    h = t.hour + t.minute / 60
    return math.cos(2 * math.pi * (h - 18) / 24) + 0.5 * math.cos(4 * math.pi * (h - 21) / 24)


def mawt(x: float) -> float:
    return 26.12 * math.exp(-4.81 * x)


def safte(start: datetime, end: datetime, asleep: list[tuple[datetime, datetime]], q: float = 1.0,
          settle: datetime | None = None) -> dict[datetime, tuple]:
    """For each minute from start to end: (R%, C, I, awake). A minute is asleep when its start is in an
    asleep interval. [q]: the fill factor of the asleep minutes. The inertia uses SI without q. [settle]: before
    it, an asleep minute fills at 0.5 × q (method version 5). A wake period of 60 s or less does not start the
    delay again (method version 7)."""
    out = {}
    r, bout, si_end, since = RC, 0, 0.0, None
    m = start
    while m <= end:
        c = clock(m)
        sleeping = any(a <= m < b for a, b in asleep)
        i_val = 0.0
        if sleeping:
            bout += 1
            si = min(max(-0.55 * c + 0.0026564 * (RC - r), 0.0), 4.4)
            if bout > 5:
                r = min(RC, r + (q * 0.5 if settle is not None and m < settle else q) * si)
            si_end, since = si, 0
        else:
            before = max((b for _, b in asleep if b <= m), default=None)
            after = min((a for a, _ in asleep if a > m), default=None)
            if before is None or after is None or (after - before).total_seconds() > 60:
                bout = 0
            r = max(0.0, r - 0.5)
            if since is not None:
                if since <= 120 and si_end > 0:
                    i_val = -5 * math.exp(-0.04 * since / si_end)
                since += 1
        out[m] = (100 * r / RC, c * (7 + 5 * (RC - r) / RC), i_val, not sleeping)
        m += timedelta(minutes=1)
    return out


def battery(v: float) -> float:
    """The battery (method version 4): (R% − D × L − 70) / 30 × 100, limited to 0 to 100."""
    return min(max((v - 70) / 30 * 100, 0.0), 100.0)


def energy_of(parts: tuple, load: float) -> float:
    """Energy from the SAFTE parts of a minute: only the reservoir and the physical load D × L, D = 10."""
    return battery(parts[0] - 10 * load)


def mets(start: datetime, end: datetime, met) -> list[list]:
    """MET samples each 30 s from start to end (excluded). [met]: a function of the time."""
    out, t = [], start
    while t < end:
        out.append([iso(t), float(met(t))])
        t += timedelta(seconds=30)
    return out


def efforts(met: list[list], samples: list[list], d: date, rest, limit, hr_max: float, vo2) -> list[tuple]:
    """(ts, dt_s, met, e) for each MET sample of date d (docs/scores.md, "Load"), with a plain loop."""
    ms = sorted((datetime.fromisoformat(t), float(v)) for t, v in met if datetime.fromisoformat(t).date() == d)
    hs = sorted((datetime.fromisoformat(t), float(v)) for t, v in samples if datetime.fromisoformat(t).date() == d)
    out = []
    for i, (ts, m) in enumerate(ms):
        dt = min((ms[i + 1][0] - ts).total_seconds(), 60.0) if i + 1 < len(ms) else 0.0
        e = m
        if rest is not None and limit is not None and vo2 is not None:
            before = [(t, h) for t, h in hs if t <= ts]
            if before and (ts - before[-1][0]).total_seconds() <= 600 and before[-1][1] > limit:
                x = min(max((before[-1][1] - rest) / (hr_max - rest), 0.0), 1.0)
                e = max(m, 1 + x * (vo2 / 3.5 - 1))
        out.append((ts, dt, m, e))
    return out


def day_load(eff: list[tuple]) -> dict:
    a = sum(max(0.0, e - 1) * dt for _, dt, _, e in eff) / 3600
    h = sum((max(0.0, e - 1) - max(0.0, m - 1)) * dt for _, dt, m, e in eff) / 3600
    return {"load": max(0, min(100, r_half_up(100 * a / 33.6))), "active_met_h": a, "hr_met_h": h}


def load_at(eff: list[tuple], frm: datetime, vo2: float):
    """L at a time t: the samples from [frm] with x >= 0.24, the last one only up to t."""
    def at_t(t: datetime) -> float:
        total = 0.0
        for ts, dt, _, e in eff:
            if ts < frm or ts >= t:
                continue
            x = min(max((e - 1) / (vo2 / 3.5 - 1), 0.0), 1.0)
            if x >= 0.24:
                total += min(dt, (t - ts).total_seconds()) / 3600 / mawt(x)
        return total
    return at_t


def every(start: datetime, end: datetime, minutes: int, hr) -> list[list]:
    """Samples from start to end (included) each [minutes]. [hr]: a number, or a function of the index."""
    out, k, t = [], 0, start
    while t <= end:
        out.append([iso(t), float(hr(k) if callable(hr) else hr)])
        t += timedelta(minutes=minutes)
        k += 1
    return out


def night_json(d: date, start: datetime, end: datetime, asleep: list[tuple[datetime, datetime]]) -> dict:
    return {"date": d.isoformat(), "start": iso(start), "end": iso(end), "asleep": [[iso(a), iso(b)] for a, b in asleep]}


def write_energy(name: str, case: dict) -> None:
    (HERE / "energy").mkdir(exist_ok=True)
    (HERE / "energy" / f"{name}.json").write_text(json.dumps(case, indent=1) + "\n")


VO2 = 42.0  # 12 MET: MET_hr = 1 + 11 x, and x = (e − 1) / 11


def energy_cases() -> None:
    prev = DAY - timedelta(days=1)
    # The day before: 144 SEDENTARY samples at 58 and 62 (median 60). Four extra samples at 90 in one 5-minute
    # slot count for the spread of the raised heart rate, not for the median. Samples at 50 from 23:00 are in
    # the night of DAY, thus not at rest.
    before = every(at(8, 0, d=prev), at(19, 55, d=prev), 5, lambda k: 58 if k % 2 == 0 else 62)
    before += [[iso(at(10, k, d=prev)), 90.0] for k in range(1, 5)]
    before += every(at(23, 0, d=prev), at(23, 55, d=prev), 5, 50)
    # DAY: 5-minute samples at 60. A training from 12:00 to 13:00 at 120 bpm each minute. A raised heart rate
    # of 80 from 15:00 to 15:25 (6 samples of 5 minutes).
    day = every(at(7, 0), at(11, 55), 5, 60) + every(at(12, 0), at(12, 59), 1, 120) + every(at(13, 0), at(14, 55), 5, 60) \
        + every(at(15, 0), at(15, 25), 5, 80) + every(at(15, 30), at(20, 0), 5, 60)
    activity = [[iso(at(8, 0, d=prev)), iso(at(0, 0)), "SEDENTARY"], [iso(at(7, 0)), iso(at(20, 0)), "SEDENTARY"]]
    training = [[iso(at(12, 0)), iso(at(13, 0))]]
    wake = at(7, 0)
    n1 = night_json(DAY, at(23, 0, d=prev), wake, [(at(23, 0, d=prev), wake)])

    # MET each 30 s from 07:00 to 20:00: 1.2 when sitting, housework at 4.0 from 09:00 to 09:30 (x = 3/11 >= 0.24),
    # 3.0 during the training (a bike: little wrist movement, the heart rate gives more). A second sample at 10:00
    # with 2.0: sorted after the 1.2, thus the 1.2 has Δt = 0 and the 2.0 counts.
    def met1(t: datetime) -> float:
        return 4.0 if at(9, 0) <= t < at(9, 30) else 3.0 if at(12, 0) <= t < at(13, 0) else 1.2
    met_day = mets(wake, at(20, 0) + timedelta(seconds=1), met1) + [[iso(at(10, 0)), 2.0]]

    # One night: rest_day_hr 60 (thin median). The raised limit uses all samples: 72 × 58, 72 × 62, 4 × 90 ->
    # median 62, MAD 4 -> 62 + 2 × 1.4826 × 4.
    limit1 = 62.0 + 2 * 1.4826 * 4
    eff1 = efforts(met_day, before + day, DAY, 60.0, limit1, 180.0, VO2)
    l1 = load_at(eff1, wake, VO2)

    def closed(t: datetime) -> float:
        n = (t - wake).total_seconds() / 60 + 1
        return battery(100 * (RC - 0.5 * n) / RC - 10 * l1(t))

    minutes = [wake + timedelta(minutes=k) for k in range(13 * 60 + 1)]
    write_energy("one_night", {
        "about": "One night: the reservoir is full at the wake-up. Housework at 4 MET adds to L. The training "
                 "moves the wrist little (3 MET): the heart rate (x = 0.5) gives the effort. The raised heart rate "
                 "of 80 counts in Load, but x = 1/6 is below 0.24, thus not in L. The training samples are "
                 "SEDENTARY, but a training is not rest. The samples at 50 are in the night.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [n1], "activity": activity,
        "samples": before + day, "trainings": training, "met": met_day,
        "expect": {
            "energy": r_half_up(closed(wake)), "energy_low": r_half_up(min(map(closed, minutes))),
            "physical_load": l1(at(20, 0)), "raised_hr_min": 30.0, "rest_day_hr": 60.0, "hr_raised_limit": limit1,
            **day_load(eff1),
            "at": {iso(t): closed(t) for t in (at(7, 0), at(9, 0), at(9, 15), at(12, 30), at(13, 0), at(20, 0))},
        },
    })

    # No night on DAY: the samples at 50 now count. Thin median: 12 × 50, 72 × 58, 72 × 62 -> 58. All samples
    # (with the 4 × 90): median 58, MAD 4 -> the limit is 58 + 2 × 1.4826 × 4. L starts at 00:00.
    limit0 = 58.0 + 2 * 1.4826 * 4
    eff0 = efforts(met_day, before + day, DAY, 58.0, limit0, 180.0, VO2)
    write_energy("no_night", {
        "about": "No night on the date: no Energy. The load starts at 00:00. The samples at 50 count as rest "
                 "and move the median to 58.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [], "activity": activity,
        "samples": before + day, "trainings": training, "met": met_day,
        "expect": {"energy": None, "energy_low": None, "physical_load": load_at(eff0, at(0, 0), VO2)(at(20, 0)),
                   "raised_hr_min": 30.0, "rest_day_hr": 58.0, "hr_raised_limit": limit0, **day_load(eff0), "at": {}},
    })

    # Two nights. The second night has a wake stage from 02:00:30 to 02:10:30: the minutes 02:01 to 02:10 are
    # awake. All samples are at 60 and all MET at 1.0, thus L = 0 and A = 0.
    wake2 = at(6, 0)
    n_prev = night_json(prev, at(23, 0, d=prev - timedelta(days=1)), at(7, 0, d=prev),
                        [(at(23, 0, d=prev - timedelta(days=1)), at(7, 0, d=prev))])
    asleep2 = [(at(23, 30, d=prev), at(2, 0, 30)), (at(2, 10, 30), wake2)]
    n2 = night_json(DAY, at(23, 30, d=prev), wake2, asleep2)
    end2 = at(18, 0)
    met2 = mets(wake2, end2 + timedelta(seconds=1), lambda t: 1.0)
    sim = safte(at(7, 0, d=prev), end2, asleep2)
    awake2 = [energy_of(v, 0.0) for t, v in sim.items() if t.date() == DAY and t >= wake2 and v[3]]
    write_energy("two_nights", {
        "about": "Two nights in the run: the reservoir starts full at the first wake-up, empties during the day "
                 "and fills in the second night. A wake stage in the night stops the recovery for 5 minutes. "
                 "The body clock and the inertia are not in Energy. MET 1.0 adds nothing.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [n_prev, n2],
        "activity": [[iso(wake2), iso(end2 + timedelta(minutes=5)), "SEDENTARY"]],
        "samples": every(wake2, end2, 5, 60), "trainings": [], "met": met2,
        "expect": {
            "energy": r_half_up(energy_of(sim[wake2], 0.0)), "energy_low": r_half_up(min(awake2)),
            "physical_load": 0.0, "raised_hr_min": 0.0, "rest_day_hr": 60.0, "hr_raised_limit": 66.0,
            "load": 0, "active_met_h": 0.0, "hr_met_h": 0.0,
            "at": {iso(t): energy_of(sim[t], 0.0) for t in (at(2, 5), wake2, at(6, 30), at(8, 0), at(12, 0), end2)},
        },
    })

    # The same two nights, but the night of DAY has Readiness R = −1.5: q = 1 + (1/6) × (−1.5) = 0.75. The night
    # of the day before has R = +0.8: no change.
    sim_q = safte(at(7, 0, d=prev), end2, asleep2, q=0.75)
    awake_q = [energy_of(v, 0.0) for t, v in sim_q.items() if t.date() == DAY and t >= wake2 and v[3]]
    write_energy("fill", {
        "about": "Two nights. The night of the date is below normal (R = -1.5): the reservoir fills at 0.75 of "
                 "the speed. A night above normal (R = +0.8) changes nothing.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [n_prev, n2],
        "readiness_r": {prev.isoformat(): 0.8, DAY.isoformat(): -1.5},
        "activity": [[iso(wake2), iso(end2 + timedelta(minutes=5)), "SEDENTARY"]],
        "samples": every(wake2, end2, 5, 60), "trainings": [], "met": met2,
        "expect": {
            "energy": r_half_up(energy_of(sim_q[wake2], 0.0)), "energy_low": r_half_up(min(awake_q)),
            "physical_load": 0.0, "raised_hr_min": 0.0, "rest_day_hr": 60.0,
            "at": {iso(t): energy_of(sim_q[t], 0.0) for t in (at(2, 5), wake2, at(6, 30), at(8, 0), at(12, 0), end2)},
        },
    })

    # Method version 5: the same two nights, with 5-minute samples in the night of DAY: 75 bpm until 01:25, then
    # 55 bpm. The settled level H is 55 (all samples from the midpoint 02:45). From 01:45 the 30-minute window
    # holds 2 samples at 75 and 4 at 55: the median is 55 <= 58. At 01:40 it holds 3 and 3: the median is 65.
    # Thus the settle point is 01:45 (T = 135 min), and the minutes asleep before it fill at 0.5.
    settle = at(1, 45)
    night_hr = every(at(23, 30, d=prev), wake2, 5, lambda k: 75 if at(23, 30, d=prev) + timedelta(minutes=5 * k) < at(1, 30) else 55)
    sim_s = safte(at(7, 0, d=prev), end2, asleep2, settle=settle)
    awake_s = [energy_of(v, 0.0) for t, v in sim_s.items() if t.date() == DAY and t >= wake2 and v[3]]
    write_energy("settle", {
        "about": "Two nights. In the night of DAY the heart rate settles at 01:45: the minutes asleep before it "
                 "fill the reservoir at half speed. The night before has no samples, thus no settle point.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [n_prev, n2],
        "activity": [[iso(wake2), iso(end2 + timedelta(minutes=5)), "SEDENTARY"]],
        "samples": night_hr[:-1] + every(wake2, end2, 5, 60), "trainings": [], "met": met2,
        "expect": {
            "energy": r_half_up(energy_of(sim_s[wake2], 0.0)), "energy_low": r_half_up(min(awake_s)),
            "physical_load": 0.0, "raised_hr_min": 0.0, "rest_day_hr": 60.0, "settle": iso(settle),
            "at": {iso(t): energy_of(sim_s[t], 0.0) for t in (at(1, 0), at(2, 5), wake2, at(8, 0), end2)},
        },
    })

    # Method version 7: a short night with R = −1.5 (q = 0.75), thus the reservoir does not get full. It has a
    # wake period of 30 s at 02:02, of 60 s at 04:00 and of 90 s at 05:00, and 30 s of wake at the start and end.
    end7 = at(18, 0)
    asleep7 = [(at(2, 0, 30), at(2, 2)), (at(2, 2, 30), at(4, 0)), (at(4, 1), at(5, 0)), (at(5, 1, 30), at(5, 59, 30))]
    sim7 = safte(at(7, 0, d=prev), end7, asleep7, q=0.75)
    awake7 = [energy_of(v, 0.0) for t, v in sim7.items() if t.date() == DAY and t >= wake2 and v[3]]
    write_energy("short_wake", {
        "about": "Short wake periods (30 s and 60 s) do not start the 5 minute delay again, also while the delay "
                 "runs. A wake period of 90 s starts it again. Each awake minute gives no fill and drains.",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2,
        "nights": [n_prev, night_json(DAY, at(2, 0), wake2, asleep7)], "readiness_r": {DAY.isoformat(): -1.5},
        "activity": [[iso(wake2), iso(end7 + timedelta(minutes=5)), "SEDENTARY"]],
        "samples": every(wake2, end7, 5, 60), "trainings": [], "met": mets(wake2, end7 + timedelta(seconds=1), lambda t: 1.0),
        "expect": {
            "energy": r_half_up(energy_of(sim7[wake2], 0.0)), "energy_low": r_half_up(min(awake7)),
            "physical_load": 0.0, "raised_hr_min": 0.0, "rest_day_hr": 60.0,
            "at": {iso(t): energy_of(sim7[t], 0.0)
                   for t in (at(2, 10), at(4, 3), at(5, 5), wake2, at(8, 0), at(12, 0), end7)},
        },
    })

    # The night of DAY from the activity classes. 6 minutes of SLEEP at 23:00 and at 13:00 are too short. The
    # gap of 20 minutes at 02:00 joins two spans. A nap from 12:00 to 12:40 has fewer minutes asleep.
    def span(a: datetime, b: datetime, c: str) -> list:
        return [iso(a), iso(b), c]

    act3 = [
        span(at(7, 0, d=prev), at(23, 0, d=prev), "SEDENTARY"), span(at(23, 0, d=prev), at(23, 6, d=prev), "SLEEP"),
        span(at(23, 6, d=prev), at(23, 20, d=prev), "SEDENTARY"), span(at(23, 20, d=prev), at(2, 0), "SLEEP"),
        span(at(2, 0), at(2, 20), "LIGHT"), span(at(2, 20), at(6, 30), "SLEEP"),
        span(at(6, 30), at(12, 0), "SEDENTARY"), span(at(12, 0), at(12, 40), "SLEEP"),
        span(at(12, 40), at(13, 0), "SEDENTARY"), span(at(13, 0), at(13, 6), "SLEEP"),
        span(at(13, 6), at(18, 0), "SEDENTARY"),
    ]
    wake3, end3 = at(6, 30), at(7, 45)
    asleep3 = [(at(23, 20, d=prev), at(2, 0)), (at(2, 20), wake3)]
    # MET 5.0 from 07:00 to 07:30 (x = 4/11), else 1.0. Without a rest heart rate, the effort is the MET.
    met3 = mets(wake3, end3 + timedelta(seconds=1), lambda t: 5.0 if at(7, 0) <= t < at(7, 30) else 1.0)
    eff3 = efforts(met3, every(wake3, end3, 5, 60), DAY, None, None, 180.0, VO2)
    l3 = load_at(eff3, wake3, VO2)
    sim3 = safte(at(7, 0, d=prev), end3, asleep3)
    awake3 = [energy_of(v, l3(t)) for t, v in sim3.items() if t.date() == DAY and t >= wake3 and v[3]]
    write_energy("activity_night", {
        "about": "No sleep record on the date: the night comes from the SLEEP spans (23:20 to 06:30). Only 16 "
                 "samples: no rest heart rate, thus the effort is the MET (5 MET for 30 minutes).",
        "date": DAY.isoformat(), "hr_max": 180.0, "vo2max": VO2, "nights": [n_prev], "activity": act3,
        "samples": every(wake3, end3, 5, 60), "trainings": [], "met": met3,
        "expect": {
            "energy": r_half_up(energy_of(sim3[wake3], 0.0)), "energy_low": r_half_up(min(awake3)),
            "physical_load": l3(end3), "raised_hr_min": None, "rest_day_hr": None, "hr_raised_limit": None,
            **day_load(eff3), "night": [iso(at(23, 20, d=prev)), iso(wake3)],
            "at": {iso(t): energy_of(sim3[t], l3(t)) for t in (wake3, at(7, 0), at(7, 15), end3)},
        },
    })


# --- Short wake periods (docs/scores.md, "Short wake periods") ---------------------------------------
# Each case is one night from 02:00. The expected minutes are written by hand. Minute n is 02:00 + n minutes.
# "awake": the minutes that drain. "no_fill": the asleep minutes without fill. All other minutes of the night fill.
# "phases": the sleep phases of a band record (seconds from the start, state). "asleep": the stages of sleep (seconds
# from the start), for a gap between stages.

def wake_cases() -> None:
    def case(name: str, minutes: int, awake: list, no_fill: list, **night) -> dict:
        return {"name": name, "date": (DAY - timedelta(days=len(cases))).isoformat(), "minutes": minutes,
                "awake": awake, "no_fill": no_fill, **night}

    def phases(*p: tuple[int, str]) -> list[list]:
        return [list(x) for x in p]

    n, w = "NONREM12", "WAKE"
    first = list(range(5))  # the delay at the sleep onset
    cases: list[dict] = []
    for spec in (
        ("delay_running", 12, [3], [0, 1, 2, 4, 5], {"phases": phases((0, n), (180, w), (210, n))}),
        ("two_short_in_delay", 12, [1, 3], [0, 2, 4, 5, 6], {"phases": phases((0, n), (60, w), (120, n), (180, w), (240, n))}),
        ("wake_30", 30, [20], first, {"phases": phases((0, n), (1200, w), (1230, "REM"))}),
        ("wake_30_between_minutes", 30, [], first, {"phases": phases((0, n), (1230, w), (1260, n))}),
        ("wake_60", 30, [20], first, {"phases": phases((0, n), (1200, w), (1260, "NONREM3"))}),
        ("wake_90", 30, [20, 21], first + [22, 23, 24, 25, 26], {"phases": phases((0, n), (1200, w), (1290, n))}),
        # One minute start in 90 s: this case fails with a limit of 90 s.
        ("wake_90_one_minute", 30, [21], first + [22, 23, 24, 25, 26], {"phases": phases((0, n), (1230, w), (1320, n))}),
        ("two_wake_stages_60", 30, [20], first, {"phases": phases((0, n), (1200, w), (1230, w), (1260, n))}),
        ("two_wake_stages_90", 30, [20, 21], first + [22, 23, 24, 25, 26],
         {"phases": phases((0, n), (1200, w), (1260, w), (1290, n))}),
        ("wake_at_start_30", 12, [0], [1, 2, 3, 4, 5], {"phases": phases((0, w), (30, n))}),
        ("wake_at_start_90", 12, [0, 1], [2, 3, 4, 5, 6], {"phases": phases((0, w), (90, n))}),
        ("no_stage_at_start", 12, [0], [1, 2, 3, 4, 5], {"phases": phases((60, n))}),
        ("wake_at_end", 30, [29], first, {"phases": phases((0, n), (1740, w))}),
        ("gap_60", 30, [20], first, {"asleep": [[0, 1200], [1260, 1800]]}),
        ("gap_90", 30, [20, 21], first + [22, 23, 24, 25, 26], {"asleep": [[0, 1200], [1290, 1800]]}),
        ("two_sleep_periods", 75, list(range(20, 60)), first + [60, 61, 62, 63, 64], {"asleep": [[0, 1200], [3600, 4500]]}),
    ):
        name, minutes, awake, no_fill, night = spec
        cases.append(case(name, minutes, awake, no_fill, **night))
    (HERE / "wake").mkdir(exist_ok=True)
    (HERE / "wake" / "nights.json").write_text(json.dumps(cases, indent=1) + "\n")


# --- Stress while still (docs/scores.md, "Stress while still") ----------------------------------------

def write_stress(name: str, case: dict) -> None:
    (HERE / "stress").mkdir(exist_ok=True)
    (HERE / "stress" / f"{name}.json").write_text(json.dumps(case, indent=1) + "\n")


def iso_ms(dt: datetime) -> str:
    """With milliseconds: a beat starts where the beat before it ends."""
    return dt.isoformat(timespec="milliseconds")


def block(start: datetime, ppis: list[float], err=None, skin=None, offline=None) -> tuple[list[list], datetime]:
    """Beats [ts, ppi, error, skin, offline] from [start]. [err], [skin], [offline]: index -> value. Returns the
    beats and the end of the block."""
    out, t = [], start
    for i, p in enumerate(ppis):
        out.append([iso_ms(t), p, (err or {}).get(i, 10.0), (skin or {}).get(i, True), (offline or {}).get(i, False)])
        t += timedelta(milliseconds=p)
    return out, t


def alternate(n: int, a: float, b: float) -> list[float]:
    return [a if i % 2 == 0 else b for i in range(n)]


def quantile(xs: list[float], p: float) -> float:
    s = sorted(xs)
    h = (len(s) - 1) * p
    lo = int(h)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (h - lo) * (s[hi] - s[lo])


def stress_cases() -> None:
    d = date(2026, 3, 9)
    beats: list[list] = []
    # 10:00. Block 1: 800/840, with an extra beat of 1100 ms at index 50. Its two differences (260 ms) are 20% of
    # the mean or more: artefacts. Block 2 starts 2.5 s after block 1 ends: 760/800, with an error of 40 ms at
    # index 30. The step from block 1 to block 2 (840 -> 760) is not a pair of successive beats.
    p1 = alternate(100, 800, 840)
    p1[50] = 1100
    b1, end1 = block(at(10, 0, d=d), p1)
    b2, _ = block(end1 + timedelta(milliseconds=2500), alternate(100, 760, 800), err={30: 40.0})
    beats += b1 + b2
    # Good beats: 49 x 760, 99 x 800, 50 x 840, 1 x 1100 = 199. The median (index 99) is 800 ms. Pairs: 97 in each
    # block, each with a difference of 40 ms.
    a = (at(10, 0, d=d), 60000 / 800, 40.0)
    # 10:05: 160 beats, 20 of them without skin contact: 140 good beats, too few.
    b3, _ = block(at(10, 5, d=d), [750.0] * 160, skin={i: False for i in range(0, 160, 8)})
    beats += b3
    # 10:10: 900/960, an offline interval of 1200 ms after 85 beats, then 900/960 again. The step across the gap
    # (900 -> 900) is not a pair. Good beats: 86 x 900, 84 x 960. The median is 900 ms. Pairs: 2 x 84, each 60 ms.
    p4 = alternate(85, 900, 960) + [1200.0] + alternate(85, 900, 960)
    b4, _ = block(at(10, 10, d=d), p4, offline={85: True})
    beats += b4
    c = (at(10, 10, d=d), 60000 / 900, 60.0)
    # 10:19 to 10:25:48: 1000/1040 across three periods. 10:15 gets 59 beats and 10:25 gets 47: too few. 10:20 gets
    # 147 x 1000 and 147 x 1040: the median is 1020 ms. Its 293 pairs each have a difference of 40 ms.
    b5, _ = block(at(10, 19, d=d), alternate(400, 1000, 1040))
    beats += b5
    e = (at(10, 20, d=d), 60000 / 1020, 40.0)
    write_stress("periods", {
        "date": d.isoformat(),
        "beats": beats,
        "expect": {"periods": [[iso(t), hr, rmssd] for t, hr, rmssd in (a, c, e)]},
    })

    # The calm level and the stress periods. 96 still periods on the 4 days before, 8 today, and 30 on day -29
    # (outside the window) with values that would change the calm level.
    hr_before = [58.0] * 19 + [62.0] * 19 + [64.0, 66.0, 68.0, 70.0] * 14 + [64.0, 66.0]
    rmssd_before = [36.0, 40.0, 44.0, 48.0] * 16 + [36.0] + [50.0] * 9 + [54.0, 58.0] * 11
    assert len(hr_before) == len(rmssd_before) == 96
    still: dict[str, list] = {}
    for i, (h, r) in enumerate(zip(hr_before, rmssd_before)):
        day = d - timedelta(days=1 + i // 24)
        still.setdefault(day.isoformat(), []).append([iso(at(9, 0, d=day) + timedelta(minutes=5 * (i % 24))), h, r])
    old = d - timedelta(days=29)
    still[old.isoformat()] = [[iso(at(9, 0, d=old) + timedelta(minutes=5 * i)), 50.0, 90.0] for i in range(30)]
    # Today: (heart rate, RMSSD) and the expected result with a calm level of 62 bpm and 50 ms: stress when the heart
    # rate is more than 67 and the RMSSD is less than 40.
    today = [(70.0, 30.0, True), (67.0, 30.0, False), (70.0, 40.0, False), (75.0, 20.0, True),
             (62.0, 50.0, False), (58.0, 60.0, False), (68.0, 39.0, True), (80.0, 55.0, False)]
    starts = [at(14, 0, d=d) + timedelta(minutes=5 * i) for i in range(len(today))]
    still[d.isoformat()] = [[iso(t), h, r] for t, (h, r, _) in zip(starts, today)]
    hrs = hr_before + [h for h, _, _ in today]
    rms = rmssd_before + [r for _, r, _ in today]
    calm_hr, calm_rmssd = quantile(hrs, 0.25), quantile(rms, 0.75)
    assert (calm_hr, calm_rmssd) == (62.0, 50.0)
    stress = [iso(t) for t, (_, _, s) in zip(starts, today) if s]
    write_stress("day", {
        "date": d.isoformat(),
        "still": still,
        "expect": {"calm_hr": calm_hr, "calm_rmssd": calm_rmssd, "still_min": 40.0, "stress_min": 15.0, "stress": stress},
    })
    # Fewer than 100 still periods in the window: no calm level, thus no stress minutes.
    few = {k: v for k, v in still.items() if k not in ((d - timedelta(days=1)).isoformat(),)}
    write_stress("few", {
        "date": d.isoformat(),
        "still": few,
        "expect": {"calm_hr": None, "calm_rmssd": None, "still_min": 40.0, "stress_min": None, "stress": []},
    })


if __name__ == "__main__":
    main()
