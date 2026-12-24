"""Pull everything AccessLink offers for the user into the raw store.

Most endpoints only serve a rolling window (28 days; exercises 30 days) and only
data uploaded after the user registered with the client, so run
`neverhealth sync --polar` at least weekly while you use AccessLink. The systemd timer runs `sync` without
`--polar`, thus it does not come here. Every call is idempotent.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta
from typing import Any

from .client import AccessLink, AccessLinkError, AuthError, ConsentError
from .store import RawStore, now_utc
from .timeutil import local_tz

MAX_WINDOW_DAYS = 28


@dataclass
class SyncReport:
    started_at: str = field(default_factory=now_utc)
    finished_at: str | None = None
    counts: dict[str, Counter[str]] = field(default_factory=dict)
    errors: dict[str, str] = field(default_factory=dict)
    requests: int = 0
    rate_limit: dict[str, Any] = field(default_factory=dict)

    def count(self, kind: str, status: str) -> None:
        self.counts.setdefault(kind, Counter())[status] += 1

    def as_dict(self) -> dict[str, Any]:
        return {
            "started_at": self.started_at,
            "finished_at": self.finished_at,
            "counts": {k: dict(v) for k, v in self.counts.items()},
            "errors": self.errors,
            "requests": self.requests,
            "rate_limit": self.rate_limit,
        }


class _Ctx:
    def __init__(self, client: AccessLink, store: RawStore, report: SyncReport, today: date, days: int) -> None:
        self.client = client
        self.store = store
        self.report = report
        self.today = today
        self.start = today - timedelta(days=days - 1)

    def window(self) -> dict[str, str]:
        return {"from": self.start.isoformat(), "to": self.today.isoformat()}

    def dates(self) -> Iterable[date]:
        d = self.start
        while d <= self.today:
            yield d
            d += timedelta(days=1)

    def put(self, kind: str, key: str | None, data: Any, source: str) -> None:
        if not key or data in (None, {}, []):
            return
        self.report.count(kind, self.store.put(kind, key, data, source=source))

    def save_response(self, kind: str, path: str, payload: Any) -> None:
        """Keep the last raw response per endpoint, for debugging schema surprises."""
        if payload is not None:
            self.store.put("_responses", kind, payload, source=path)


def _items(payload: Any, unwrap: str | None = None) -> list[dict[str, Any]]:
    if payload is None:
        return []
    if isinstance(payload, dict) and unwrap is not None:
        payload = payload.get(unwrap) or []
    if isinstance(payload, dict):
        return [payload]
    return [p for p in payload if isinstance(p, dict)]


def _list_endpoint(
    ctx: _Ctx,
    kind: str,
    path: str,
    key: Callable[[dict[str, Any]], Any],
    *,
    params: dict[str, Any] | None = None,
    unwrap: str | None = None,
) -> None:
    payload = ctx.client.get_json(path, params=params)
    ctx.save_response(kind, path, payload)
    for item in _items(payload, unwrap):
        k = key(item)
        ctx.put(kind, str(k) if k is not None else None, item, path)


# --- individual resources -------------------------------------------------


def _physical_info(ctx: _Ctx) -> None:
    path = "/v3/users/physical-info"
    data = ctx.client.get_json(path)
    ctx.put("physical_info", ctx.today.isoformat(), data, path)


def _exercises(ctx: _Ctx) -> None:
    listing = ctx.client.get_json("/v3/exercises")
    ctx.save_response("exercises", "/v3/exercises", listing)
    for summary in _items(listing):
        ex_id = summary.get("id")
        if not ex_id:
            continue
        try:
            if not ctx.store.exists("exercises", ex_id):
                path = f"/v3/exercises/{ex_id}"
                detail = ctx.client.get_json(path, params={"samples": True, "zones": True, "route": True})
                ctx.put("exercises", ex_id, detail or summary, path)
            if not ctx.store.exists("exercise_fit", ex_id, "fit"):
                content = ctx.client.get_bytes(f"/v3/exercises/{ex_id}/fit")
                if content:
                    ctx.report.count("exercise_fit", ctx.store.put_bytes("exercise_fit", ex_id, "fit", content))
        except (AuthError, ConsentError):
            raise
        except AccessLinkError as exc:
            ctx.report.errors[f"exercises/{ex_id}"] = str(exc)


def _activity_key(item: dict[str, Any]) -> str | None:
    samples = item.get("samples") or {}
    if samples.get("date"):
        return samples["date"][:10]
    return (item.get("start_time") or "")[:10] or None


def _activities(ctx: _Ctx) -> None:
    params = {**ctx.window(), "steps": True, "activity_zones": True, "inactivity_stamps": True}
    _list_endpoint(ctx, "activities", "/v3/users/activities", _activity_key, params=params)


def _continuous_hr(ctx: _Ctx) -> None:
    tz = local_tz()
    for d in ctx.dates():
        env = ctx.store.read("continuous_hr", d.isoformat())
        if env is not None:
            # A day is final once it was fetched two days after it ended
            # (leaves time for the band to sync to Flow).
            final_after = datetime.combine(d + timedelta(days=2), time(), tzinfo=tz)
            if datetime.fromisoformat(env["fetched_at"]) >= final_after:
                ctx.report.count("continuous_hr", "cached")
                continue
        path = f"/v3/users/continuous-heart-rate/{d.isoformat()}"
        data = ctx.client.get_json(path)
        if data and data.get("heart_rate_samples"):
            ctx.put("continuous_hr", d.isoformat(), data, path)


def _sleep(ctx: _Ctx) -> None:
    _list_endpoint(ctx, "sleep", "/v3/users/sleep", lambda n: n.get("date"), unwrap="nights")


def _nightly_recharge(ctx: _Ctx) -> None:
    _list_endpoint(ctx, "nightly_recharge", "/v3/users/nightly-recharge", lambda r: r.get("date"), unwrap="recharges")


def _cardio_load(ctx: _Ctx) -> None:
    _list_endpoint(ctx, "cardio_load", "/v3/users/cardio-load/date", lambda c: c.get("date"), params=ctx.window())


def _alertness(ctx: _Ctx) -> None:
    _list_endpoint(
        ctx, "sleepwise_alertness", "/v3/users/sleepwise/alertness/date",
        lambda a: a.get("sleep_period_start_time") or a.get("period_start_time"), params=ctx.window(),
    )


def _circadian_bedtime(ctx: _Ctx) -> None:
    _list_endpoint(
        ctx, "sleepwise_circadian_bedtime", "/v3/users/sleepwise/circadian-bedtime/date",
        lambda c: c.get("period_start_time"), params=ctx.window(),
    )


def _biosensing(kind: str, endpoint: str, key: Callable[[dict[str, Any]], Any]) -> Callable[[_Ctx], None]:
    def run(ctx: _Ctx) -> None:
        _list_endpoint(ctx, kind, f"/v3/users/biosensing/{endpoint}", key, params=ctx.window())

    return run


STEPS: list[tuple[str, Callable[[_Ctx], None]]] = [
    ("physical_info", _physical_info),
    ("exercises", _exercises),
    ("activities", _activities),
    ("continuous_hr", _continuous_hr),
    ("sleep", _sleep),
    ("nightly_recharge", _nightly_recharge),
    ("cardio_load", _cardio_load),
    ("sleepwise_alertness", _alertness),
    ("sleepwise_circadian_bedtime", _circadian_bedtime),
    ("skin_temperature", _biosensing("skin_temperature", "skintemperature", lambda s: s.get("sleep_date"))),
    ("body_temperature", _biosensing("body_temperature", "bodytemperature", lambda s: s.get("start_time"))),
    ("skin_contacts", _biosensing("skin_contacts", "skincontacts", lambda s: s.get("start_time"))),
    ("ecg", _biosensing("ecg", "ecg", lambda s: s.get("test_time"))),
    ("spo2", _biosensing("spo2", "spo2", lambda s: s.get("test_time"))),
]


def sync_all(
    client: AccessLink,
    store: RawStore,
    *,
    days: int = MAX_WINDOW_DAYS,
    today: date | None = None,
    only: Iterable[str] | None = None,
    log: Callable[[str], None] = print,
) -> SyncReport:
    days = max(1, min(days, MAX_WINDOW_DAYS))
    report = SyncReport()
    ctx = _Ctx(client, store, report, today or date.today(), days)
    wanted = set(only) if only else None
    for name, step in STEPS:
        if wanted is not None and name not in wanted:
            continue
        try:
            step(ctx)
        except AuthError:
            raise
        except AccessLinkError as exc:
            report.errors[name] = str(exc)
        counts = report.counts.get(name)
        summary = ", ".join(f"{k} {v}" for k, v in sorted(counts.items())) if counts else "geen data"
        log(f"  {name:<28} {'FOUT: ' + report.errors[name] if name in report.errors else summary}")
    report.finished_at = now_utc()
    report.requests = client.requests
    report.rate_limit = client.rate.as_dict()
    return report
