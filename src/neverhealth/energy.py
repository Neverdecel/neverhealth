"""Energy and Load (docs/scores.md, "Energy" and "Load", method version 7).

Energy is a battery: the SAFTE sleep reservoir less the physical load. Load is the activity above rest of the
date, from the MET of the band and a raised heart rate.

The rules are in plain functions on plain inputs, so the shared test cases in tests/fixtures/scores/energy/
run them. The phone has the same rules in Energy.kt. Keep the two copies the same.
"""

from __future__ import annotations

import bisect
import math
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field, replace
from datetime import date, datetime, time, timedelta

# SAFTE (Hursh et al. 2004)
RC = 2880.0  # reservoir capacity (units)
K = 0.5  # use while awake (units/min)
F = 0.0026564  # sleep debt feedback (1/min)
A_S = 0.55  # weight of the body clock in sleep intensity (units)
SI_MAX = 4.4  # maximum sleep intensity (units/min)
DELAY_MIN = 5  # asleep minutes without recovery after the sleep onset and after a long wake period
SHORT_WAKE_S = 60.0  # provisional: a wake period up to this length does not start the delay again (method version 7)
P, P2, BETA = 18.0, 3.0, 0.5  # body clock: peak of the 24 h rhythm, offset of the 12 h rhythm, its amplitude
A1, A2 = 7.0, 5.0  # body clock amplitude in percent, and its increase with sleep debt
I_MAX, I_RATE, I_MIN = 5.0, 0.04, 120  # sleep inertia
RUN_NIGHTS = 7

# Method version 3 (docs/scores.md, "The fill factor q" and "The battery scale")
K_FILL = 1 / 6  # provisional: the fill factor q = 1 + K_FILL × min(0, R)
E_EMPTY = 70.0  # 0% on the battery scale: R% − D × L = 70

# Load (method version 4)
MET_GAP_S = 60.0  # the longest duration of one MET sample
LOAD_FULL_MET_H = 33.6  # Load 100: PAL 2.4 = 1 + 33.6 / 24 (FAO/WHO/UNU 2004)

# The settle time of the night heart rate (method version 5, docs/scores.md, "The settle time")
SETTLE_WINDOW_MIN = 30  # the trailing window of the median, and the earliest settle point
SETTLE_MARGIN = 3.0  # provisional: bpm above the settled level
SETTLE_MIN_SAMPLES = 12
SETTLE_MIN_LATE = 6  # samples from the midpoint of the night
PRE_SETTLE_FILL = 0.5  # provisional: the fill before the settle point is 0.5 × q

# Physical load (Wu and Wang 2002, model with the heart rate reserve)
MAWT_A, MAWT_B = 26.12, 4.81
X_MIN = 0.24
D = 10.0  # provisional: points for one full acceptable workload (L = 1)
MAX_GAP_S = 600.0

# Nights from the activity classes
SPAN_MIN = 10
JOIN_MIN = 30
NIGHT_MIN = 180

# Daytime resting heart rate and raised heart rate at rest
WINDOW_DAYS = 28
REST_MIN_SAMPLES = 100
SLOT_MIN = 5
RAISED_SPREAD_FLOOR = 3.0

Interval = tuple[datetime, datetime]
Sample = tuple[datetime, float]
Span = tuple[datetime, datetime, str]


@dataclass(frozen=True)
class Night:
    """A night by the date of the wake-up. [asleep]: the stages that are not "wake".

    [settle]: the settle point of the night heart rate (method version 5). Inputs.night sets it.
    """

    date: date
    start: datetime
    end: datetime
    asleep: tuple[Interval, ...]
    settle: datetime | None = None

    @property
    def settle_min(self) -> float | None:
        """The settle time T in minutes."""
        return None if self.settle is None else (self.settle - self.start).total_seconds() / 60


@dataclass
class Point:
    """The Energy of one minute and its parts. [energy] is on the battery scale, [alert] is E of SAFTE."""

    ts: datetime
    energy: float
    reservoir: float
    body_clock: float
    waking: float
    load: float  # D × L
    awake: bool


@dataclass
class Result:
    energy: int | None = None
    energy_low: int | None = None
    physical_load: float | None = None
    raised_hr_min: float | None = None
    rest_day_hr: float | None = None
    hr_raised_limit: float | None = None
    load: int | None = None
    active_met_h: float | None = None
    hr_met_h: float | None = None
    efforts: list[Effort] = field(default_factory=list)
    curve: list[Point] = field(default_factory=list)


@dataclass(frozen=True)
class Effort:
    """One MET sample of Load: its duration in seconds, the MET of the band and the effort e."""

    ts: datetime
    dt: float
    met: float
    e: float


def round_half_up(x: float) -> int:
    return math.floor(x + 0.5)


def clamp(x: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, x))


def median(xs: Sequence[float]) -> float:
    s = sorted(xs)
    n = len(s)
    return s[n // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2


def body_clock(t: datetime) -> float:
    h = t.hour + t.minute / 60
    return math.cos(2 * math.pi * (h - P) / 24) + BETA * math.cos(4 * math.pi * (h - P - P2) / 24)


def battery(v: float) -> float:
    """The battery: v = R% − D × L. 70 is 0%, 100 is 100%."""
    return clamp((v - E_EMPTY) / (100 - E_EMPTY) * 100, 0, 100)


def fill_factor(r: float | None) -> float:
    """q of a night from its Readiness value R. Without R, SAFTE does not change."""
    return 1.0 if r is None else clamp(1 + K_FILL * min(0.0, r), 0, 1)


def settle_point(start: datetime, end: datetime, samples: Sequence[Sample]) -> datetime | None:
    """The settle point of a night (docs/scores.md, "The settle time"). [samples]: sorted by time."""
    s = [(t, hr) for t, hr in samples if start <= t <= end]
    mid = start + (end - start) / 2
    late = [hr for t, hr in s if t >= mid]
    if len(s) < SETTLE_MIN_SAMPLES or len(late) < SETTLE_MIN_LATE:
        return None
    level = median(late)
    window = timedelta(minutes=SETTLE_WINDOW_MIN)
    lo = 0
    for i, (t, _) in enumerate(s):
        while s[lo][0] <= t - window:
            lo += 1
        if t < start + window:
            continue
        if median([hr for _, hr in s[lo:i + 1]]) <= level + SETTLE_MARGIN:
            return t
    return end


def mawt(x: float) -> float:
    """Maximum acceptable work time in hours at the heart rate reserve fraction [x]."""
    return MAWT_A * math.exp(-MAWT_B * x)


def midnight(d: date) -> datetime:
    return datetime.combine(d, time())


def night_from_activity(d: date, activity: Sequence[Span]) -> Night | None:
    """The night to [d] from the SLEEP spans, for a date without a sleep record. [activity]: sorted spans
    that touch the period from 18:00 on the day before to 14:00 (more spans are not a problem)."""
    lo, hi = midnight(d) - timedelta(hours=6), midnight(d) + timedelta(hours=14)
    periods: list[list[Interval]] = []
    for s, e, c in activity:
        if c != "SLEEP" or e <= lo or s >= hi:
            continue
        s, e = max(s, lo), min(e, hi)
        if (e - s).total_seconds() < SPAN_MIN * 60:
            continue
        if periods and (s - periods[-1][-1][1]).total_seconds() <= JOIN_MIN * 60:
            periods[-1].append((s, e))
        else:
            periods.append([(s, e)])
    best: list[Interval] | None = None
    best_s = 0.0
    for p in periods:
        asleep = sum((e - s).total_seconds() for s, e in p)
        if asleep > best_s:
            best, best_s = p, asleep
    if best is None or best_s < NIGHT_MIN * 60:
        return None
    return Night(d, best[0][0], best[-1][1], tuple(best))


class Inputs:
    """The data for Energy, by date. Each date is calculated one time.

    [samples]: the heart rate samples of Load (training samples during a training, 24/7 samples at the other
    times). [trainings]: the start and end of each training.
    """

    def __init__(self, recorded: Mapping[date, Night], activity: Iterable[Span], samples: Iterable[Sample],
                 trainings: Iterable[Interval], readiness_r: Mapping[date, float] | None = None,
                 met: Iterable[Sample] | None = None):
        self.recorded = dict(recorded)
        self.readiness_r = dict(readiness_r or {})
        self.met_by_date: dict[date, list[Sample]] = {}
        for ts, m in sorted(met or ()):
            self.met_by_date.setdefault(ts.date(), []).append((ts, m))
        self.activity = sorted(activity)
        self.starts = [s for s, _, _ in self.activity]
        self.by_date: dict[date, list[Sample]] = {}
        for ts, hr in sorted(samples):
            self.by_date.setdefault(ts.date(), []).append((ts, hr))
        self.trainings = sorted(trainings)
        self._nights: dict[date, Night | None] = {}
        self._rest: dict[date, list[Sample]] = {}

    def spans(self, lo: datetime, hi: datetime) -> list[Span]:
        """The activity spans that start before [hi], from the span that holds [lo]."""
        i = max(0, bisect.bisect_right(self.starts, lo) - 1)
        j = bisect.bisect_left(self.starts, hi)
        return self.activity[i:j]

    def activity_class(self, t: datetime) -> str | None:
        i = bisect.bisect_right(self.starts, t) - 1
        if i >= 0 and t < self.activity[i][1]:
            return self.activity[i][2]
        return None

    def night(self, x: date) -> Night | None:
        if x not in self._nights:
            n = self.recorded.get(x) or night_from_activity(
                x, self.spans(midnight(x) - timedelta(hours=6), midnight(x) + timedelta(hours=14)))
            if n is not None:
                n = replace(n, settle=settle_point(n.start, n.end, self.samples(x - timedelta(days=1)) + self.samples(x)))
            self._nights[x] = n
        return self._nights[x]

    def samples(self, x: date) -> list[Sample]:
        return self.by_date.get(x, [])

    def met(self, x: date) -> list[Sample]:
        """The MET samples of the date, sorted by time and then by value."""
        return self.met_by_date.get(x, [])

    def is_rest(self, ts: datetime) -> bool:
        """Awake (outside each night), in class SEDENTARY and outside a training."""
        for n in (self.night(ts.date()), self.night(ts.date() + timedelta(days=1))):
            if n is not None and n.start <= ts < n.end:
                return False
        if any(s <= ts < e for s, e in self.trainings):
            return False
        return self.activity_class(ts) == "SEDENTARY"

    def rest(self, x: date) -> list[Sample]:
        if x not in self._rest:
            self._rest[x] = [s for s in self.samples(x) if self.is_rest(s[0])]
        return self._rest[x]


def one_per_slot(samples: Iterable[Sample]) -> list[float]:
    """The first sample of each 5-minute slot of the clock."""
    seen: set[datetime] = set()
    out = []
    for ts, hr in samples:
        slot = ts.replace(minute=ts.minute - ts.minute % SLOT_MIN, second=0, microsecond=0)
        if slot not in seen:
            seen.add(slot)
            out.append(hr)
    return out


def rest_day(d: date, inp: Inputs) -> tuple[float, list[float]] | None:
    """The daytime resting heart rate, and the heart rates of all samples that it used."""
    days = [d - timedelta(days=i) for i in range(WINDOW_DAYS, 0, -1)]
    for window in (days, days + [d]):
        used = [s for x in window for s in inp.rest(x)]
        thin = one_per_slot(used)
        if len(thin) >= REST_MIN_SAMPLES:
            return median(thin), [hr for _, hr in used]
    return None


def durations(samples: Sequence[Sample]) -> list[float]:
    """The Δt of each sample in seconds: the time to the next sample, at most 10 minutes. The last: 0."""
    return [min((samples[i + 1][0] - ts).total_seconds(), MAX_GAP_S) if i + 1 < len(samples) else 0.0
            for i, (ts, _) in enumerate(samples)]


def efforts(d: date, inp: Inputs, hr_max: float | None, rest: float | None, limit: float | None,
            vo2max: float | None) -> list[Effort]:
    """The effort of each MET sample of the date (docs/scores.md, "Load", steps 1 to 5)."""
    mets = inp.met(d)
    hrs = inp.samples(d)
    hr_ts = [ts for ts, _ in hrs]
    use_hr = rest is not None and limit is not None and vo2max is not None and hr_max is not None and hr_max > rest
    out = []
    for i, (ts, m) in enumerate(mets):
        dt = min((mets[i + 1][0] - ts).total_seconds(), MET_GAP_S) if i + 1 < len(mets) else 0.0
        e = m
        if use_hr:
            j = bisect.bisect_right(hr_ts, ts) - 1
            if j >= 0 and (ts - hr_ts[j]).total_seconds() <= MAX_GAP_S and hrs[j][1] > limit:
                x = clamp((hrs[j][1] - rest) / (hr_max - rest), 0, 1)
                e = max(m, 1 + x * (vo2max / 3.5 - 1))
        out.append(Effort(ts, dt, m, e))
    return out


def day_load(eff: Sequence[Effort]) -> tuple[int, float, float] | None:
    """Load, A and H of the date (docs/scores.md, "Load", steps 6 to 9). None without MET samples."""
    if not eff:
        return None
    a = sum(max(0.0, f.e - 1) * f.dt for f in eff) / 3600
    h = sum((max(0.0, f.e - 1) - max(0.0, f.met - 1)) * f.dt for f in eff) / 3600
    return int(clamp(round_half_up(100 * a / LOAD_FULL_MET_H), 0, 100)), a, h


class Load:
    """L at a time t: the full Δt of each sample before t, but only the part before t of the last sample.

    A sample ends before the next sample starts, thus only the last sample before t can be in progress.
    The sums run in the order of the samples, as in Energy.kt.
    """

    def __init__(self, eff: Sequence[Effort], vo2max: float):
        self.ts = [f.ts for f in eff]
        self.dts = [f.dt for f in eff]
        self.mawt: list[float | None] = []
        for f in eff:
            x = clamp((f.e - 1) / (vo2max / 3.5 - 1), 0, 1)
            self.mawt.append(mawt(x) if x >= X_MIN else None)
        self.full = [0.0]  # full[i]: the sum of the samples before sample i
        for dt, m in zip(self.dts, self.mawt):
            self.full.append(self.full[-1] + (dt / 3600 / m if m is not None else 0.0))

    def at(self, t: datetime) -> float:
        j = bisect.bisect_left(self.ts, t)  # the samples before t: 0 .. j − 1
        if j == 0:
            return 0.0
        m = self.mawt[j - 1]
        if m is None:
            return self.full[j - 1]
        part = min(self.dts[j - 1], (t - self.ts[j - 1]).total_seconds())
        return self.full[j - 1] + part / 3600 / m


def first_night(d: date, inp: Inputs) -> Night | None:
    """The first night of the run of nights without a missing date that ends at [d], at most 7 nights."""
    if inp.night(d) is None:
        return None
    k = 0
    while k + 1 < RUN_NIGHTS and inp.night(d - timedelta(days=k + 1)) is not None:
        k += 1
    return inp.night(d - timedelta(days=k))


def energy_day(d: date, inp: Inputs, hr_max: float | None, until: datetime | None = None,
               rest_hr: float | None = None, raised_limit: float | None = None,
               vo2max: float | None = None) -> Result:
    """Energy and Load of the date [d]. [hr_max]: the max of the TRIMP. [vo2max]: for MET_hr and L.

    [until]: the end of the curve, for the screen. Without it, the curve ends at the last sample of the date.
    [rest_hr], [raised_limit]: known values of the score row, for the screen. Then the raised heart rate is not
    calculated.
    """
    res = Result()
    night = inp.night(d)
    day = inp.samples(d)
    last_sample = day[-1][0] if day else None
    load_from = night.end if night else midnight(d)

    if rest_hr is None:
        rest = rest_day(d, inp)
        if rest is not None:
            rest_hr, used = rest
            med = median(used)
            spread = max(1.4826 * median([abs(v - med) for v in used]), RAISED_SPREAD_FLOOR)
            raised_limit = med + 2 * spread
            load_samples = [s for s in day if s[0] >= load_from]
            raised = 0.0
            for (ts, hr), dt in zip(load_samples, durations(load_samples)):
                if hr > raised_limit and inp.is_rest(ts):
                    raised += dt
            res.raised_hr_min = raised / 60
    res.rest_day_hr = rest_hr
    res.hr_raised_limit = raised_limit if rest_hr is not None else None
    res.efforts = efforts(d, inp, hr_max, rest_hr, res.hr_raised_limit, vo2max)
    if (dl := day_load(res.efforts)) is not None:
        res.load, res.active_met_h, res.hr_met_h = dl
    load = Load([f for f in res.efforts if f.ts >= load_from], vo2max) \
        if vo2max is not None and vo2max > 3.5 and res.efforts else None
    if load is not None and last_sample is not None:
        res.physical_load = load.at(last_sample)

    first = first_night(d, inp)
    end = until or last_sample
    if first is None or end is None:
        return res
    nights = [n for i in range((d - first.date).days + 2) if (n := inp.night(first.date + timedelta(days=i)))]
    fill = {n.date: fill_factor(inp.readiness_r.get(n.date)) for n in nights}
    for p in curve(first.end, nights, end, fill):
        if p.ts.date() != d:
            continue
        if load is not None and p.ts >= load_from:
            p.load = D * load.at(p.ts)
        # Method version 4: no body clock and no inertia in the battery.
        p.energy = battery(p.reservoir - p.load)
        res.curve.append(p)

    if last_sample is not None and night is not None:
        target = night.end  # the charge of the night
        at = next((p for p in res.curve if p.ts >= target), None)
        if at is not None and target <= last_sample:
            res.energy = round_half_up(at.energy)
        awake = [p.energy for p in res.curve if p.awake and load_from <= p.ts <= last_sample]
        if awake:
            res.energy_low = round_half_up(min(awake))
    return res


def asleep_minutes(nights: Iterable[Night]) -> dict[datetime, date]:
    """The minutes whose start is in a stage that is not "wake", with the date of their night."""
    out: dict[datetime, date] = {}
    for n in nights:
        for s, e in n.asleep:
            m = s.replace(second=0, microsecond=0)
            if m < s:
                m += timedelta(minutes=1)
            while m < e:
                out[m] = n.date
                m += timedelta(minutes=1)
    return out


def short_wake_minutes(nights: Iterable[Night]) -> set[datetime]:
    """The minutes that start in a short wake period (docs/scores.md, "Short wake periods"): a time of 60 s or
    less between two stages of sleep."""
    out: set[datetime] = set()
    end: datetime | None = None  # the end of the sleep up to now
    for s, e in sorted(i for n in nights for i in n.asleep):
        if end is not None and 0 < (s - end).total_seconds() <= SHORT_WAKE_S:
            m = end.replace(second=0, microsecond=0)
            if m < end:
                m += timedelta(minutes=1)
            if m < s:
                out.add(m)
        end = e if end is None else max(end, e)
    return out


def curve(start: datetime, nights: Iterable[Night], end: datetime, fill: Mapping[date, float] | None = None) -> list[Point]:
    """The SAFTE values of each minute from [start] to [end]. At [start] the reservoir is full.

    [fill]: the fill factor q of each night, by date. A night that is not in it has q = 1. Before the settle
    point of a night, the fill is PRE_SETTLE_FILL × q (method version 5). A short wake period does not start the
    delay again (method version 7).
    """
    nights = list(nights)
    asleep = asleep_minutes(nights)
    settles = {n.date: n.settle for n in nights}
    short = short_wake_minutes(nights)
    fill = fill or {}
    r = RC
    bout = 0  # asleep minutes since the sleep onset or the last long wake period
    si_end = 0.0  # the SI of the last asleep minute
    since: int | None = None  # awake minutes since the last asleep minute
    out: list[Point] = []
    m = start.replace(second=0, microsecond=0)
    if m < start:
        m += timedelta(minutes=1)
    while m <= end:
        c = body_clock(m)
        waking = 0.0
        if m in asleep:
            bout += 1
            si = clamp(-A_S * c + F * (RC - r), 0, SI_MAX)
            if bout > DELAY_MIN:
                q = fill.get(asleep[m], 1.0)
                settle = settles.get(asleep[m])
                if settle is not None and m < settle:
                    q = q * PRE_SETTLE_FILL
                r = min(RC, r + q * si)
            si_end = si
            since = 0
        else:
            if m not in short:
                bout = 0
            r = max(0.0, r - K)
            if since is not None:
                if since <= I_MIN and si_end > 0:
                    waking = -I_MAX * math.exp(-I_RATE * since / si_end)
                since += 1
        out.append(Point(m, 0.0, 100 * r / RC, c * (A1 + A2 * (RC - r) / RC), waking, 0.0, m not in asleep))
        m += timedelta(minutes=1)
    return out
