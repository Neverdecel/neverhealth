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
import re
import sys
from collections.abc import Iterable, Mapping
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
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
# A second set of first values, from a new phone, does not know the first one. Later than this, it is a normal change.
FIRST_VALUES = timedelta(hours=48)
# The limits of the app (BodyScreen.kt). The last three values are whole numbers.
LIMITS = {"heightCm": (100, 240), "weightKg": (30, 300), "maxHr": (100, 230), "restingHr": (30, 120), "vo2Max": (10, 95)}
WHOLE = ("maxHr", "restingHr", "vo2Max")
AGES = (10, 110)
# The same formats as BodyReader on the phone: narrow, so that Python and Java read the same dates and times.
_DATE = re.compile(r"(19|20)\d\d-\d\d-\d\d", re.ASCII)
_TIME = re.compile(r"20\d\d-\d\d-\d\dT([01]\d|2[0-3]):[0-5]\d:[0-5]\d(\.\d{1,9})?(Z|[+-](0\d|1[0-4]):[0-5]\d)", re.ASCII)


class BodyError(ValueError):
    pass


def _day(text: Any) -> date:
    if not isinstance(text, str) or not _DATE.fullmatch(text):
        raise ValueError("date")
    return date.fromisoformat(text)


def _setting(data: Mapping[str, Any]) -> dict[str, Any]:
    """The known fields of one change. Raise when a value is not one that the app or `save` can write. BodyReader on the
    phone has the same rules, and both read the records of `hostile` in the shared cases."""
    out: dict[str, Any] = {"from": data["from"]}
    if data["from"] != OLDEST:
        _day(data["from"])
    written = data.get("written")
    if written is not None:
        if not isinstance(written, str) or not _TIME.fullmatch(written):
            raise ValueError("written")
        datetime.fromisoformat(written)
        out["written"] = written
    elif data["from"] == OLDEST:
        raise ValueError("written")
    if data.get("sex") is not None and data["sex"] not in ("MALE", "FEMALE"):
        raise ValueError("sex")
    if data.get("birthDate") is not None:
        age = int((written or data["from"])[:4]) - _day(data["birthDate"]).year
        if not AGES[0] <= age <= AGES[1] + 1:
            raise ValueError("birthDate")
    for key, (lo, hi) in LIMITS.items():
        value = data.get(key)
        if value is None:
            continue
        if type(value) is not int and (key in WHOLE or type(value) is not float) or not lo <= value <= hi:
            raise ValueError(key)
    out.update({k: data[k] for k in FIELDS if data.get(k) is not None})
    names = data.get("estimated")
    if names is not None:
        if not isinstance(names, list) or not all(isinstance(n, str) and n in WHOLE for n in names):
            raise ValueError("estimated")
        out["estimated"] = names
    return out


def _written(setting: Mapping[str, Any]) -> datetime:
    """The time of the change. Without one, it is the oldest change of its date."""
    text = setting.get("written")
    if text is None:
        return datetime.min.replace(tzinfo=timezone.utc)
    at = datetime.fromisoformat(text)
    return at if at.tzinfo else at.replace(tzinfo=timezone.utc)


def in_order(settings: Iterable[Mapping[str, Any]]) -> list[Mapping[str, Any]]:
    """The settings with the date from which they apply, in that order: a later date wins, then the last written one.

    Only one set of first values applies to all days: that of the oldest record from OLDEST. A record from OLDEST that
    was written more than FIRST_VALUES later comes from a new phone or an erased app. It applies from its own date (UTC).
    """
    timed = [(s, _written(s)) for s in settings]
    first = min((at for s, at in timed if s["from"] == OLDEST), default=None)
    timed = [({**s, "from": at.astimezone(timezone.utc).date().isoformat()}
              if first is not None and s["from"] == OLDEST and at - first > FIRST_VALUES else s, at) for s, at in timed]
    return [s for s, at in sorted(timed, key=lambda x: (x[0]["from"], x[1]))]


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


def _read(path: Path) -> list[dict[str, Any]]:
    """The changes of one record. BodyError: the record is not correct."""
    try:
        record = json.loads(path.read_text())
        if path.parent.name == PHONE_KIND:
            return [_setting(record["data"])]
        _day(record["data"]["from"])  # the laptop never writes first values
        _setting({**record["data"], "written": record.get("fetched_at")})
        return [_setting(s) for s in _changes(record)]
    except (ArithmeticError, AttributeError, KeyError, RecursionError, TypeError, ValueError) as exc:
        raise BodyError(f"Beschadigde lichaamsinstelling: {path}") from exc


def load(store: RawStore, *, quiet: bool = False) -> list[dict[str, Any]]:
    """All correct settings of the laptop and of the phone, by start date and time.

    A bad record does not count, and each command names it (not with [quiet]). The file stays. It does not stop the
    command: a bad object in the bucket would come back with each sync and stop the scores for ever.
    """
    out: list[dict[str, Any]] = []
    for kind in (KIND, PHONE_KIND):
        for path in sorted((store.root / kind).glob("*.json")):
            try:
                out += _read(path)
            except BodyError as exc:
                if not quiet:
                    print(f"{exc}. Deze telt niet mee in de scores. Het bestand blijft staan.", file=sys.stderr)
    return sorted(out, key=lambda s: (s["from"], _written(s)))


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
    for s in in_order(settings):
        if s["from"] <= day.isoformat():
            out.update({k: s[k] for k in FIELDS if s.get(k) is not None})
    return out


def estimated_on(settings: Iterable[Mapping[str, Any]], day: date) -> set[str]:
    """The names of the values of the date [day] that the phone app estimated."""
    out: set[str] = set()
    for s in in_order(settings):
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
    with its own time: the app can change a value in between. BodyError: the present record of this date is damaged, and
    this would replace it."""
    key = today.isoformat()
    if store.exists(KIND, key):
        _read(store.path(KIND, key))
    old = store.read(KIND, key)
    # The clock of the phone can be ahead. The last change of the user still wins, as in BodyStore.kt.
    last = max(map(_written, load(store, quiet=True)), default=_written({}))
    now = max(datetime.now(timezone.utc), last + timedelta(microseconds=1)).astimezone(timezone.utc).isoformat()
    times = {**(_times(old) if old else {}), **dict.fromkeys(fields, now)}
    data = {**(old["data"] if old else {}), **fields, "from": key, "written": {k: v for k, v in times.items() if v}}
    store.put(KIND, key, data, source=SOURCE)
