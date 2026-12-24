"""Minimal Polar AccessLink v3 client (user-token endpoints only).

Reference: https://www.polar.com/accesslink-api/
"""

from __future__ import annotations

import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any

import httpx

BASE_URL = "https://www.polaraccesslink.com"


class AccessLinkError(RuntimeError):
    def __init__(self, message: str, status: int | None = None) -> None:
        super().__init__(message)
        self.status = status


class AuthError(AccessLinkError):
    """The token is invalid or revoked: run `neverhealth auth` again."""


class ConsentError(AccessLinkError):
    """The user has not accepted all mandatory consents in Polar Flow."""


@dataclass
class RateLimit:
    """Last seen RateLimit-* headers as (15 min window, 24 h window)."""

    usage: tuple[int, int] | None = None
    limit: tuple[int, int] | None = None
    reset_s: tuple[int, int] | None = None

    def as_dict(self) -> dict[str, Any]:
        return {"usage": self.usage, "limit": self.limit, "reset_s": self.reset_s}


def _pair(value: str | None) -> tuple[int, int] | None:
    if not value:
        return None
    try:
        parts = [int(float(p)) for p in value.split(",") if p.strip()]
    except ValueError:
        return None
    return (parts[0], parts[-1]) if parts else None


def _params(params: Mapping[str, Any] | None) -> dict[str, str] | None:
    if not params:
        return None
    out = {}
    for key, value in params.items():
        if value is None:
            continue
        out[key] = ("true" if value else "false") if isinstance(value, bool) else str(value)
    return out


class AccessLink:
    def __init__(
        self,
        access_token: str,
        user_id: int,
        *,
        base_url: str = BASE_URL,
        transport: httpx.BaseTransport | None = None,
        max_retries: int = 5,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.user_id = user_id
        self.max_retries = max_retries
        self.rate = RateLimit()
        self.requests = 0
        self._sleep = sleep
        self._http = httpx.Client(
            base_url=base_url,
            headers={
                "Authorization": f"Bearer {access_token}",
                "Accept": "application/json",
                "User-Agent": "neverhealth/0.1",
            },
            timeout=httpx.Timeout(60.0),
            transport=transport,
        )

    def __enter__(self) -> AccessLink:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()

    def close(self) -> None:
        self._http.close()

    def _track(self, resp: httpx.Response) -> None:
        usage = _pair(resp.headers.get("RateLimit-Usage"))
        if usage is None:
            return
        self.rate = RateLimit(
            usage=usage,
            limit=_pair(resp.headers.get("RateLimit-Limit")),
            reset_s=_pair(resp.headers.get("RateLimit-Reset")),
        )

    def request(
        self,
        method: str,
        path: str,
        *,
        params: Mapping[str, Any] | None = None,
        json: Any = None,
        accept: str | None = None,
        missing: tuple[int, ...] = (204, 404),
    ) -> httpx.Response | None:
        """Send a request. Returns None for the statuses in ``missing`` (no data)."""
        headers = {"Accept": accept} if accept else None
        for attempt in range(self.max_retries + 1):
            last = attempt >= self.max_retries
            try:
                resp = self._http.request(method, path, params=_params(params), json=json, headers=headers)
            except httpx.TransportError as exc:
                if last:
                    raise AccessLinkError(f"{method} {path}: {exc}") from exc
                self._sleep(min(2**attempt, 60))
                continue
            self.requests += 1
            self._track(resp)
            status = resp.status_code
            if status == 429 and not last:
                wait = self.rate.reset_s[0] if self.rate.reset_s else 60
                self._sleep(min(max(wait, 1) + 1, 900))
                continue
            if status >= 500 and not last:
                self._sleep(min(2 ** (attempt + 1), 120))
                continue
            if status in missing:
                return None
            if status == 401:
                raise AuthError(f"{method} {path}: 401 Unauthorized (token revoked or expired)", status)
            if status == 403:
                raise ConsentError(f"{method} {path}: 403 (consents not accepted in Polar Flow?)", status)
            if status >= 400:
                raise AccessLinkError(f"{method} {path}: {status} {resp.text[:300]}", status)
            return resp
        raise AccessLinkError(f"{method} {path}: retries exhausted")

    def get_json(self, path: str, params: Mapping[str, Any] | None = None) -> Any | None:
        resp = self.request("GET", path, params=params)
        if resp is None or not resp.content:
            return None
        return resp.json()

    def get_bytes(self, path: str, accept: str = "*/*") -> bytes | None:
        resp = self.request("GET", path, accept=accept)
        if resp is None or not resp.content:
            return None
        return resp.content
