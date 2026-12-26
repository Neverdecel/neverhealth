"""The body settings of the user: height, weight, birth date, sex, the two heart rates and VO2max (docs/scores.md,
"Body settings").

Two sources, with the same rules:

- The screen "About you" of the phone app writes one record for each change: raw/_phone_body/<time>.json (BodyStore.kt).
- `neverhealth body` writes one record for each date on which the user sets a value: raw/body_settings/<date>.json.

A value applies from its date `from`. Of two values with the same date, the last written one wins. Before it, and for a
value that was never set, the values of Polar stay (physical_info, see `base_on`). The keys are those of the settings of
the phone app (Config.kt), which gets the same records. Body.kt on the phone has the same rules. Both run
tests/fixtures/body/cases.json.
"""

from __future__ import annotations

import json
from collections.abc import Iterable, Mapping
from datetime import date, datetime, timezone
from typing import Any

from .store import RawStore

KIND = "body_settings"
PHONE_KIND = "_phone_body"
SOURCE = "neverhealth-cli"
FIELDS = ("sex", "birthDate", "heightCm", "weightKg", "maxHr", "restingHr", "vo2Max")
# These change a score or a zone. The other fields only go to the band at its setup.
SCORE_FIELDS = ("sex", "maxHr", "restingHr", "vo2Max")
# The values of Polar that change a score.
BASE_FIELDS = ("sex", "restingHr", "maxHr", "vo2Max")
# The phone calculates the days from the start date again when the new app comes within this time (ScoreRows.kt).
PHONE_REDO_DAYS = 21
# The start date of the first base on the phone: it also applies to all earlier days (Body.kt, OLDEST).
OLDEST = "0001-01-01"


class BodyError(ValueError):
    pass


def _check(data: Mapping[str, Any]) -> None:
    """Raise when a stored record does not have the shape that `save` writes."""
    date.fromisoformat(data["from"])
    if data.get("sex") not in (None, "MALE", "FEMALE"):
        raise ValueError("sex")
    if data.get("birthDate") is not None:
        date.fromisoformat(data["birthDate"])
    for key in ("heightCm", "weightKg", "maxHr", "restingHr", "vo2Max"):
        if data.get(key) is not None and type(data[key]) not in (int, float):
            raise ValueError(key)
    if not set(data.get("estimated") or ()) <= set(FIELDS):
        raise ValueError("estimated")


def _written(setting: Mapping[str, Any]) -> datetime:
    """The time of the change. Without one, it is the oldest change of its date."""
    text = setting.get("written")
    if text is None:
        return datetime.min.replace(tzinfo=timezone.utc)
    at = datetime.fromisoformat(text)
    return at if at.tzinfo else at.replace(tzinfo=timezone.utc)


def _in_order(settings: Iterable[Mapping[str, Any]]) -> list[Mapping[str, Any]]:
    """The order in which the settings apply: a later start date wins, then the last written one."""
    return sorted(settings, key=lambda s: (s["from"], _written(s)))


def _times(record: Mapping[str, Any]) -> dict[str, str | None]:
    """The time of each field of a laptop record. A record from before these times has only the time of the record."""
    data = record["data"]
    times = data.get("written") or {}
    return {k: times.get(k, record.get("fetched_at")) for k in FIELDS if data.get(k) is not None}


def _changes(record: Mapping[str, Any]) -> list[dict[str, Any]]:
    """A laptop record holds all changes of a date. Give one setting for each time, as the phone writes them."""
    out: dict[str | None, dict[str, Any]] = {}
    for key, at in _times(record).items():
        setting = out.setdefault(at, {"from": record["data"]["from"], **({"written": at} if at else {})})
        setting[key] = record["data"][key]
    return list(out.values())


def load(store: RawStore) -> list[dict[str, Any]]:
    """All settings of the laptop and of the phone, in the order in which they apply. A damaged record stops the
    command: without it, the scores would silently change."""
    out: list[dict[str, Any]] = []
    for kind in (KIND, PHONE_KIND):
        for path in sorted((store.root / kind).glob("*.json")):
            try:
                record = json.loads(path.read_text())
                _check(record["data"])
                new = _changes(record) if kind == KIND else [record["data"]]
                for setting in new:
                    _written(setting)
            except (AttributeError, KeyError, TypeError, ValueError) as exc:
                raise BodyError(f"Beschadigde lichaamsinstelling: {path}. Herstel dit bestand.") from exc
            out += new
    return [dict(s) for s in _in_order(out)]


def snapshot(day: str, *, sex: str | None, resting_hr: float | None, max_hr: float | None,
             vo2max: float | None) -> dict[str, Any]:
    """The values of one Polar snapshot that change a score, with the keys of the phone app. [day]: YYYY-MM-DD."""
    return {"from": day, "sex": "FEMALE" if (sex or "").upper().startswith("F") else "MALE",
            "restingHr": resting_hr, "maxHr": max_hr, "vo2Max": vo2max}


def base_on(snapshots: Iterable[Mapping[str, Any]], day: date) -> dict[str, Any]:
    """The base of the date [day] from the Polar snapshots, in any order (docs/scores.md, "The Polar snapshots").

    A snapshot applies from its own date. Only the very first one also fills the days before it, with only the
    values that it has. The heart rates and the sex stay together: they come from the newest snapshot with both
    heart rates. The VO2max comes from the newest snapshot that has it. A value without a snapshot is None.
    """
    out: dict[str, Any] = dict.fromkeys(BASE_FIELDS)
    ordered = sorted(snapshots, key=lambda s: s["from"])
    for s in ordered:
        if s["from"] > max(day.isoformat(), ordered[0]["from"]):
            break
        if s.get("restingHr") is not None and s.get("maxHr") is not None:
            out.update({k: s.get(k) for k in ("sex", "restingHr", "maxHr")})
        if s.get("vo2Max") is not None:
            out["vo2Max"] = s["vo2Max"]
    return out


def polar(store: RawStore) -> list[dict[str, Any]]:
    """The Polar snapshots of the raw data, for `base_on`. An empty record is also a snapshot, as in the database."""
    from .build import _f

    return [snapshot(key, sex=p.get("gender"), resting_hr=_f(p.get("resting_heart_rate")),
                     max_hr=_f(p.get("maximum_heart_rate")), vo2max=_f(p.get("vo2_max")))
            for key, p in store.iter_data("physical_info") if p is not None]


def bases(snapshots: Iterable[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """Each different base with its start date, for the phone (PolarBase in Body.kt). `base_on` gives the same values
    from this list as from [snapshots]. The first base starts at OLDEST. A value that Polar did not give is None."""
    snapshots = sorted(snapshots, key=lambda s: s["from"])
    out: list[dict[str, Any]] = []
    for s in snapshots:
        base = base_on(snapshots, date.fromisoformat(s["from"]))
        if not out or any(out[-1][k] != base[k] for k in BASE_FIELDS):
            out.append({"from": s["from"] if out else OLDEST, **base})
    return out


def on(base: Mapping[str, Any], settings: Iterable[Mapping[str, Any]], day: date) -> dict[str, Any]:
    """The values of the date [day]. [settings]: in any order."""
    out = dict(base)
    for s in _in_order(settings):
        if s["from"] <= day.isoformat():
            out.update({k: s[k] for k in FIELDS if s.get(k) is not None})
    return out


def estimated_on(settings: Iterable[Mapping[str, Any]], day: date) -> set[str]:
    """The names of the values of the date [day] that the phone app estimated."""
    out: set[str] = set()
    for s in _in_order(settings):
        if s["from"] <= day.isoformat():
            out = (out - {k for k in FIELDS if s.get(k) is not None}) | set(s.get("estimated") or ())
    return out


def _number(text: str, name: str, lo: int, hi: int) -> float:
    try:
        value = float(text.strip().replace(",", "."))
    except ValueError:
        raise BodyError(f"{name} '{text}' is geen getal.") from None
    if not lo <= value <= hi:
        raise BodyError(f"{name} {text} kan niet: geef een waarde van {lo} tot en met {hi}.")
    return value


def parse(*, sex: str | None, birth_date: str | None, height: str | None, weight: str | None, max_hr: str | None,
          today: date, resting_hr: float | None) -> dict[str, Any]:
    """Check the input of the command line and return the fields to store."""
    out: dict[str, Any] = {}
    if sex is not None:
        sexes = {"man": "MALE", "male": "MALE", "vrouw": "FEMALE", "female": "FEMALE"}
        if sex.strip().lower() not in sexes:
            raise BodyError(f"Onbekend geslacht '{sex}': gebruik man of vrouw.")
        out["sex"] = sexes[sex.strip().lower()]
    if birth_date is not None:
        try:
            born = date.fromisoformat(birth_date.strip())
        except ValueError:
            raise BodyError(f"Geboortedatum '{birth_date}' bestaat niet: gebruik JJJJ-MM-DD.") from None
        age = today.year - born.year - ((today.month, today.day) < (born.month, born.day))
        if not 10 <= age <= 110:
            raise BodyError(f"Geboortedatum {born} kan niet: de leeftijd moet 10 tot en met 110 jaar zijn.")
        out["birthDate"] = born.isoformat()
    if height is not None:
        out["heightCm"] = _number(height, "Lengte (cm)", 100, 240)
    if weight is not None:
        out["weightKg"] = _number(weight, "Gewicht (kg)", 30, 300)
    if max_hr is not None:
        value = _number(max_hr, "Maximale hartslag", 100, 230)
        if value != int(value):
            raise BodyError(f"Maximale hartslag {max_hr} moet een geheel getal zijn.")
        if resting_hr is not None and value <= resting_hr:
            raise BodyError(f"Maximale hartslag {int(value)} moet hoger zijn dan je rusthartslag ({resting_hr:.0f}).")
        out["maxHr"] = int(value)
    return out


def save(store: RawStore, fields: Mapping[str, Any], today: date) -> None:
    """Store [fields] with effect from [today]. A second command on the same date keeps the fields of the first, each
    with its own time: the app can change a value in between."""
    key = today.isoformat()
    old = store.read(KIND, key)
    now = datetime.now(timezone.utc).isoformat()
    times = {**(_times(old) if old else {}), **dict.fromkeys(fields, now)}
    data = {**(old["data"] if old else {}), **fields, "from": key, "written": {k: v for k, v in times.items() if v}}
    store.put(KIND, key, data, source=SOURCE)
