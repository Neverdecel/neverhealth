"""Find days that deviate from the personal baseline, grouped into episodes.

Baseline per metric = median of the previous 28 days, spread = 1.4826 * MAD
(robust: a few sick days in the window do not widen it), with a floor so a very
stable metric does not flag tiny changes. A metric is flagged when it is at
least THRESHOLD spreads off in the unfavourable direction and the baseline has
at least MIN_BASELINE_DAYS values (SQL view `day_flags`).

With six metrics, single flags at 2 SD happen by chance almost weekly, so a day
only *alerts* (and is asked about) when one metric is off by STRONG_Z or more,
or at least MIN_METRICS metrics are flagged together. By chance alone that is
roughly half a dozen days a year.

All metrics come from the table `scores`, thus build.py makes these views after it. The phone has the same columns in
its score rows, and Periods.kt has the same rules: the two find the same periods. Both run
tests/fixtures/periods/cases.json. The sleep metric is the own Sleep score, not the one of the Polar cloud.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import date, timedelta
from typing import Any

from .notes import Note

THRESHOLD = 2.0
STRONG_Z = 3.0
MIN_METRICS = 2
MIN_BASELINE_DAYS = 14
WINDOW_DAYS = 28
MAX_GAP_DAYS = 2
# A value exactly on a limit counts, also when the last digit of a calculation differs between the laptop and the phone.
EPS = 1e-9


@dataclass(frozen=True)
class Metric:
    name: str
    expr: str  # SQL expression on the table `scores`
    label: str
    unit: str
    direction: int  # +1: higher is worse, -1: lower is worse
    min_spread: float
    decimals: int = 0
    night: bool = True  # belongs to the night ending on the date


METRICS = [
    Metric("night_hrv", "hrv_ms", "HRV 's nachts", "ms", -1, 3.0),
    Metric("night_hr", "rhr_bpm", "hartslag 's nachts", "bpm", +1, 1.5),
    Metric("night_breathing", "resp_rate", "ademhaling 's nachts", "/min", +1, 0.4, 1),
    # The own Sleep score (docs/scores.md). Polar's sleep score comes from the Polar cloud: the band route has none.
    Metric("sleep", "sleep", "Sleep-score", "", -1, 4.0),
    Metric("sleep_duration", "asleep_s / 3600.0", "slaapduur", "u", -1, 0.4, 1),
    # The temperature itself, not the deviation of Polar: the band gives no deviation (docs/scores.md, "Unusual periods").
    Metric("skin_temp", "skin_temp_c", "huidtemperatuur", "°C", +1, 0.15, 1),
]
BY_NAME = {m.name: m for m in METRICS}


def views_sql() -> str:
    arms = [
        f"""
        SELECT date, '{m.name}' AS metric, {m.direction} AS direction, {m.expr} AS value,
               median({m.expr}) OVER w AS baseline,
               greatest(1.4826 * mad({m.expr}) OVER w, {m.min_spread}) AS spread,
               count({m.expr}) OVER w AS n_baseline
        FROM scores
        WINDOW w AS (ORDER BY date RANGE BETWEEN INTERVAL {WINDOW_DAYS} DAYS PRECEDING AND INTERVAL 1 DAY PRECEDING)"""
        for m in METRICS
    ]
    return f"""
CREATE VIEW day_baselines AS {' UNION ALL '.join(arms)};

CREATE VIEW day_flags AS
SELECT date, metric, value, baseline, spread, (value - baseline) / spread AS z, n_baseline
FROM day_baselines
WHERE value IS NOT NULL AND n_baseline >= {MIN_BASELINE_DAYS}
  AND direction * (value - baseline) / spread >= {THRESHOLD - EPS};
"""


@dataclass(frozen=True)
class Flag:
    date: date
    metric: Metric
    value: float
    baseline: float
    z: float

    def describe(self) -> str:
        m, d = self.metric, self.metric.decimals
        return f"{m.label} {self.value:.{d}f} {m.unit}".rstrip() + f"  (normaal {self.baseline:.{d}f}, {self.z:+.1f}σ)"


@dataclass
class Episode:
    start: date
    end: date
    flags: list[Flag] = field(default_factory=list)
    notes: list[Note] = field(default_factory=list)

    @property
    def days(self) -> int:
        return (self.end - self.start).days + 1

    @property
    def annotated(self) -> bool:
        return bool(self.notes)

    @property
    def severity(self) -> float:
        return max(abs(f.z) for f in self.flags)

    def worst_per_metric(self) -> list[Flag]:
        worst: dict[str, Flag] = {}
        for f in self.flags:
            if f.metric.name not in worst or abs(f.z) > abs(worst[f.metric.name].z):
                worst[f.metric.name] = f
        return sorted(worst.values(), key=lambda f: -abs(f.z))

    def describe(self) -> list[str]:
        return [f.describe() for f in self.worst_per_metric()]


def load_flags(con: Any) -> list[Flag]:
    rows = con.execute("SELECT date, metric, value, baseline, z FROM day_flags ORDER BY date").fetchall()
    return [Flag(d, BY_NAME[m], v, b, z) for d, m, v, b, z in rows if m in BY_NAME]


def alert_days(flags: list[Flag]) -> set[date]:
    by_day: dict[date, list[Flag]] = {}
    for f in flags:
        by_day.setdefault(f.date, []).append(f)
    return {
        d for d, fs in by_day.items()
        if max(abs(f.z) for f in fs) >= STRONG_Z - EPS or len({f.metric.name for f in fs}) >= MIN_METRICS
    }


def episodes(flags: list[Flag], notes: list[Note], max_gap_days: int = MAX_GAP_DAYS) -> list[Episode]:
    """Group alert days that are at most `max_gap_days` apart (a normal day in the
    middle of a cold does not split it) and attach overlapping notes."""
    alerts = alert_days(flags)
    out: list[Episode] = []
    for flag in sorted((f for f in flags if f.date in alerts), key=lambda f: f.date):
        if out and (flag.date - out[-1].end).days <= max_gap_days:
            out[-1].end = max(out[-1].end, flag.date)
            out[-1].flags.append(flag)
        else:
            out.append(Episode(flag.date, flag.date, [flag]))
    for ep in out:
        ep.notes = [n for n in notes if n.covers(ep.start, ep.end)]
    return out


def open_episodes(eps: list[Episode], *, today: date | None = None, recent_days: int = 21) -> list[Episode]:
    """Unannotated episodes recent enough that you might still remember them."""
    cutoff = (today or date.today()) - timedelta(days=recent_days)
    return [e for e in eps if not e.annotated and e.end >= cutoff]
