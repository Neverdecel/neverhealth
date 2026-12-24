"""Interactive `neverhealth review`: explain deviating days in a few keystrokes."""

from __future__ import annotations

from collections.abc import Callable
from datetime import date, timedelta
from pathlib import Path

from . import notes
from .flags import Episode

PRESETS = [
    ("ziek", "#ziek"),
    ("alcohol", "#alcohol"),
    ("laat/kort geslapen", "#laat"),
    ("stress", "#stress"),
    ("zware training", "#training"),
    ("reizen/ander bed", "#reizen"),
    ("laat gegeten", "#eten"),
]
WEEKDAYS = ["ma", "di", "wo", "do", "vr", "za", "zo"]
MONTHS = ["jan", "feb", "mrt", "apr", "mei", "jun", "jul", "aug", "sep", "okt", "nov", "dec"]

SKIP, QUIT = object(), object()


def fmt_day(d: date) -> str:
    return f"{WEEKDAYS[d.weekday()]} {d.day} {MONTHS[d.month - 1]}"


def fmt_episode(ep: Episode) -> str:
    if ep.days == 1:
        night = any(f.metric.night for f in ep.flags)
        prev = ep.start - timedelta(days=1)
        return fmt_day(ep.start) + (f"  (nacht {WEEKDAYS[prev.weekday()]}→{WEEKDAYS[ep.start.weekday()]})" if night else "")
    return f"{fmt_day(ep.start)} – {fmt_day(ep.end)}  ({ep.days} dagen)"


def interpret(answer: str) -> object:
    """'' -> SKIP, 'q' -> QUIT, '?' -> '?', otherwise note text; digits pick presets."""
    answer = answer.strip()
    if not answer:
        return SKIP
    if answer.lower() == "q":
        return QUIT
    if answer == "?":
        return "?"
    words, tags = [], []
    for token in answer.split():
        if token.isdigit() and 1 <= int(token) <= len(PRESETS):
            tag = PRESETS[int(token) - 1][1]
            if tag not in tags:
                tags.append(tag)
        else:
            words.append(token)
    return " ".join(words + tags)


def legend() -> str:
    presets = "  ".join(f"[{i}] {label}" for i, (label, _) in enumerate(PRESETS, 1))
    return (
        f"{presets}\n"
        "Combineren en eigen tekst mag (\"2 3 concert\").  enter = later  ·  ? = weet ik niet  ·  q = stoppen"
    )


def run_review(
    eps: list[Episode],
    notes_path: Path,
    *,
    ask: Callable[[str], str] = input,
    out: Callable[[str], None] = print,
) -> int:
    if not eps:
        out("Geen opvallende dagen zonder notitie. Niets te doen.")
        return 0
    out(f"{len(eps)} opvallende periode(s) zonder notitie.\n{legend()}\n")
    saved = 0
    for ep in eps:
        out(fmt_episode(ep))
        for line in ep.describe():
            out(f"   {line}")
        try:
            answer = interpret(ask("   wat was er? > "))
        except EOFError:
            break
        if answer is QUIT:
            break
        if answer is SKIP:
            out("")
            continue
        note = notes.add(notes_path, ep.start, ep.end, str(answer))
        out(f"   ✓ {note.line()}\n")
        saved += 1
    return saved
