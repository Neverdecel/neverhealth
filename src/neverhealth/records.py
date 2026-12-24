"""Combine two versions of one band record, so that no sample is lost.

A later read of the band normally holds all of an earlier read, and more. That is not always so:
after a factory reset, or after Polar Flow deleted data on the band, a later read of the same day
holds less. Then "the newest version wins" deletes data. These rules keep both versions:

- Sample series (activity, 24/7 heart rate, beat-to-beat intervals): the union of the sample blocks,
  by start time. Two blocks with the same start time: the one with the most samples stays, and the newer one
  when they have the same number. The length of the text says nothing: "100" is longer than "60".
- Day results (day totals, skin temperature): the version with more content stays (more steps, more
  measurements), and the newer one when they are equal.
- Trainings: the bigger version. A training file does not change, but a read can miss a part of it.
- Sleep: the version with the longer sleep period, and the newer one when they are equally long. Thus a short
  sleep after a reset does not replace the night. When the two versions have the same period, a night without
  a skin temperature gets the one of the other version: the band has it in a separate file.
- Recharge: the version of the night that wins ([select_recharge]); without a match, the newer version.
- Trainings of the phone: the version with more samples.
- The raw 24/7 file of the band (ble_auto_raw): never merged. The name holds the hash of the content.
- Other kinds: the newer version, unless it is empty.

"Newer" is the time of the read (`fetched_at`), not the order in which the laptop gets the versions.

The phone app has the same rules (BandMerge.kt), and the two run the cases in tests/fixtures/merge/.
"""

from __future__ import annotations

import base64
import hashlib
import json
from datetime import datetime, timezone
from typing import Any

SERIES = ("ble_activity_samples", "ble_hr247", "ble_ppi247")
# The lists of samples in one block. The first one counts most.
LISTS = {
    "ble_hr247": ("hrSamples",),
    "ble_ppi247": ("ppiValueList", "ppiErrorEstimateList", "statusList"),
    "ble_activity_samples": ("metSamples", "stepSamples", "activityInfoList"),
}
RAW_FILE = "ble_auto_raw"


def is_band(name: str) -> bool:
    """A band record in the store layout: raw/ble_<kind>/<key>.json."""
    parts = name.split("/")
    return len(parts) == 3 and parts[0] == "raw" and parts[1].startswith("ble_") and parts[2].endswith(".json")


def _size(value: Any) -> int:
    return len(json.dumps(value, sort_keys=True))


def _bigger(old: Any, new: Any) -> Any:
    """The bigger of two values as text; the newer one on a tie. Only for a shape without known samples."""
    return old if _size(old) > _size(new) else new


def _counts(kind: str, block: Any) -> tuple[int, ...]:
    """The number of samples in one block of a series."""
    block = block["samples"] if kind == "ble_ppi247" else block
    return tuple(len(block.get(name) or []) for name in LISTS[kind])


def _union(kind: str, blocks: list[tuple[str, Any]]) -> list[Any]:
    """Blocks by key, the older read first; the block with the most samples per key; sorted by key."""
    out: dict[str, Any] = {}
    for key, block in blocks:
        if key not in out or _counts(kind, block) >= _counts(kind, out[key]):
            out[key] = block
    return [out[k] for k in sorted(out)]


def _empty(value: Any) -> bool:
    return value is None or value == [] or value == {}


def _blocks(kind: str, data: Any) -> list[tuple[str, Any]]:
    """The sample blocks of a series record, with their keys."""
    if kind == "ble_activity_samples":
        # An empty day is [{}]; a part with other fields but no list is an unknown shape (KeyError).
        return [(b["startTime"], b) for part in data for b in (part["polarActivitySamplesDataList"] if part else [])]
    if kind == "ble_hr247":
        return [(f'{part["date"]} {s["startTime"]}', s) for part in data for s in part["samples"]]
    return [(f'{part["date"]} {part["samples"]["startTime"]}', part) for part in data]  # ble_ppi247


def _adds_nothing(kind: str, old: Any, new: Any) -> bool:
    """Each block of [old] is also in [new], with at least as many samples."""
    have = dict(_blocks(kind, new))
    return all(k in have and _counts(kind, have[k]) >= _counts(kind, b) for k, b in _blocks(kind, old))


def _period(night: dict[str, Any]) -> tuple[Any, ...]:
    result = night.get("result") or {}
    return night.get("date"), result.get("sleepStartTime"), result.get("sleepEndTime")


def _sleep_s(nights: list[Any]) -> float:
    """The length of the sleep period in a sleep record; 0 when it is not known."""
    total = 0.0
    for night in nights:
        try:
            start, end = (datetime.fromisoformat(t) for t in _period(night)[1:])
            total += max(0.0, (end - start).total_seconds())
        except (TypeError, ValueError):
            pass
    return total


def _with_skin(nights: list[Any], other: list[Any]) -> list[Any]:
    """[nights], each with the skin temperature of the same sleep in [other] when it has none."""
    skins = {_period(n): (n.get("result") or {}).get("sleepSkinTemperatureResult") for n in other}
    return [{**n, "result": {**n["result"], "sleepSkinTemperatureResult": skins[_period(n)]}}
            if n.get("result") and not n["result"].get("sleepSkinTemperatureResult") and skins.get(_period(n)) else n
            for n in nights]


def _samples(training: dict[str, Any]) -> tuple[int, int]:
    """The number of heart rate samples, then of all samples, of a training of the phone."""
    counts = {k: sum(x is not None for x in v) for k, v in training.items() if isinstance(v, list)}
    return counts.get("hr", 0), sum(counts.values())


def combine_data(kind: str, old: Any, new: Any) -> Any:
    """The data of one record from two reads of the band. When the older read adds nothing, the newer read
    stays as it is."""
    if _empty(new):
        return old
    if _empty(old):
        return new
    try:
        if kind in SERIES and _adds_nothing(kind, old, new):
            return new
        if kind == "ble_activity_samples":
            blocks = [(b["startTime"], b) for part in old + new for b in part.get("polarActivitySamplesDataList", [])]
            head = {k: v for k, v in new[0].items() if k != "polarActivitySamplesDataList"}
            return [{**head, "polarActivitySamplesDataList": _union(kind, blocks)}]
        if kind == "ble_hr247":
            days: dict[str, list[tuple[str, Any]]] = {}
            for part in old + new:
                days.setdefault(part["date"], []).extend((s["startTime"], s) for s in part.get("samples", []))
            return [{"date": d, "samples": _union(kind, days[d])} for d in sorted(days)]
        if kind == "ble_ppi247":
            return _union(kind, [(f'{part["date"]} {part["samples"]["startTime"]}', part) for part in old + new])
        if kind == "ble_daily_summary":
            def amount(v: Any) -> tuple[int, int]:
                first = v[0] if isinstance(v, list) and v else {}
                return (first.get("steps") or 0, first.get("activityCalories") or 0)
            return old if amount(old) > amount(new) else new
        if kind == "ble_sleep":
            return _with_skin(old, new) if _sleep_s(old) > _sleep_s(new) else _with_skin(new, old)
        if kind == "phone_training":
            return old if _samples(old) > _samples(new) else new
        if kind == "ble_skin_temp":
            def measured(v: Any) -> int:
                return sum(len(day["result"]["skinTemperatureList"]) for day in v)
            return old if measured(old) > measured(new) else new
        if kind == "ble_training":
            return _bigger(old, new)
    except (KeyError, TypeError, IndexError, AttributeError):
        # An unknown shape: keep the bigger version, never the smaller one.
        return _bigger(old, new)
    return new


def _time(text: str | None) -> datetime:
    """The phone writes parts of a second and the laptop does not: a comparison of the texts is not correct."""
    try:
        at = datetime.fromisoformat(text)
        return at if at.tzinfo else at.replace(tzinfo=timezone.utc)
    except (TypeError, ValueError):
        return datetime.min.replace(tzinfo=timezone.utc)


def combine(kind: str, one: dict[str, Any], two: dict[str, Any]) -> dict[str, Any]:
    """Two envelopes of one record, in any order → one envelope that holds the data of both."""
    older, newer = (one, two) if _time(two.get("fetched_at")) >= _time(one.get("fetched_at")) else (two, one)
    data = combine_data(kind, older.get("data"), newer.get("data"))
    # The envelope of the version that stays, with its own time of the read: a third version can come later, and
    # its time must be compared with the time of the data that is here.
    keeps_older = data != newer.get("data") and (data == older.get("data") or (
        kind == "ble_sleep" and _sleep_s(older["data"]) > _sleep_s(newer["data"])))
    out = {**(older if keeps_older else newer), "data": data}
    firsts = [e.get("first_fetched_at") for e in (one, two) if e.get("first_fetched_at")]
    if firsts:
        out["first_fetched_at"] = min(firsts, key=_time)
    return out


def _moments(items: Any, *path: str) -> set[datetime]:
    """The times in a field of each item. A time without a zone is UTC, as the SDK gives it."""
    out = set()
    for item in items if isinstance(items, list) else []:
        for name in path:
            item = item.get(name) if isinstance(item, dict) else None
        out.add(_time(item))
    return out - {_time(None)}


def select_recharge(night: Any, versions: list[dict[str, Any]]) -> dict[str, Any]:
    """The envelope of the recharge that belongs to [night], the data of the sleep record that won. The band writes
    the two at the same moment. Without a match, or with more than one: the newest read."""
    made = _moments(night, "result", "lastModified")
    return max(versions, key=lambda v: (bool(made & _moments(v.get("data"), "createdTimestamp")), _time(v.get("fetched_at"))))


def _genuine(name: str, record: Any) -> bool:
    """The content of a raw file of the band has the hash that is in its name."""
    try:
        sha = hashlib.sha256(base64.b64decode(record["data"]["file"], validate=True)).hexdigest()
    except (KeyError, TypeError, ValueError):
        return False
    return name.endswith(f"_{sha}.json")


def combine_bytes(name: str, local: bytes, remote: bytes) -> bytes:
    """[combine] on the files of the store. Returns [remote] or [local] unchanged when it already holds everything:
    then the sync does not write a second copy of the same data to the bucket."""
    mine, theirs = json.loads(local), json.loads(remote)
    kind = name.split("/")[1]
    if kind == RAW_FILE:  # the same name is the same content: keep the copy that agrees with its name
        return remote if _genuine(name, theirs) and not _genuine(name, mine) else local
    out = combine(kind, mine, theirs)
    if out == theirs:
        return remote
    return local if out == mine else json.dumps(out, ensure_ascii=False, indent=1).encode()
