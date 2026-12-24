"""The body settings of the user: height, weight, birth date, sex and maximum heart rate (docs/scores.md,
"Body settings").

`neverhealth body` writes one record for each date on which the user sets a value: raw/body_settings/<date>.json.
A value applies from that date. Before it, and for a value that was never set, the values of Polar stay
(physical_info). The keys are those of the settings of the phone app (Config.kt), which gets the same records.
Body.kt on the phone has the same rule. Both run tests/fixtures/body/cases.json.
"""

from __future__ import annotations

import json
from collections.abc import Iterable, Mapping
from datetime import date
from typing import Any

from .store import RawStore

KIND = "body_settings"
SOURCE = "neverhealth-cli"
FIELDS = ("sex", "birthDate", "heightCm", "weightKg", "maxHr")
# These change a score or a zone. The other fields only go to the band at its setup.
SCORE_FIELDS = ("sex", "maxHr")
# The phone calculates the days from the start date again when the new app comes within this time (ScoreRows.kt).
PHONE_REDO_DAYS = 21


class BodyError(ValueError):
    pass


def _check(data: Mapping[str, Any]) -> None:
    """Raise when a stored record does not have the shape that `save` writes."""
    date.fromisoformat(data["from"])
    if data.get("sex") not in (None, "MALE", "FEMALE"):
        raise ValueError("sex")
    if data.get("birthDate") is not None:
        date.fromisoformat(data["birthDate"])
    for key in ("heightCm", "weightKg", "maxHr"):
        if data.get(key) is not None and type(data[key]) not in (int, float):
            raise ValueError(key)


def load(store: RawStore) -> list[dict[str, Any]]:
    """All settings, in the order of their start date. A damaged record stops the command: without it, the
    scores would silently change."""
    out = []
    for path in sorted((store.root / KIND).glob("*.json")):
        try:
            data = json.loads(path.read_text())["data"]
            _check(data)
        except (AttributeError, KeyError, TypeError, ValueError) as exc:
            raise BodyError(f"Beschadigde lichaamsinstelling: {path}. Herstel dit bestand.") from exc
        out.append(data)
    return sorted(out, key=lambda s: s["from"])


def on(base: Mapping[str, Any], settings: Iterable[Mapping[str, Any]], day: date) -> dict[str, Any]:
    """The values of the date [day]. [settings]: in any order."""
    out = dict(base)
    for s in sorted(settings, key=lambda s: s["from"]):
        if s["from"] <= day.isoformat():
            out.update({k: s[k] for k in FIELDS if s.get(k) is not None})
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
    """Store [fields] with effect from [today]. A second command on the same date keeps the fields of the first."""
    key = today.isoformat()
    old = store.read(KIND, key)
    data = {**(old["data"] if old else {}), **fields, "from": key}
    store.put(KIND, key, data, source=SOURCE)
