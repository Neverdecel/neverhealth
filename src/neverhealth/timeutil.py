"""Time parsing for AccessLink payloads.

Convention for every timestamp column in the database: naive *local wall-clock*
time (the time on the user's wrist), because daily rhythm is what we analyse.

- Timestamps with an explicit offset (e.g. sleep_start_time "...+01:00") keep
  their wall-clock value; the offset is the local offset at that moment.
- Timestamps that Polar documents as UTC (SleepWise, biosensing) or that end
  in "Z" are converted, using Polar's own offset when the record carries one,
  otherwise NEVERHEALTH_TZ (default: the system time zone).
- Naive timestamps without such a note are already local.
"""

from __future__ import annotations

import os
import re
from datetime import date, datetime, time, timedelta, timezone, tzinfo
from zoneinfo import ZoneInfo

_DURATION = re.compile(
    r"^P(?:(?P<d>\d+(?:\.\d+)?)D)?"
    r"(?:T(?:(?P<h>\d+(?:\.\d+)?)H)?(?:(?P<m>\d+(?:\.\d+)?)M)?(?:(?P<s>\d+(?:\.\d+)?)S)?)?$"
)


def duration_s(value: str | float | int | None) -> float | None:
    """ISO-8601 duration ("PT1H2M3.5S") to seconds."""
    if value is None:
        return None
    if isinstance(value, (int, float)):
        return float(value)
    match = _DURATION.match(value.strip())
    if not match or value.strip() in ("P", "PT"):
        return None
    d, h, m, s = (float(match.group(k) or 0) for k in "dhms")
    return d * 86400 + h * 3600 + m * 60 + s


def local_tz() -> tzinfo:
    name = os.environ.get("NEVERHEALTH_TZ")
    if name:
        return ZoneInfo(name)
    tz = datetime.now().astimezone().tzinfo
    assert tz is not None
    return tz


def _parse(value: str) -> datetime:
    s = value.strip()
    if s.endswith("Z"):
        s = s[:-1] + "+00:00"
    return datetime.fromisoformat(s)


def wallclock(value: str | None) -> datetime | None:
    """Timestamp string to naive local wall-clock time."""
    if not value:
        return None
    dt = _parse(value)
    if dt.tzinfo is None:
        return dt
    if dt.utcoffset() == timedelta(0) and value.strip().endswith("Z"):
        return dt.astimezone(local_tz()).replace(tzinfo=None)
    return dt.replace(tzinfo=None)


def utc_to_local(value: str | None, offset_minutes: int | None = None) -> datetime | None:
    """A timestamp Polar documents as UTC to naive local time."""
    if not value:
        return None
    dt = _parse(value)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    if offset_minutes is not None:
        return (dt.astimezone(timezone.utc) + timedelta(minutes=offset_minutes)).replace(tzinfo=None)
    return dt.astimezone(local_tz()).replace(tzinfo=None)


def epoch_to_local(seconds: int | float | None, offset_minutes: int | None = None) -> datetime | None:
    if seconds is None:
        return None
    dt = datetime.fromtimestamp(float(seconds), tz=timezone.utc)
    if offset_minutes is not None:
        return (dt + timedelta(minutes=offset_minutes)).replace(tzinfo=None)
    return dt.astimezone(local_tz()).replace(tzinfo=None)


def time_of_day(value: str) -> timedelta:
    """"HH:MM" or "HH:MM:SS(.fff)" to an offset from midnight."""
    parts = value.strip().split(":")
    hours, minutes = int(parts[0]), int(parts[1])
    seconds = float(parts[2]) if len(parts) > 2 else 0.0
    return timedelta(hours=hours, minutes=minutes, seconds=seconds)


def anchor(ref: datetime, tod: str, slack: timedelta = timedelta(hours=2)) -> datetime:
    """Place a time-of-day key (as used in hypnograms and night samples) on the
    timeline: the first occurrence at or after ``ref - slack``."""
    t = datetime.combine(ref.date(), time()) + time_of_day(tod)
    if t < ref - slack:
        t += timedelta(days=1)
    return t


def night_ref(night_date: date) -> datetime:
    """Fallback anchor for night samples when the sleep start is unknown: noon of
    the previous day, so evening keys land on the evening before the night's date."""
    return datetime.combine(night_date - timedelta(days=1), time(12))


def to_date(value: str | date | None) -> date | None:
    if value is None:
        return None
    if isinstance(value, date):
        return value
    return date.fromisoformat(value[:10])


def sleep_clock(night_date: date, start: datetime | None, end: datetime | None) -> dict[str, float | None]:
    """Bedtime, wake time and midpoint as hours, for the sleep table.

    Bedtime and midpoint count from noon before the wake-up day (23:30 -> 11.5, 00:30 -> 12.5).
    Wake time counts from midnight of the wake-up day."""
    wake_day = datetime.combine(end.date() if end else night_date, time())
    noon = wake_day - timedelta(hours=12)
    midpoint = start + (end - start) / 2 if start and end else None

    def hours(ts: datetime | None, base: datetime) -> float | None:
        return None if ts is None else (ts - base).total_seconds() / 3600

    return {"bedtime_h": hours(start, noon), "waketime_h": hours(end, wake_day), "midpoint_h": hours(midpoint, noon)}
