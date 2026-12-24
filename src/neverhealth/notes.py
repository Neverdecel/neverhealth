"""Hand-editable notes: one line per note in <data_dir>/notes.txt

    2026-10-03               concert #laat
    2026-10-05..2026-10-07   verkouden #ziek
    2026-10-10               ?

The date is the date the data belongs to: for night metrics that is the
wake-up date. "?" means "looked at it, cause unknown" (not asked again).
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date, timedelta
from pathlib import Path

HEADER = (
    "# neverhealth notities: <datum> of <datum..datum>, dan tekst met optionele #tags.\n"
    "# Datum = de dag waar de data bij hoort (nachtwaarden: de dag waarop je wakker werd).\n"
    "# '?' = bekeken, oorzaak onbekend.\n"
)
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
