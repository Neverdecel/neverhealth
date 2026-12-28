"""The backup file of the phone app, made from the data of this machine (docs/phone-app.md, "The backup file").

The app without a bucket keeps its data in one encrypted file. `neverhealth phone-backup` writes the history of this
machine in the same format. The app then takes it in one time: it adds what the phone does not have, and replaces nothing.
BackupFile.kt has the same format. Both read tests/fixtures/backup/.

In the file: the band records (`ble_*`, `phone_training`), the body values, the notes and the score rows. The AccessLink
records do not go in, because the app cannot read them. Their days are in the score rows. Never a key or a setting.
"""

from __future__ import annotations

import gzip
import json
import os
import re
import struct
import unicodedata
import uuid
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Any, BinaryIO

from nacl import bindings, pwhash
from nacl.exceptions import CryptoError

from . import body, notes, scores
from .store import RawStore

MAGIC = b"NHB1"
INFO = "backup.json"
FORMAT = 1
PART = 1 << 20
TAG = 16
SALT = 16
HEADER = 44
OPS = 3
MEM_KIB = 64 * 1024
MIN_PASSWORD = 10
# The names that the app accepts (Backup.kt).
_KIND = re.compile(r"ble_[a-z0-9_]{1,40}|phone_training", re.ASCII)
_KEY = re.compile(r"[A-Za-z0-9_][A-Za-z0-9._-]{0,199}", re.ASCII)
_NOTE_TAG = re.compile(r"\s*#[\w-]+")


class BackupError(Exception):
    pass


# --- The format ----------------------------------------------------------------------------------


def make_key(password: str, salt: bytes, ops: int = OPS, mem_kib: int = MEM_KIB) -> bytes:
    pw = unicodedata.normalize("NFC", password).encode()
    return pwhash.argon2id.kdf(32, pw, salt, opslimit=ops, memlimit=mem_kib * 1024)


def _nonce(header: bytes, part: int, last: bool) -> bytes:
    return header[-16:] + (part << 8 | last).to_bytes(8, "big")


class Writer:
    """Writes the entries to [out]. Only `finish` makes the file complete."""

    def __init__(self, out: BinaryIO, password: str, ops: int = OPS, mem_kib: int = MEM_KIB) -> None:
        salt = os.urandom(SALT)
        self.out = out
        self.key = make_key(password, salt, ops, mem_kib)
        self.header = MAGIC + struct.pack(">II", ops, mem_kib) + salt + os.urandom(16)
        self.buffer = bytearray()
        self.part = 0
        self.entries = 0
        out.write(self.header)

    def _seal(self, plain: bytes, last: bool) -> None:
        self.out.write(bindings.crypto_aead_xchacha20poly1305_ietf_encrypt(
            plain, self.header, _nonce(self.header, self.part, last), self.key))
        self.part += 1

    def _write(self, data: bytes) -> None:
        self.buffer += data
        while len(self.buffer) > PART:  # a full part stays until more comes: it can be the last one
            self._seal(bytes(self.buffer[:PART]), last=False)
            del self.buffer[:PART]

    def entry(self, name: str, content: bytes) -> None:
        n, gz = name.encode(), gzip.compress(content, mtime=0)
        self._write(struct.pack(">H", len(n)) + n + struct.pack(">I", len(gz)) + gz)
        self.entries += 1

    def finish(self) -> None:
        self._write(struct.pack(">HI", 0, self.entries))
        self._seal(bytes(self.buffer), last=True)


def _plain(src: BinaryIO, password: str) -> Iterator[bytes]:
    header = src.read(HEADER)
    if len(header) != HEADER or header[:4] != MAGIC:
        raise BackupError("Dit is geen back-upbestand van neverhealth.")
    ops, mem = struct.unpack(">II", header[4:12])
    if not 1 <= ops <= 16 or not 8 <= mem <= 256 * 1024:
        raise BackupError("Het bestand is beschadigd.")
    key = make_key(password, header[12:12 + SALT], ops, mem)
    number, sealed = 0, src.read(PART + TAG)
    while True:
        following = src.read(PART + TAG)
        try:
            yield bindings.crypto_aead_xchacha20poly1305_ietf_decrypt(sealed, header, _nonce(header, number, not following), key)
        except (CryptoError, ValueError):
            raise BackupError("Het wachtwoord klopt niet." if number == 0 else "Het bestand is beschadigd of niet compleet.") from None
        if not following:
            return
        number, sealed = number + 1, following


def read(src: BinaryIO, password: str) -> Iterator[tuple[str, bytes]]:
    """The entries: the name and the unpacked content. BackupError: a wrong password, or a file that is not complete."""
    parts, buffer = _plain(src, password), bytearray()

    def take(n: int) -> bytes:
        while len(buffer) < n:
            more = next(parts, None)
            if more is None:
                raise BackupError("Het bestand is beschadigd of niet compleet.")
            buffer.extend(more)
        out = bytes(buffer[:n])
        del buffer[:n]
        return out

    entries = 0
    while size := struct.unpack(">H", take(2))[0]:
        name = take(size).decode()
        yield name, gzip.decompress(take(struct.unpack(">I", take(4))[0]))
        entries += 1
    if struct.unpack(">I", take(4))[0] != entries or buffer or next(parts, None) is not None:
        raise BackupError("Het bestand is beschadigd of niet compleet.")


# --- The content ---------------------------------------------------------------------------------


def _json(data: Any) -> bytes:
    return json.dumps(data, ensure_ascii=False, allow_nan=False).encode()


def body_changes(store: RawStore) -> list[dict[str, Any]]:
    """The body values as changes of the app: one record for each date on which a value changes. The phone has no Polar
    snapshots, thus the records also hold their values. The first record applies to all days, as first values do."""
    settings, bases = body.load(store, quiet=True), body.polar(store)
    first = _profile(store)
    days = sorted({s["from"] for s in body.in_order(settings)} | {b["from"] for b in body.bases(bases)})
    if not days and first:
        days = [body.OLDEST]
    # The time of the first values: the app compares the age with it. The oldest one applies to all days (body.in_order).
    known = [b["from"] for b in bases] + [s["from"] for s in settings] + [s["written"][:10] for s in settings if s.get("written")]
    origin = min((d for d in known if d != body.OLDEST), default=date.today().isoformat())
    out: list[dict[str, Any]] = []
    now: dict[str, Any] = {}
    guessed: set[str] = set()
    for text in days:
        day = date.fromisoformat(text)
        base = {**first, **{k: v for k, v in body.base_on(bases, day).items() if v is not None}}
        values = {k: round(v) if k in body.WHOLE else v for k, v in body.on(base, settings, day).items() if _valid(k, v)}
        estimated = body.estimated_on(settings, day) & values.keys()
        change = {k: v for k, v in values.items() if now.get(k) != v or (k in guessed) != (k in estimated)}
        now.update(change)
        guessed = estimated
        if not change:
            continue
        # A time long ago: a value that the user gives in the app wins from its own date.
        start = body.OLDEST if not out else text
        record = {"from": start, **change, "written": f"{origin if text == body.OLDEST else text}T00:00:00Z"}
        if names := [k for k in body.WHOLE if k in change and k in estimated]:
            record["estimated"] = names
        try:
            body._setting(record)
        except ValueError:
            record.pop("birthDate", None)  # an age out of the limits
        out.append(record)
    return out


def _profile(store: RawStore) -> dict[str, Any]:
    """The height, the weight and the birth date of the newest Polar snapshot that has them."""
    out: dict[str, Any] = {}
    for _, p in store.iter_data("physical_info"):
        for key, name in (("birthDate", "birthday"), ("heightCm", "height"), ("weightKg", "weight")):
            if isinstance(p, dict) and p.get(name) is not None:
                value = p[name] if key == "birthDate" else _number(p[name])
                if value is not None:
                    out[key] = value
    return out


def _number(v: Any) -> float | None:
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _valid(key: str, value: Any) -> bool:
    """The app refuses a full record when one value is out of its limits."""
    if value is None or key not in body.FIELDS:
        return False
    if key in body.LIMITS:
        lo, hi = body.LIMITS[key]
        return lo <= (round(value) if key in body.WHOLE else value) <= hi
    if key == "birthDate":
        return isinstance(value, str) and re.fullmatch(r"(19|20)\d\d-\d\d-\d\d", value, re.ASCII) is not None
    return value in ("MALE", "FEMALE")


def note_records(path: Path, store: RawStore) -> list[tuple[str, dict[str, Any]]]:
    """The notes with a file name: those of notes.txt, and each change that a phone wrote."""
    out = []
    for key, data in store.iter_data(notes.PHONE_KIND):
        out.append((f"{key}.json", data))
    for n in notes.load(path):
        # The same line gives the same name: a second import adds nothing.
        name = str(uuid.uuid5(uuid.NAMESPACE_URL, f"neverhealth:{n.line()}"))
        text = " ".join(_NOTE_TAG.sub("", n.text).split())
        out.append((f"laptop-{name}.json", {
            "id": name, "from": n.start.isoformat(), "to": n.end.isoformat(), "text": text[:notes.MAX_TEXT],
            "tags": [t for t in n.tags if len(t) <= 40], "written": f"{n.start}T00:00:00Z"}))
    good = []
    for name, data in out:
        try:
            notes._phone_note(data)
        except ValueError:
            continue
        good.append((name, data))
    return good


def score_rows(con: Any, store: RawStore) -> Iterator[tuple[date, dict[str, Any]]]:
    """The rows of the table `scores`. The phone has two fields more: they come from its own rows, when they are here."""
    phone = scores.phone_rows(store)
    names = [name for name, _ in scores.SCORE_COLUMNS]
    for row in con.execute(f"SELECT {', '.join(names)} FROM scores ORDER BY date").fetchall():
        data = {k: v for k, v in zip(names, row) if v is not None}
        day = data["date"]
        more = {k: phone[day][k] for k in ("peak_hr", "still") if day in phone and phone[day].get(k) is not None}
        yield day, {**data, **more, "date": day.isoformat()}


@dataclass
class Made:
    records: int = 0
    skipped: int = 0
    notes: int = 0
    scores: int = 0
    first: str | None = None
    last: str | None = None


def write(target: Path, password: str, store: RawStore, notes_path: Path, con: Any, version: str,
          *, ops: int = OPS, mem_kib: int = MEM_KIB, progress: Callable[[str], None] = lambda _: None) -> Made:
    """Write the file, open it again and count its entries. [target] appears only when it is complete and correct."""
    made = Made()
    tmp = target.with_name(target.name + ".tmp")
    try:
        with open(tmp, "wb") as fh:
            w = Writer(fh, password, ops, mem_kib)
            w.entry(INFO, _json({"format": FORMAT, "made": datetime.now(timezone.utc).isoformat(timespec="seconds"), "app": f"laptop {version}"}))
            kinds = sorted(p.name for p in store.root.iterdir() if p.is_dir() and _KIND.fullmatch(p.name)) if store.root.exists() else []
            # The sleep first: the app chooses the recharge that belongs to it.
            for kind in sorted(kinds, key=lambda k: k != "ble_sleep"):
                progress(kind)
                for path in sorted((store.root / kind).glob("*.json")):
                    content = path.read_bytes()
                    if not _KEY.fullmatch(path.stem) or not _is_record(content):
                        made.skipped += 1
                        continue
                    w.entry(f"raw/{kind}/{path.stem}", content)
                    made.records += 1
                    if kind == "ble_hr247":
                        made.first, made.last = made.first or path.stem[:10], path.stem[:10]
            for change in body_changes(store):
                w.entry(f"body/laptop-{change['from']}.json", _json(change))
            for name, note in note_records(notes_path, store):
                w.entry(f"notes/{name}", _json(note))
                made.notes += 1
            for day, row in score_rows(con, store):
                w.entry(f"scores/{day}.json", _json(row))
                made.scores += 1
            w.entry("scores/method", str(scores.METHOD_VERSION).encode())
            w.finish()
            fh.flush()
            os.fsync(fh.fileno())
        with open(tmp, "rb") as fh:
            if sum(1 for _ in read(fh, password)) != w.entries:
                raise BackupError("De back-up is niet compleet.")
        os.replace(tmp, target)
    finally:
        tmp.unlink(missing_ok=True)
    return made


def _is_record(content: bytes) -> bool:
    try:
        return json.loads(content).get("data") is not None
    except (AttributeError, ValueError):
        return False
