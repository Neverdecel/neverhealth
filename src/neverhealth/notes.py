"""Hand-editable notes: one line per note in <data_dir>/notes.txt

    2026-10-03               concert #laat
    2026-10-05..2026-10-07   verkouden #ziek
    2026-10-10               ?

The date is the date the data belongs to: for night metrics that is the
wake-up date. "?" means "looked at it, cause unknown" (not asked again).

The phone app writes its notes as records: raw/_phone_notes/<time>.json (NoteStore.kt), one record for each change.
`load_all` gives the notes of both. The notes of the phone never go into notes.txt, because the user can change or
remove them on the phone later.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from datetime import date, datetime, timedelta
from pathlib import Path
from typing import Any

from .store import RawStore

HEADER = (
    "# neverhealth notities: <datum> of <datum..datum>, dan tekst met optionele #tags.\n"
    "# Datum = de dag waar de data bij hoort (nachtwaarden: de dag waarop je wakker werd).\n"
    "# '?' = bekeken, oorzaak onbekend.\n"
)
PHONE_KIND = "_phone_notes"
# The phone token can write any record: these limits keep a wrong one out of the database.
MAX_DAYS = 366
MAX_TEXT = 500
_DATE = re.compile(r"(19|20)\d\d-\d\d-\d\d", re.ASCII)
_TIME = re.compile(r"20\d\d-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z", re.ASCII)
_TAG_NAME = re.compile(r"[\w-]{1,40}")
_TAG = re.compile(r"#([\w-]+)")
_RELATIVE = {"vandaag": 0, "today": 0, "gisteren": 1, "yesterday": 1, "eergisteren": 2}


@dataclass(frozen=True)
class Note:
    start: date
    end: date
    text: str

    @property
    def tags(self) -> list[str]:
        return sorted({t.lower() for t in _TAG.findall(self.text)})

    @property
    def unknown(self) -> bool:
        return self.text.strip() == "?"

    def covers(self, start: date, end: date) -> bool:
        return self.start <= end and start <= self.end

    def line(self) -> str:
        span = self.start.isoformat() if self.start == self.end else f"{self.start}..{self.end}"
        return f"{span:<24} {self.text.strip()}"


def parse_date(token: str, today: date | None = None) -> date:
    token = token.strip().lower()
    today = today or date.today()
    if token in _RELATIVE:
        return today - timedelta(days=_RELATIVE[token])
    return date.fromisoformat(token)


def parse_span(token: str, today: date | None = None) -> tuple[date, date]:
    if ".." in token:
        a, b = token.split("..", 1)
        start, end = parse_date(a, today), parse_date(b, today)
    else:
        start = end = parse_date(token, today)
    if end < start:
        raise ValueError(f"einddatum voor begindatum: {token}")
    return start, end


def load(path: Path) -> list[Note]:
    """Read notes; malformed lines are skipped so a typo never breaks a build."""
    if not path.exists():
        return []
    notes = []
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        span, _, text = line.partition(" ")
        try:
            start, end = parse_span(span)
        except ValueError:
            continue
        if text.strip():
            notes.append(Note(start, end, text.strip()))
    return notes


def add(path: Path, start: date, end: date, text: str) -> Note:
    note = Note(start, end, " ".join(text.split()))
    path.parent.mkdir(parents=True, exist_ok=True)
    prefix = ""
    if not path.exists():
        prefix = HEADER
    elif not path.read_text().endswith("\n"):
        prefix = "\n"
    with path.open("a") as fh:
        fh.write(prefix + note.line() + "\n")
    return note


def _phone_note(data: Any) -> tuple[str, datetime, Note | None]:
    """One change on the phone: the id of the note, when it was written, and the note. None: the user removed it.
    Raise when the record is not one that the app can write."""
    if not isinstance(data, Mapping):
        raise ValueError("record")
    note_id, written, text, tags = data.get("id"), data.get("written"), data.get("text") or "", data.get("tags") or []
    spans = data.get("from"), data.get("to")
    if not isinstance(note_id, str) or not note_id or not isinstance(written, str) or not _TIME.fullmatch(written):
        raise ValueError("id")
    if not all(isinstance(d, str) and _DATE.fullmatch(d) for d in spans):
        raise ValueError("date")
    if not isinstance(text, str) or not isinstance(tags, list) or not all(isinstance(t, str) and _TAG_NAME.fullmatch(t) for t in tags):
        raise ValueError("text")
    start, end = (date.fromisoformat(d) for d in spans)
    if not 0 <= (end - start).days < MAX_DAYS:
        raise ValueError("span")
    line = " ".join(text.split())[:MAX_TEXT]
    have = {t.lower() for t in _TAG.findall(line)}
    line = " ".join([line, *(f"#{t}" for t in dict.fromkeys(tags) if t.lower() not in have)]).strip()
    return note_id, datetime.fromisoformat(written), Note(start, end, line) if line else None


def from_phone(records: Iterable[Any]) -> list[Note]:
    """The present notes of the phone, oldest first. The last written change of each note counts. A wrong record is
    skipped. NoteStore.kt has the same rule."""
    last: dict[str, tuple[datetime, Note | None]] = {}
    for data in records:
        try:
            note_id, written, note = _phone_note(data)
        except ValueError:
            continue
        if note_id not in last or written >= last[note_id][0]:
            last[note_id] = (written, note)
    return sorted((n for _, n in last.values() if n is not None), key=lambda n: (n.start, n.end, n.text))


def load_all(path: Path | None, store: RawStore) -> list[Note]:
    """The notes of notes.txt and of the phone, by date."""
    own = load(path) if path is not None else []
    return sorted(own + from_phone(data for _, data in store.iter_data(PHONE_KIND)), key=lambda n: n.start)
