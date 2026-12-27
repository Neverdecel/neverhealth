"""`neverhealth test-constants`: test the provisional constants of the scores on the data of the user.

The method is in docs/scores.md, "Test the provisional constants". Two questions for each constant:

1. Evidence: does the data show the effect that the constant assumes? A regression for each effect, fixed before
   any data was seen, with errors that allow for days that resemble each other (HAC) and one Holm correction.
2. Weight: how much do the scores change with a different value?

A test shows that an effect exists. It does not give the value of the constant. The report holds only counts,
standardised effects and changes of scores, never a measured value. Nothing here changes a score.
"""

from __future__ import annotations

import math
from collections.abc import Callable, Iterator, Mapping, Sequence
from contextlib import contextmanager
from dataclasses import dataclass, replace
from datetime import date, datetime, timedelta
from typing import Any

import pandas as pd

from . import body, energy, scores, stress

MIN_DAYS = 42  # 6 weeks: with less data, no conclusion (health-analysis skill, rule 4)
ALPHA = 0.05
SMALL = 0.2  # an effect below 0.2 SD of the outcome for 1 SD of the driver has no practical meaning
HAC_LAGS = 3
WEIGHT_DAYS = 60  # the newest days that the weight uses
EXCLUDED_TAGS = {"ziek", "alcohol"}  # these change both the driver and the outcome


# --- Question 1: evidence -------------------------------------------------------------------------


@dataclass(frozen=True)
class Test:
    key: str
    constant: str
    question: str
    driver: str
    outcome: str
    controls: tuple[str, ...]
    sign: int  # the direction of the outcome that means "the effect exists"
    exists_supports: bool = True  # False: the rule assumes that the effect does NOT exist


# The outcome is always a signal that does not use the constant: the HRV of the next night, or the heart rate of the
# day while still and awake. "prev" is the same signal one step earlier, because people train when they are fresh.
TESTS = (
    Test("D", "D = 10", "Geeft een dag met meer inspanning een lagere HRV in de volgende nacht?",
         "load", "hrv_next", ("hrv", "asleep_next", "weekend", "trend"), -1),
    Test("k", "k = 1/6", "Geeft een nacht onder je normaal een hogere hartslag in rust op de dag erna?",
         "below", "still_hr", ("still_hr_prev", "asleep", "weekend", "trend"), +1),
    Test("fill", "vulfactor 0,5", "Geeft meer slaap vóór het tot rust komen een hogere hartslag in rust op de dag erna?",
         "unsettled", "still_hr", ("below", "still_hr_prev", "asleep", "weekend", "trend"), +1),
    Test("wake", "korte wakkere periode 60 s",
         "Geven meer korte wakkere periodes een hogere hartslag in rust op de dag erna?",
         "short_wakes", "still_hr", ("still_hr_prev", "asleep", "weekend", "trend"), +1, exists_supports=False),
    Test("stress", "stressgrenzen 5 bpm en 0,8", "Geeft een dag met meer stress in rust een lagere HRV in de volgende nacht?",
         "stress", "hrv_next", ("load", "hrv", "asleep_next", "weekend", "trend"), -1),
)


@dataclass(frozen=True)
class Outcome:
    test: Test
    n: int
    effect: float | None = None  # SD of the outcome for 1 SD of the driver
    low: float | None = None  # the 95% interval of the effect
    high: float | None = None
    p: float | None = None
    p_holm: float | None = None
    why: str | None = None  # the reason that there is no result

    @property
    def verdict(self) -> str:
        """"none", "exists", "opposite", "small" or "open"."""
        if self.effect is None or self.p_holm is None or self.low is None or self.high is None:
            return "none"
        if self.p_holm < ALPHA:
            return "exists" if self.effect * self.test.sign > 0 else "opposite"
        # The complete interval is below a practical effect in the expected direction.
        worst = self.high if self.test.sign > 0 else -self.low
        return "small" if worst < SMALL else "open"


def fit(frame: pd.DataFrame, test: Test) -> Outcome:
    """The effect of the driver on the outcome, with the controls. All continuous columns are in SD."""
    import statsmodels.api as sm

    cols = [test.outcome, test.driver, *test.controls]
    df = frame[~frame["excluded"]][cols].astype(float).dropna()
    n = len(df)
    if n < MIN_DAYS:
        return Outcome(test, n, why=f"te weinig dagen: {n} van {MIN_DAYS}")
    if df[test.driver].std() < 1e-9 or df[test.outcome].std() < 1e-9:
        return Outcome(test, n, why="geen variatie in de data")
    keep = [c for c in cols if df[c].std() >= 1e-9]
    z = (df[keep] - df[keep].mean()) / df[keep].std()
    # HAC needs the days in order. Missing days make some neighbours further apart, thus the errors are approximate.
    res = sm.OLS(z[test.outcome], sm.add_constant(z.drop(columns=test.outcome))).fit(
        cov_type="HAC", cov_kwds={"maxlags": HAC_LAGS, "use_correction": True}, use_t=True)
    low, high = res.conf_int(ALPHA).loc[test.driver]
    return Outcome(test, n, float(res.params[test.driver]), float(low), float(high), float(res.pvalues[test.driver]))


def holm(ps: Sequence[float], m: int) -> list[float]:
    """The p-values of Holm for [m] tests."""
    out = [0.0] * len(ps)
    top = 0.0
    for rank, i in enumerate(sorted(range(len(ps)), key=lambda i: ps[i])):
        top = max(top, min(1.0, ps[i] * (m - rank)))
        out[i] = top
    return out


def evidence(frame: pd.DataFrame) -> list[Outcome]:
    out = [fit(frame, t) for t in TESTS]
    done = [i for i, o in enumerate(out) if o.p is not None]
    # Always correct for all tests, also when some have no data yet: a later run then has the same limit.
    for i, p in zip(done, holm([out[i].p for i in done], len(TESTS))):  # type: ignore[misc]
        out[i] = replace(out[i], p_holm=p)
    return out


def _short_wakes(n: energy.Night) -> int:
    spans = sorted(n.asleep)
    gaps = ((b[0] - a[1]).total_seconds() for a, b in zip(spans, spans[1:]))
    return sum(1 for g in gaps if 0 < g <= energy.SHORT_WAKE_S)


def _unsettled(n: energy.Night) -> float | None:
    """The part of the sleep before the settle point."""
    total = sum((e - s).total_seconds() for s, e in n.asleep)
    if n.settle is None or total <= 0:
        return None
    return sum(max(0.0, (min(e, n.settle) - s).total_seconds()) for s, e in n.asleep) / total


def day_frame(rows: Mapping[date, Mapping[str, Any]], inp: energy.Inputs, tags: Mapping[date, set[str]]) -> pd.DataFrame:
    """One row for each date, without gaps in the dates. A missing value stays empty."""
    if not rows:
        return pd.DataFrame()
    first, last = min(rows), max(rows)
    out = []
    for i in range((last - first).days + 1):
        d = first + timedelta(days=i)
        row = rows.get(d, {})
        night = inp.recorded.get(d)
        still = [hr for ts, hr in inp.rest(d) if ts >= night.end] if night is not None else []
        hrv, r, asleep = row.get("hrv_ms"), row.get("readiness_r"), row.get("asleep_s")
        still_min, stress_min = row.get("still_min"), row.get("stress_min")
        bad = {x for k in (0, 1) for x in tags.get(d + timedelta(days=k), ())}
        out.append({
            "date": d, "excluded": bool(bad & EXCLUDED_TAGS), "weekend": float(d.isoweekday() >= 6), "trend": float(i),
            "load": row.get("physical_load"),
            "hrv": math.log(hrv) if hrv else None,
            "asleep": asleep / 3600 if asleep else None,
            "below": max(0.0, -r) if r is not None else None,
            "still_hr": energy.median(still) if len(still) >= 12 else None,  # 1 hour or more
            "unsettled": _unsettled(inp.night(d)) if night is not None else None,
            "short_wakes": _short_wakes(night) / (asleep / 3600) if night is not None and night.asleep and asleep else None,
            "stress": stress_min / still_min if stress_min is not None and still_min else None,
        })
    df = pd.DataFrame(out).set_index("date")
    df["hrv_next"] = df["hrv"].shift(-1)
    df["asleep_next"] = df["asleep"].shift(-1)
    df["still_hr_prev"] = df["still_hr"].shift(1)
    return df


# --- Question 2: weight ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Weight:
    label: str
    score: str
    days: int
    typical: float | None  # the median change
    large: float | None  # 9 of 10 days change by this or less
    words: int | None = None  # the days on which the word on the screen changes


@contextmanager
def constant(module: Any, name: str, value: float) -> Iterator[None]:
    old = getattr(module, name)
    setattr(module, name, value)
    try:
        yield
    finally:
        setattr(module, name, old)


def _energy_word(v: int) -> str:
    return "Plenty" if v > 60 else "Fair" if v > 20 else "Low"


def _change(label: str, score: str, pairs: Sequence[tuple[float, float]], word: Callable[[Any], str] | None = None) -> Weight:
    diffs = [abs(a - b) for a, b in pairs]
    if not diffs:
        return Weight(label, score, 0, None, None)
    return Weight(label, score, len(diffs), energy.median(diffs), stress.quantile(diffs, 0.9),
                  sum(1 for a, b in pairs if word(a) != word(b)) if word else None)


ENERGY_VALUES = (
    ("D 5", "D", 5.0), ("D 20", "D", 20.0),
    ("k 1/12", "K_FILL", 1 / 12), ("k 1/3", "K_FILL", 1 / 3),
    ("vulfactor 0,25", "PRE_SETTLE_FILL", 0.25), ("vulfactor 1 (geen effect)", "PRE_SETTLE_FILL", 1.0),
    ("korte wakkere periode 0 s", "SHORT_WAKE_S", 0.0), ("korte wakkere periode 120 s", "SHORT_WAKE_S", 120.0),
    ("marge 2 bpm", "SETTLE_MARGIN", 2.0), ("marge 5 bpm", "SETTLE_MARGIN", 5.0),
)
STRESS_VALUES = (("stress 3 bpm en 0,9", 3.0, 0.9), ("stress 10 bpm en 0,7", 10.0, 0.7))


def energy_low(rows: Mapping[date, Mapping[str, Any]], inp: energy.Inputs, vo2: Mapping[date, float | None],
               days: Sequence[date]) -> dict[date, int]:
    """The lowest Energy of each day, with the constants of this moment."""
    inp._nights.clear()  # the settle point depends on a constant
    out = {}
    for d in days:
        r = rows[d]
        e = energy.energy_day(d, inp, r["hr_max"], rest_hr=r["rest_day_hr"], raised_limit=r["hr_raised_limit"], vo2max=vo2[d])
        if e.energy_low is not None:
            out[d] = e.energy_low
    return out


def sleep_scores(nights: Mapping[date, scores.Night], inp: energy.Inputs, days: Sequence[date]) -> dict[date, int]:
    inp._nights.clear()
    out = {}
    for d in days:
        en = inp.night(d)
        if d not in nights or en is None:
            continue
        s = scores.sleep(replace(nights[d], settle_min=en.settle_min), scores.window(nights, d)).score
        if s is not None:
            out[d] = s
    return out


def weights(con: Any, rows: Mapping[date, Mapping[str, Any]], nights: Mapping[date, scores.Night], inp: energy.Inputs,
            vo2: Mapping[date, float | None]) -> list[Weight]:
    days = [d for d in sorted(rows) if rows[d]["energy_low"] is not None][-WEIGHT_DAYS:]
    base, base_sleep = energy_low(rows, inp, vo2, days), sleep_scores(nights, inp, days)
    out = []
    for label, name, value in ENERGY_VALUES:
        with constant(energy, name, value):
            other = energy_low(rows, inp, vo2, days)
            out.append(_change(label, "Energy (laagste)", [(base[d], other[d]) for d in days if d in base and d in other], _energy_word))
            if name == "SETTLE_MARGIN":
                other = sleep_scores(nights, inp, days)
                out.append(_change(label, "Sleep", [(base_sleep[d], other[d]) for d in days if d in base_sleep and d in other]))
    inp._nights.clear()
    # The part of the still time that counts as stress, in percent points.
    parts: dict[str, list[tuple[float, float]]] = {label: [] for label, _, _ in STRESS_VALUES}
    for d in [d for d in sorted(rows) if rows[d]["calm_hr"] is not None][-WEIGHT_DAYS:]:
        still = [p for p in stress.periods(scores._beats(con, d)) if inp.is_rest(p.start)]
        calm = rows[d]["calm_hr"], rows[d]["calm_rmssd"]
        if not still:
            continue
        now = sum(stress.is_stress(p, *calm) for p in still)
        for label, margin, factor in STRESS_VALUES:
            with constant(stress, "HR_MARGIN", margin), constant(stress, "RMSSD_FACTOR", factor):
                then = sum(stress.is_stress(p, *calm) for p in still)
            parts[label].append((100 * now / len(still), 100 * then / len(still)))
    return out + [_change(label, "stress (% van stil)", pairs) for label, pairs in parts.items()]


# --- The report -----------------------------------------------------------------------------------


def _conclusion(o: Outcome) -> str:
    v = o.verdict
    if v == "none":
        return f"geen uitspraak ({o.why})"
    if v == "open":
        return "onbeslist: de data kan het effect niet aantonen en niet uitsluiten"
    if v == "small":
        text = "geen effect van betekenis"
    else:
        text = "effect aangetoond" if v == "exists" else "effect in de omgekeerde richting"
    against = (v == "exists") != o.test.exists_supports
    return f"{text}: {'spreekt tegen' if against else 'steunt'} de constante"


def _nl(v: float) -> str:
    return f"{v:+.2f}".replace(".", ",")


def load(con: Any, settings: Sequence[Mapping[str, Any]]) -> tuple[Any, ...]:
    """The score rows, the nights, the inputs of Energy, the VO2max of each date and the tags of each date."""
    cols = [name for name, _ in scores.SCORE_COLUMNS]
    rows = {r[0]: dict(zip(cols, r)) for r in con.execute(f"SELECT {', '.join(cols)} FROM scores").fetchall()}
    nights = scores._nights(con)
    inp = scores.energy_inputs(con, nights, scores._trainings(con), scores._hr_by_day(con))
    snapshots = scores._snapshots(con)
    vo2 = {d: body.on(body.base_on(snapshots, d), settings, d)["vo2Max"] for d in rows}
    tags: dict[date, set[str]] = {}
    for d, ts in con.execute("SELECT date, tags FROM note_days").fetchall():
        tags.setdefault(d, set()).update(ts or ())
    return rows, nights, inp, vo2, tags


def report(con: Any, settings: Sequence[Mapping[str, Any]] = ()) -> str:
    rows, nights, inp, vo2, tags = load(con, settings)
    old = {r["method"] for r in rows.values()} - {scores.METHOD_VERSION}
    if old:
        raise SystemExit("De database heeft scores van een oudere methode. Draai eerst: uv run neverhealth build")
    results = evidence(day_frame(rows, inp, tags))
    lines = ["Test van de voorlopige constanten (methode: docs/scores.md, Test the provisional constants).",
             "Dit rapport verandert geen score en toont geen gemeten waarden.", "",
             "1. Bewijs: laat je data het effect zien dat de constante aanneemt?"]
    for o in results:
        lines += ["", f"  {o.test.constant}", f"    {o.test.question}", f"    {_conclusion(o)}"]
        if o.effect is not None:
            lines.append(f"    effect {_nl(o.effect)} SD (95%: {_nl(o.low or 0.0)} tot {_nl(o.high or 0.0)}), "
                         f"{o.n} dagen, p na correctie {o.p_holm:.3f}".replace("0.", "0,"))
    lines += ["", "  Een aangetoond effect zegt dat de constante niet 0 hoort te zijn. Het zegt niet welke waarde klopt.",
              "  De marge van 3 bpm heeft geen eigen test: alleen deel 2.", "",
              f"2. Gewicht: hoeveel verandert een score met een andere waarde? (laatste {WEIGHT_DAYS} dagen)", "",
              f"  {'andere waarde':<30}{'score':<21}{'dagen':>6}{'mediaan':>9}{'9 op 10':>9}{'ander woord':>13}"]
    for w in weights(con, rows, nights, inp, vo2):
        if w.typical is None:
            lines.append(f"  {w.label:<30}{w.score:<21}{0:>6}{'–':>9}{'–':>9}{'–':>13}")
            continue
        word = "" if w.words is None else f"{w.words} dagen"
        lines.append(f"  {w.label:<30}{w.score:<21}{w.days:>6}{w.typical:>9.1f}{w.large:>9.1f}{word:>13}")
    return "\n".join(lines)
