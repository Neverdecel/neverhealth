"""Raw store: one JSON file per API record, the source of truth.

Layout: <data_dir>/raw/<kind>/<key>.json with an envelope
{kind, key, source, first_fetched_at, fetched_at, data}. Records are never
deleted, so history keeps growing past the API's rolling 28/30-day window.
The DuckDB database is always rebuilt from this store.
"""

from __future__ import annotations

import json
import os
import re
from collections.abc import Iterator
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

_UNSAFE = re.compile(r"[^A-Za-z0-9._-]")


def safe_key(key: str) -> str:
    return _UNSAFE.sub("-", str(key))


def _atomic_write(path: Path, content: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_bytes(content)
    os.replace(tmp, path)


def now_utc() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class RawStore:
    def __init__(self, root: Path) -> None:
        self.root = root

    def path(self, kind: str, key: str, ext: str = "json") -> Path:
        return self.root / kind / f"{safe_key(key)}.{ext}"

    def exists(self, kind: str, key: str, ext: str = "json") -> bool:
        return self.path(kind, key, ext).exists()

    def read(self, kind: str, key: str) -> dict[str, Any] | None:
        path = self.path(kind, key)
        if not path.exists():
            return None
        return json.loads(path.read_text())

    def put(self, kind: str, key: str, data: Any, *, source: str) -> str:
        """Write a record. Returns "new", "updated" or "unchanged"."""
        old = self.read(kind, key)
        now = now_utc()
        if old is None:
            status, first = "new", now
        else:
            status = "unchanged" if old.get("data") == data else "updated"
            first = old.get("first_fetched_at") or old.get("fetched_at") or now
        envelope = {
            "kind": kind,
            "key": key,
            "source": source,
            "first_fetched_at": first,
            "fetched_at": now,
            "data": data,
        }
        _atomic_write(self.path(kind, key), json.dumps(envelope, ensure_ascii=False, indent=1).encode())
        return status

    def put_bytes(self, kind: str, key: str, ext: str, content: bytes) -> str:
        path = self.path(kind, key, ext)
        status = "new" if not path.exists() else ("unchanged" if path.read_bytes() == content else "updated")
        if status != "unchanged":
            _atomic_write(path, content)
        return status

    def iter_data(self, kind: str) -> Iterator[tuple[str, Any]]:
        folder = self.root / kind
        if not folder.is_dir():
            return
        for path in sorted(folder.glob("*.json")):
            envelope = json.loads(path.read_text())
            yield envelope.get("key", path.stem), envelope.get("data")

    def kinds(self) -> list[str]:
        if not self.root.is_dir():
            return []
        return sorted(p.name for p in self.root.iterdir() if p.is_dir() and not p.name.startswith("_"))

    def keys(self, kind: str) -> list[str]:
        folder = self.root / kind
        if not folder.is_dir():
            return []
        return sorted(p.stem for p in folder.iterdir() if p.is_file() and not p.name.endswith(".tmp"))
