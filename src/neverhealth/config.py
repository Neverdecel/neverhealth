from __future__ import annotations

import os
from dataclasses import dataclass, replace
from pathlib import Path

from dotenv import load_dotenv

PROJECT_ROOT = Path(__file__).resolve().parents[2]


def _resolve(value: str | os.PathLike[str]) -> Path:
    path = Path(value).expanduser()
    return path if path.is_absolute() else PROJECT_ROOT / path


@dataclass(frozen=True)
class Settings:
    client_id: str | None
    client_secret: str | None
    redirect_uri: str
    data_dir: Path
    token_path: Path
    # Encrypted mirror in the user's own bucket (see remote.py); unset = not used.
    storage_key_path: Path = PROJECT_ROOT / ".secrets/storage.key"
    s3_endpoint: str | None = None
    s3_bucket: str | None = None
    s3_access_key_id: str | None = None
    s3_secret_access_key: str | None = None
    remote_dir: Path | None = None

    @property
    def remote_configured(self) -> bool:
        return bool(self.remote_dir or (self.s3_endpoint and self.s3_bucket))

    @property
    def raw_dir(self) -> Path:
        return self.data_dir / "raw"

    @property
    def db_path(self) -> Path:
        return self.data_dir / "neverhealth.duckdb"

    @property
    def notes_path(self) -> Path:
        return self.data_dir / "notes.txt"

    @property
    def sync_log(self) -> Path:
        return self.data_dir / "sync-log.jsonl"

    def with_data_dir(self, data_dir: str | os.PathLike[str]) -> Settings:
        return replace(self, data_dir=_resolve(data_dir))


def load_settings() -> Settings:
    load_dotenv(PROJECT_ROOT / ".env")
    return Settings(
        client_id=os.environ.get("POLAR_CLIENT_ID") or None,
        client_secret=os.environ.get("POLAR_CLIENT_SECRET") or None,
        redirect_uri=os.environ.get("POLAR_REDIRECT_URI", "http://localhost:5000/oauth2_callback"),
        data_dir=_resolve(os.environ.get("NEVERHEALTH_DATA_DIR", "data")),
        token_path=_resolve(os.environ.get("NEVERHEALTH_TOKEN_PATH", ".secrets/token.json")),
        storage_key_path=_resolve(os.environ.get("NEVERHEALTH_STORAGE_KEY", ".secrets/storage.key")),
        s3_endpoint=os.environ.get("NEVERHEALTH_S3_ENDPOINT") or None,
        s3_bucket=os.environ.get("NEVERHEALTH_S3_BUCKET") or None,
        s3_access_key_id=os.environ.get("NEVERHEALTH_S3_ACCESS_KEY_ID") or None,
        s3_secret_access_key=os.environ.get("NEVERHEALTH_S3_SECRET_ACCESS_KEY") or None,
        remote_dir=_resolve(os.environ["NEVERHEALTH_REMOTE_DIR"]) if os.environ.get("NEVERHEALTH_REMOTE_DIR") else None,
    )
