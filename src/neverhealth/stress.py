"""Stress while still (docs/scores.md, "Stress while still", method version 6). Information only.

5-minute periods from the beat-to-beat data of the band (PPI). A period counts as stress when the user is still
and awake, the heart rate is above the calm level of the user and the HRV (RMSSD) is below it. The calm level comes
from the calmest quarter of the still periods of the date and the 28 days before it.

Plain functions on plain inputs, so the shared test cases in tests/fixtures/scores/stress/ run them. The phone
has the same rules in Stress.kt. Keep the two copies the same.
"""

from __future__ import annotations

import math
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta

PERIOD_MIN = 5
MAX_ERROR_MS = 30.0
PPI_MIN_MS, PPI_MAX_MS = 333.0, 1500.0  # 40 to 180 bpm
MIN_BEATS = 150  # good beats in one period
MIN_PAIRS = 100  # pairs of successive beats for the RMSSD
PAIR_TOLERANCE_MS = 0.5  # the second beat starts where the first beat ends
DIFF_MAX = 0.2  # a difference of more than 20% of the mean PPI is an artefact
WINDOW_DAYS = 28
CALM_MIN_PERIODS = 100  # approximately 8 hours of still periods
CALM_HR_Q = 0.25  # the calm heart rate: the 25th percentile
CALM_RMSSD_Q = 0.75  # the calm RMSSD: the 75th percentile
HR_MARGIN = 5.0  # provisional: bpm above the calm heart rate
RMSSD_FACTOR = 0.8  # provisional: the RMSSD is below 80% of the calm RMSSD

# One interval of the band: (start, ppi_ms, error_ms, skin contact, offline). An offline interval is a gap in the
# recording, not a beat.
Beat = tuple[datetime, float, "float | None", "bool | None", "bool | None"]


@dataclass(frozen=True)
class Period:
    start: datetime
    hr: float
    rmssd: float


@dataclass
class Result:
    calm_hr: float | None = None
    calm_rmssd: float | None = None
    still_min: float | None = None
    stress_min: float | None = None
    stress: list[datetime] = field(default_factory=list)  # the starts of the stress periods


def good(b: Beat) -> bool:
    _, ppi, err, skin, offline = b
    return (skin is True and offline is not True and err is not None and err < MAX_ERROR_MS
            and PPI_MIN_MS <= ppi <= PPI_MAX_MS)


def median(xs: Sequence[float]) -> float:
    s = sorted(xs)
    n = len(s)
    return s[n // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2


def quantile(xs: Sequence[float], p: float) -> float:
    """Linear between the two nearest ranks (the default of numpy, R type 7)."""
    s = sorted(xs)
    h = (len(s) - 1) * p
    lo = math.floor(h)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (h - lo) * (s[hi] - s[lo])


def period_start(ts: datetime) -> datetime:
    return ts.replace(minute=ts.minute - ts.minute % PERIOD_MIN, second=0, microsecond=0)


def period(start: datetime, beats: list[Beat]) -> Period | None:
    """The period of the good beats [beats] (sorted by time), or None with too few beats or pairs."""
    if len(beats) < MIN_BEATS:
        return None
    ppi = [b[1] for b in beats]
    mean = sum(ppi) / len(ppi)
    squares = 0.0
    pairs = 0
    for a, b in zip(beats, beats[1:]):
        if abs((b[0] - a[0]) / timedelta(milliseconds=1) - a[1]) > PAIR_TOLERANCE_MS:
            continue
        d = b[1] - a[1]
        if abs(d) < DIFF_MAX * mean:
            squares += d * d
            pairs += 1
    if pairs < MIN_PAIRS:
        return None
    return Period(start, 60000 / median(ppi), math.sqrt(squares / pairs))


def periods(beats: Iterable[Beat]) -> list[Period]:
    """The valid periods of the beats of one record, sorted by start."""
    groups: dict[datetime, list[Beat]] = {}
    for b in beats:
        if good(b):
            groups.setdefault(period_start(b[0]), []).append(b)
    out = (period(s, sorted(bs, key=lambda b: b[0])) for s, bs in sorted(groups.items()))
    return [p for p in out if p is not None]


def calm(still: Sequence[Period]) -> tuple[float, float] | None:
    """The calm heart rate and the calm RMSSD of the still periods [still], or None with too few periods."""
    if len(still) < CALM_MIN_PERIODS:
        return None
    return quantile([p.hr for p in still], CALM_HR_Q), quantile([p.rmssd for p in still], CALM_RMSSD_Q)


def is_stress(p: Period, calm_hr: float, calm_rmssd: float) -> bool:
    return p.hr > calm_hr + HR_MARGIN and p.rmssd < RMSSD_FACTOR * calm_rmssd


def before(d: date, still: Mapping[date, Sequence[Period]]) -> list[Period]:
    """The still periods of the 28 days before [d]."""
    return [p for i in range(WINDOW_DAYS, 0, -1) for p in still.get(d - timedelta(days=i), ())]


def day(today: Sequence[Period] | None, before: Sequence[Period]) -> Result:
    """[today]: the still periods of the date, or None without a valid period on the date. [before]: the still
    periods of the 28 days before it."""
    if today is None:
        return Result()
    res = Result(still_min=float(PERIOD_MIN * len(today)))
    c = calm([*before, *today])
    if c is None:
        return res
    res.calm_hr, res.calm_rmssd = c
    res.stress = [p.start for p in today if is_stress(p, *c)]
    res.stress_min = float(PERIOD_MIN * len(res.stress))
    return res
