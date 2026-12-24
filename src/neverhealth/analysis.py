"""Analysis helpers on top of the DuckDB database (needs the `analysis` group:
`uv sync --group analysis`)."""

from __future__ import annotations

from collections.abc import Iterable, Sequence
from pathlib import Path

import duckdb
import pandas as pd

from .config import load_settings

# Daily metrics where a personal baseline makes sense.
BASELINE_METRICS = [
    "night_hrv_rmssd_ms", "night_hr_avg", "night_breathing_rate", "sleep_score", "sleep_s",
    "day_hr_min", "steps", "skin_temp_deviation_c",
]


def connect(db_path: str | Path | None = None) -> duckdb.DuckDBPyConnection:
    """Read-only connection; safe to keep open while `neverhealth sync` rebuilds."""
    path = Path(db_path) if db_path else load_settings().db_path
    if not path.exists():
        raise FileNotFoundError(f"{path} bestaat niet: draai eerst `uv run neverhealth sync` (of `demo`).")
    return duckdb.connect(str(path), read_only=True)


def query(con: duckdb.DuckDBPyConnection, sql: str, params: Sequence[object] | None = None) -> pd.DataFrame:
    return con.execute(sql, params or []).df()


def load_daily(con: duckdb.DuckDBPyConnection) -> pd.DataFrame:
    df = query(con, "SELECT * FROM daily ORDER BY date")
    df["date"] = pd.to_datetime(df["date"])
    df = df.set_index("date").asfreq("D")  # missing days become NaN rows, so shifts are day-exact
    df["weekday"] = df.index.day_name()
    df["weekend"] = df.index.dayofweek >= 5
    df["sleep_h"] = df["sleep_s"] / 3600
    return df


def with_baseline(
    df: pd.DataFrame, cols: Iterable[str] = BASELINE_METRICS, window: int = 28, min_periods: int = 7
) -> pd.DataFrame:
    """Add <col>_base (rolling mean of the *previous* `window` days), <col>_sd and
    <col>_z (today's deviation in baseline SDs). Today never sits in its own baseline."""
    out = df.copy()
    for col in cols:
        if col not in out:
            continue
        hist = out[col].shift(1).rolling(window, min_periods=min_periods)
        out[f"{col}_base"] = hist.mean()
        out[f"{col}_sd"] = hist.std()
        out[f"{col}_z"] = (out[col] - out[f"{col}_base"]) / out[f"{col}_sd"]
    return out


def lagged_spearman(df: pd.DataFrame, driver: str, outcome: str, lags: Iterable[int] = range(0, 4)) -> pd.DataFrame:
    """Spearman correlation between driver on day t and outcome on day t+lag."""
    from scipy.stats import spearmanr

    rows = []
    for lag in lags:
        pair = pd.concat([df[driver], df[outcome].shift(-lag)], axis=1).dropna()
        if len(pair) < 8:
            rows.append({"lag": lag, "rho": None, "p": None, "n": len(pair)})
            continue
        rho, p = spearmanr(pair.iloc[:, 0], pair.iloc[:, 1])
        rows.append({"lag": lag, "rho": float(rho), "p": float(p), "n": len(pair)})
    return pd.DataFrame(rows).set_index("lag")


def sleep_regularity(df: pd.DataFrame) -> dict[str, float]:
    """Sleep timing consistency: SD of bedtime/midpoint (hours) and social jetlag
    (mean weekend midpoint minus mean weekday midpoint)."""
    s = df.dropna(subset=["midpoint_h"])
    weekend = s["weekend"].astype(bool)
    return {
        "bedtime_sd_h": float(s["bedtime_h"].std()),
        "midpoint_sd_h": float(s["midpoint_h"].std()),
        "social_jetlag_h": float(s.loc[weekend, "midpoint_h"].mean() - s.loc[~weekend, "midpoint_h"].mean()),
        "nights": float(len(s)),
    }


def hr_by_hour(con: duckdb.DuckDBPyConnection, days: int = 60) -> pd.DataFrame:
    """Mean continuous HR per (date, hour of day), wide: rows=hour, columns=date."""
    df = query(
        con,
        """
        SELECT date, hour(ts) AS hour, avg(hr) AS hr
        FROM continuous_hr
        WHERE date >= (SELECT max(date) FROM continuous_hr) - ?::INTEGER
        GROUP BY ALL
        """,
        [days],
    )
    return df.pivot(index="hour", columns="date", values="hr").sort_index()


def exercise_hr(con: duckdb.DuckDBPyConnection, exercise_id: str) -> pd.DataFrame:
    return query(
        con,
        "SELECT ts, t_offset_s, value AS hr FROM exercise_samples "
        "WHERE exercise_id = ? AND sample_name = 'heart_rate' ORDER BY t_offset_s",
        [exercise_id],
    )
