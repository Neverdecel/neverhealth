"""Own scores: Sleep, Readiness, Load and Energy (method version 7; the stress while still is in stress.py). The method is in docs/scores.md.

The formulas are pure functions on plain values, so the phone app can mirror them line by line in
Kotlin. Both implementations run the synthetic test cases in tests/fixtures/scores/.

Rounding is half up (64.5 -> 65) in both implementations: Python's round() rounds half to even.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, replace
from datetime import date, datetime, time, timedelta
from typing import Any, Callable, Iterable, Mapping, Sequence, TypeVar

import pyarrow as pa

from . import body, energy, flags, stress
from .store import RawStore

METHOD_VERSION = 7
WINDOW_DAYS = flags.WINDOW_DAYS
MIN_DAYS = flags.MIN_BASELINE_DAYS
RANGE_SPREADS = flags.THRESHOLD
Z_LIMIT = 3.0
SCORE_SPREAD_FLOOR = 2.0

T = TypeVar("T")


def round_half_up(x: float) -> int:
    return math.floor(x + 0.5)


def clamp(x: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, x))


def median(xs: Sequence[float]) -> float:
    s = sorted(xs)
    n = len(s)
    return s[n // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2


@dataclass(frozen=True)
class Normal:
    """The personal normal: median and robust spread of the previous 28 days."""

    median: float
    spread: float
    n: int

    @property
    def low(self) -> float:
        return self.median - RANGE_SPREADS * self.spread

    @property
    def high(self) -> float:
        return self.median + RANGE_SPREADS * self.spread


def normal(values: Iterable[float | None], floor: float) -> Normal | None:
    vs = [v for v in values if v is not None]
    if len(vs) < MIN_DAYS:
        return None
    m = median(vs)
    mad = median([abs(v - m) for v in vs])
    return Normal(m, max(1.4826 * mad, floor), len(vs))


def z_value(value: float, n: Normal) -> float:
    return clamp((value - n.median) / n.spread, -Z_LIMIT, Z_LIMIT)


def window(by_date: Mapping[date, T], d: date) -> list[T]:
    """The values of the WINDOW_DAYS days before d (d itself not included)."""
    days = (d - timedelta(days=i) for i in range(1, WINDOW_DAYS + 1))
    return [by_date[x] for x in days if x in by_date]


# --- Nights ---------------------------------------------------------------------------------------


@dataclass(frozen=True)
class Night:
    """One night, on the date the user woke up."""

    date: date
    hrv_rmssd_ms: float | None = None
    hr_avg: float | None = None
    breathing_rate: float | None = None
    skin_temp_c: float | None = None
    sleep_start: datetime | None = None
    sleep_end: datetime | None = None
    asleep_s: float | None = None
    deep_s: float | None = None
    rem_s: float | None = None
    awake_s: float | None = None
    settle_min: float | None = None  # the settle time T of the night heart rate (method version 5)

    @property
    def midpoint_min(self) -> float | None:
        """Midpoint of the sleep in minutes after noon of the day before the wake-up date."""
        if self.sleep_start is None or self.sleep_end is None:
            return None
        mid = self.sleep_start + (self.sleep_end - self.sleep_start) / 2
        noon = datetime.combine(self.date - timedelta(days=1), time(12))
        return (mid - noon).total_seconds() / 60


# --- Readiness ------------------------------------------------------------------------------------


@dataclass(frozen=True)
class ReadinessInput:
    name: str
    weight: float
    floor: float
    kind: str  # "up": higher is better, "down": lower is better, "rise": only a rise counts
    get: Callable[[Night], float | None]


def _ln(v: float | None) -> float | None:
    return math.log(v) if v is not None and v > 0 else None


READINESS_INPUTS = (
    ReadinessInput("hrv", 0.50, 0.05, "up", lambda n: _ln(n.hrv_rmssd_ms)),
    ReadinessInput("rhr", 0.25, 1.5, "down", lambda n: n.hr_avg),
    ReadinessInput("skin", 0.15, 0.15, "rise", lambda n: n.skin_temp_c),
    ReadinessInput("resp", 0.10, 0.4, "rise", lambda n: n.breathing_rate),
)
DEAD_ZONE = 1.0

# Early Readiness (method version 3): with 3 to 13 earlier nights, HRV and RHR only. Method version 5: the spread
# is the published day-to-day variation (Bellenger et al. 2022) × the normal value, at least the floor.
EARLY_MIN_NIGHTS = 3
EARLY_VARIATION = {"hrv": 0.054, "rhr": 0.076}


@dataclass(frozen=True)
class InputResult:
    name: str
    weight: float
    z: float
    points: float


@dataclass(frozen=True)
class Readiness:
    score: int | None  # None: no HRV, or the normal is still building
    nights: int  # nights with HRV in the window (for "building, n of 14")
    r: float | None = None
    inputs: tuple[InputResult, ...] = ()
    early: bool = False  # fewer than 14 nights: HRV and RHR with a published minimum spread


def early_normal(values: Iterable[float | None], floor: float, variation: float) -> Normal | None:
    vs = [v for v in values if v is not None]
    if len(vs) < EARLY_MIN_NIGHTS:
        return None
    m = median(vs)
    return Normal(m, max(floor, variation * abs(m)), len(vs))


def readiness(night: Night, history: Sequence[Night]) -> Readiness:
    hrv = READINESS_INPUTS[0]
    nights = sum(1 for h in history if hrv.get(h) is not None)
    if hrv.get(night) is None:
        return Readiness(None, nights)
    early = nights < MIN_DAYS
    if early and nights < EARLY_MIN_NIGHTS:
        return Readiness(None, nights)
    results: list[InputResult] = []
    for inp in READINESS_INPUTS:
        if early and inp.name not in EARLY_VARIATION:
            continue
        v = inp.get(night)
        values = (inp.get(h) for h in history)
        nrm = early_normal(values, inp.floor, EARLY_VARIATION[inp.name]) if early else normal(values, inp.floor)
        if v is None or nrm is None:
            if inp is hrv:
                return Readiness(None, nights)
            continue
        z = z_value(v, nrm)
        p = z if inp.kind == "up" else -z if inp.kind == "down" else -max(0.0, z - DEAD_ZONE)
        results.append(InputResult(inp.name, inp.weight, z, p))
    r = sum(x.weight * x.points for x in results) / sum(x.weight for x in results)
    return Readiness(int(clamp(round_half_up(50 + 20 * r), 0, 100)), nights, r, tuple(results), early)


# --- Sleep ----------------------------------------------------------------------------------------

SLEEP_NEED_FLOOR_S = 7 * 3600
SLEEP_DURATION_FLOOR_S = 0.4 * 3600  # spread floor of the sleep time, as flags.py
SLEEP_WEIGHTS = {"duration": 0.45, "continuity": 0.20, "restoration": 0.20, "regularity": 0.15, "settle": 0.20}
SETTLE_FULL_MIN = 30.0  # Settle 100: the start of the night window of Firstbeat
SETTLE_SPAN_MIN = 240.0  # Settle 0 at 30 + 240 = 270 min: the end of that window


@dataclass(frozen=True)
class Sleep:
    score: int | None
    need_s: float | None = None
    duration: float | None = None
    continuity: float | None = None
    restoration: float | None = None
    regularity: float | None = None
    settle: float | None = None


def sleep(night: Night, history: Sequence[Night]) -> Sleep:
    a = night.asleep_s
    if a is None or a <= 0:
        return Sleep(None)
    n_a = normal((h.asleep_s for h in history), SLEEP_DURATION_FLOOR_S)
    need = max(SLEEP_NEED_FLOOR_S, n_a.median) if n_a else SLEEP_NEED_FLOOR_S
    parts: dict[str, float | None] = {
        "duration": 100 * clamp((a / need - 0.5) / 0.5, 0, 1),
        "continuity": None,
        "restoration": None,
        "regularity": None,
        "settle": None,
    }
    if night.awake_s is not None:
        parts["continuity"] = 100 * clamp(1 - (night.awake_s / 60 - 10) / 80, 0, 1)
    if night.deep_s is not None and night.rem_s is not None:
        parts["restoration"] = 100 * clamp((night.deep_s + night.rem_s) / a / 0.40, 0, 1)
    mid = night.midpoint_min
    n_mid = normal((h.midpoint_min for h in history), 0.0)
    if mid is not None and n_mid is not None:
        parts["regularity"] = 100 * clamp(1 - abs(mid - n_mid.median) / 120, 0, 1)
    if night.settle_min is not None:
        parts["settle"] = 100 * clamp(1 - (night.settle_min - SETTLE_FULL_MIN) / SETTLE_SPAN_MIN, 0, 1)
    used = {k: v for k, v in parts.items() if v is not None}
    score = sum(SLEEP_WEIGHTS[k] * v for k, v in used.items()) / sum(SLEEP_WEIGHTS[k] for k in used)
    return Sleep(round_half_up(score), need, **parts)


# --- Load -----------------------------------------------------------------------------------------

HRR_MIN = 0.30
MAX_GAP_S = 600.0
TRIMP_COEF = {False: (0.64, 1.92), True: (0.86, 1.67)}  # Banister: male, female

Sample = tuple[datetime, float]


@dataclass(frozen=True)
class Physical:
    rest: float
    max: float
    female: bool = False


@dataclass(frozen=True)
class Training:
    start: datetime
    end: datetime
    samples: tuple[Sample, ...]


def day_samples(hr247: Iterable[Sample], trainings: Iterable[Training]) -> list[Sample]:
    """The 24/7 samples outside the trainings, plus the training samples, sorted by time."""
    ts = list(trainings)
    out = [s for s in hr247 if not any(t.start <= s[0] < t.end for t in ts)]
    for t in ts:
        out.extend(t.samples)
    return sorted(out, key=lambda s: s[0])


def trimp(samples: Sequence[Sample], day: date, phys: Physical) -> float:
    """Banister TRIMP of one calendar day. A sample counts until the next sample (at most 10 min)."""
    s = sorted((x for x in samples if x[0].date() == day), key=lambda x: x[0])
    a, b = TRIMP_COEF[phys.female]
    total = 0.0
    for i, (ts, hr) in enumerate(s):
        hrr = clamp((hr - phys.rest) / (phys.max - phys.rest), 0, 1)
        if hrr < HRR_MIN or i + 1 == len(s):
            continue
        dt_min = min((s[i + 1][0] - ts).total_seconds(), MAX_GAP_S) / 60
        total += dt_min * hrr * a * math.exp(b * hrr)
    return total


# --- The arc: the normal range of a score ---------------------------------------------------------


def score_range(history: Iterable[int | None]) -> tuple[float, float] | None:
    n = normal((float(v) for v in history if v is not None), SCORE_SPREAD_FLOOR)
    return (clamp(n.low, 0, 100), clamp(n.high, 0, 100)) if n else None


# --- Database: the `scores` table -----------------------------------------------------------------

SCORE_COLUMNS: list[tuple[str, pa.DataType]] = [
    ("date", pa.date32()), ("method", pa.int32()),
    ("sleep", pa.int32()), ("sleep_need_s", pa.float64()), ("sleep_duration", pa.float64()),
    ("sleep_continuity", pa.float64()), ("sleep_restoration", pa.float64()), ("sleep_regularity", pa.float64()),
    ("readiness", pa.int32()), ("readiness_nights", pa.int32()), ("readiness_r", pa.float64()),
    ("readiness_early", pa.bool_()),
    ("hrv_z", pa.float64()), ("rhr_z", pa.float64()), ("skin_z", pa.float64()), ("resp_z", pa.float64()),
    # The input values of the night, so the trends need no band data older than 30 days.
    ("hrv_ms", pa.float64()), ("rhr_bpm", pa.float64()), ("resp_rate", pa.float64()), ("skin_temp_c", pa.float64()),
    ("asleep_s", pa.float64()),
    ("load", pa.int32()), ("trimp", pa.float64()), ("hr_rest", pa.float64()), ("hr_max", pa.float64()),
    ("sleep_low", pa.float64()), ("sleep_high", pa.float64()),
    ("readiness_low", pa.float64()), ("readiness_high", pa.float64()),
    ("load_low", pa.float64()), ("load_high", pa.float64()),
    # Energy (method version 2)
    ("energy", pa.int32()), ("energy_low", pa.int32()), ("physical_load", pa.float64()),
    ("raised_hr_min", pa.float64()), ("rest_day_hr", pa.float64()),
    # Load and Energy (method version 4)
    ("active_met_h", pa.float64()), ("hr_met_h", pa.float64()), ("hr_raised_limit", pa.float64()),
    # Sleep (method version 5): the Settle part and the settle time T
    ("sleep_settle", pa.float64()), ("settle_min", pa.float64()),
    # Method version 6: the stress while still (information only)
    ("still_min", pa.float64()), ("stress_min", pa.float64()), ("calm_hr", pa.float64()), ("calm_rmssd", pa.float64()),
]


def _nights(con: Any) -> dict[date, Night]:
    rows = con.execute("""
        SELECT date, night_hrv_rmssd_ms, night_hr_avg, night_breathing_rate, skin_temp_c,
               sleep_start, sleep_end, sleep_s, deep_s, rem_s, total_interruption_s
        FROM daily ORDER BY date""").fetchall()
    return {r[0]: Night(*r) for r in rows}


def _snapshots(con: Any) -> list[dict[str, Any]]:
    """The Polar snapshots for body.base_on(). Of two on one date, the last change comes last."""
    return [body.snapshot(d.isoformat(), sex=sex, resting_hr=rest, max_hr=hr_max, vo2max=vo2max)
            for d, sex, rest, hr_max, vo2max in con.execute("""
                SELECT snapshot_date, gender, resting_hr, max_hr, vo2_max FROM physical_info
                ORDER BY snapshot_date, modified NULLS FIRST""").fetchall()]


def _met(con: Any) -> list[Sample]:
    return [(ts, float(m)) for ts, m in con.execute(
        "SELECT ts, met FROM activity_met WHERE met IS NOT NULL ORDER BY ts, met").fetchall()]


def _hr_by_day(con: Any) -> dict[date, list[Sample]]:
    out: dict[date, list[Sample]] = {}
    for ts, hr in con.execute("SELECT ts, hr FROM continuous_hr WHERE hr > 0 ORDER BY ts").fetchall():
        out.setdefault(ts.date(), []).append((ts, float(hr)))
    return out


def _trainings(con: Any) -> list[tuple[Training, float | None]]:
    samples: dict[str, list[Sample]] = {}
    for eid, ts, v in con.execute("""
            SELECT exercise_id, ts, value FROM exercise_samples
            WHERE sample_name = 'heart_rate' AND ts IS NOT NULL AND value > 0 ORDER BY ts""").fetchall():
        samples.setdefault(eid, []).append((ts, float(v)))
    out = []
    for eid, start, dur, hr_max in con.execute(
            "SELECT id, start_time, duration_s, hr_max FROM exercises WHERE start_time IS NOT NULL ORDER BY start_time").fetchall():
        s = samples.get(eid)
        if not s or not dur:
            continue
        out.append((Training(start, start + timedelta(seconds=dur), tuple(s)), hr_max))
    return out


def _energy_nights(con: Any) -> dict[date, energy.Night]:
    """The nights for Energy: the start and end of the night, and its stages that are not "wake"."""
    stages: dict[date, list[tuple[datetime, datetime]]] = {}
    for d, s, e in con.execute("""
            SELECT date, ts_start, ts_end FROM sleep_hypnogram
            WHERE stage_name <> 'wake' ORDER BY ts_start""").fetchall():
        stages.setdefault(d, []).append((s, e))
    out = {}
    for d, start, end in con.execute(
            "SELECT date, sleep_start, sleep_end FROM daily WHERE sleep_start IS NOT NULL ORDER BY date").fetchall():
        out[d] = energy.Night(d, start, end, tuple(stages.get(d, ())))
    return out


def _activity(con: Any) -> list[tuple[datetime, datetime, str]]:
    return [(s, e, z) for s, e, z in con.execute(
        "SELECT ts_start, ts_end, zone FROM activity_zones ORDER BY ts_start").fetchall()]


def energy_inputs(con: Any, nights: Mapping[date, Night], trainings: Sequence[tuple[Training, float | None]],
                  hr: Mapping[date, list[Sample]]) -> energy.Inputs:
    """The inputs of Energy and Load, from the tables of the database (read-only)."""
    # The Readiness value R of each night sets the fill factor of Energy (method version 3).
    ready_r = {}
    for d, n in nights.items():
        if n.sleep_start is not None and (rr := readiness(n, window(nights, d)).r) is not None:
            ready_r[d] = rr
    return energy.Inputs(
        _energy_nights(con), _activity(con),
        day_samples((s for day in hr.values() for s in day), (t for t, _ in trainings)),
        [(t.start, t.end) for t, _ in trainings], ready_r, _met(con))


def compute(con: Any, settings: Sequence[Mapping[str, Any]] = ()) -> list[dict[str, Any]]:
    """One score row per date, from the tables of the database (read-only). [settings]: body.load()."""
    nights = _nights(con)
    snapshots = _snapshots(con)
    hr = _hr_by_day(con)
    trainings = _trainings(con)
    e_inputs = energy_inputs(con, nights, trainings, hr)
    # The still periods of each date with a row, for the calm level of the stress while still (method version 6).
    still: dict[date, list[stress.Period]] = {}
    rows: list[dict[str, Any]] = []
    for d in sorted(set(nights) | set(hr) | set(e_inputs.met_by_date)):
        row: dict[str, Any] = {name: None for name, _ in SCORE_COLUMNS}
        row.update(date=d, method=METHOD_VERSION)
        night = nights.get(d)
        # A date without a sleep record has no night scores, as on the phone (Days.night needs ble_sleep).
        if night is not None and night.sleep_start is not None:
            hist = window(nights, d)
            # Sleep and Energy use the same settle point (method version 5).
            en = e_inputs.night(d)
            night = replace(night, settle_min=en.settle_min if en is not None else None)
            s = sleep(night, hist)
            row.update(sleep=s.score, sleep_need_s=s.need_s, sleep_duration=s.duration,
                       sleep_continuity=s.continuity, sleep_restoration=s.restoration,
                       sleep_regularity=s.regularity, sleep_settle=s.settle, settle_min=night.settle_min)
            r = readiness(night, hist)
            row.update(readiness=r.score, readiness_nights=r.nights, readiness_r=r.r, readiness_early=r.early,
                       hrv_ms=night.hrv_rmssd_ms, rhr_bpm=night.hr_avg, resp_rate=night.breathing_rate,
                       skin_temp_c=night.skin_temp_c, asleep_s=night.asleep_s)
            for inp in r.inputs:
                row[f"{inp.name}_z"] = inp.z
        # The Polar values of the date: a later snapshot does not change an earlier date.
        # The same for the body settings of the date (body.py). Without Polar, they are the only source.
        now = body.on(body.base_on(snapshots, d), settings, d)
        rest, top = now["restingHr"], now["maxHr"]
        if rest is not None and top is not None and top > rest > 0 and d in hr:
            # The max rises when a training up to this day showed a higher heart rate.
            day_end = datetime.combine(d + timedelta(days=1), time())
            seen = [m for t, m in trainings if t.start < day_end and m]
            hr_max = max([float(top), *seen])
            p = Physical(float(rest), hr_max, now["sex"] == "FEMALE")
            day_tr = [t for t, _ in trainings if t.start.date() <= d <= t.end.date()]
            t_val = trimp(day_samples(hr[d], day_tr), d, p)
            row.update(trimp=t_val, hr_rest=p.rest, hr_max=p.max)
        e = energy.energy_day(d, e_inputs, row["hr_max"], vo2max=now["vo2Max"])
        row.update(energy=e.energy, energy_low=e.energy_low, physical_load=e.physical_load,
                   raised_hr_min=e.raised_hr_min, rest_day_hr=e.rest_day_hr, hr_raised_limit=e.hr_raised_limit,
                   load=e.load, active_met_h=e.active_met_h, hr_met_h=e.hr_met_h)
        periods = stress.periods(_beats(con, d))
        today = [p for p in periods if e_inputs.is_rest(p.start)] if periods else None
        if today is not None:
            still[d] = today
        st = stress.day(today, stress.before(d, still))
        row.update(still_min=st.still_min, stress_min=st.stress_min, calm_hr=st.calm_hr, calm_rmssd=st.calm_rmssd)
        rows.append(row)
    by_date = {r["date"]: r for r in rows}
    for r in rows:
        hist = window(by_date, r["date"])
        for name in ("sleep", "readiness", "load"):
            rng = score_range(h[name] for h in hist)
            if rng:
                r[f"{name}_low"], r[f"{name}_high"] = rng
    return rows


def _beats(con: Any, d: date) -> list[stress.Beat]:
    """The intervals of the ble_ppi247 record of the date, in the order of their start."""
    return con.execute("SELECT ts, ppi_ms, error_ms, skin_contact, offline FROM ppi_247 WHERE date = ? ORDER BY ts",
                       [d]).fetchall()


# --- The rows of the phone ------------------------------------------------------------------------

PHONE_KIND = "_phone_scores"  # ScoreRows.kt: one record for each date, with the columns of SCORE_COLUMNS
COMPARED = ("sleep", "readiness", "load", "energy")


def phone_rows(store: RawStore) -> dict[date, dict[str, Any]]:
    out: dict[date, dict[str, Any]] = {}
    for key, data in store.iter_data(PHONE_KIND):
        try:
            out[date.fromisoformat(data.get("date") or key)] = data
        except (AttributeError, TypeError, ValueError):
            continue
    return out


def differences(laptop: dict[str, Any], phone: dict[str, Any]) -> list[tuple[str, Any, Any]]:
    """The scores that differ between the laptop row and the phone row: (name, laptop, phone)."""
    return [(k, laptop.get(k), phone.get(k)) for k in COMPARED if laptop.get(k) != phone.get(k)]


def create_table(con: Any, settings: Sequence[Mapping[str, Any]] = ()) -> int:
    rows = compute(con, settings)
    table = pa.Table.from_pylist(rows, schema=pa.schema(SCORE_COLUMNS))
    con.register("_scores", table)
    con.execute("CREATE TABLE scores AS SELECT * FROM _scores")
    con.unregister("_scores")
    return len(rows)
