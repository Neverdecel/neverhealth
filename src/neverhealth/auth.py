"""OAuth2 authorization-code flow and user registration for AccessLink."""

from __future__ import annotations

import json
import os
import secrets
import time
import webbrowser
from collections.abc import Callable
from dataclasses import asdict, dataclass
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlparse

import httpx

from .client import BASE_URL, AccessLinkError, ConsentError
from .config import Settings

AUTHORIZE_URL = "https://flow.polar.com/oauth2/authorization"
TOKEN_URL = "https://polarremote.com/v2/oauth2/token"
SCOPE = "accesslink.read_all"


@dataclass
class Token:
    access_token: str
    user_id: int
    obtained_at: str
    expires_in: int | None = None
    token_type: str = "bearer"
    registered: bool = False
    member_id: str | None = None

    @property
    def expires_at(self) -> datetime | None:
        if not self.expires_in:
            return None
        return datetime.fromisoformat(self.obtained_at) + timedelta(seconds=self.expires_in)


def load_token(path: Path) -> Token | None:
    if not path.exists():
        return None
    return Token(**json.loads(path.read_text()))


def save_token(path: Path, token: Token) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(path.parent, 0o700)
    tmp = path.with_suffix(".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as fh:
        json.dump(asdict(token), fh, indent=2)
    os.replace(tmp, path)


def authorize_url(client_id: str, redirect_uri: str, state: str) -> str:
    query = {
        "response_type": "code",
        "client_id": client_id,
        "redirect_uri": redirect_uri,
        "scope": SCOPE,
        "state": state,
    }
    return f"{AUTHORIZE_URL}?{urlencode(query)}"


def wait_for_callback(redirect_uri: str, timeout_s: float = 300) -> dict[str, str]:
    """Serve the redirect URI on localhost once and return its query parameters."""
    parsed = urlparse(redirect_uri)
    host = parsed.hostname or "localhost"
    port = parsed.port or 80
    path = parsed.path or "/"
    result: dict[str, str] = {}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802 (http.server API)
            url = urlparse(self.path)
            if url.path != path:
                self.send_response(404)
                self.end_headers()
                return
            result.update({k: v[0] for k, v in parse_qs(url.query).items()})
            ok = "code" in result
            body = (
                "<h2>neverhealth: gekoppeld.</h2><p>Je kunt dit tabblad sluiten.</p>"
                if ok
                else f"<h2>neverhealth: koppelen mislukt</h2><p>{result.get('error', 'geen code ontvangen')}</p>"
            )
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write(body.encode())

        def log_message(self, *args: object) -> None:
            pass

    server = HTTPServer((host, port), Handler)
    server.timeout = 1
    deadline = time.monotonic() + timeout_s
    try:
        while not result and time.monotonic() < deadline:
            server.handle_request()
    finally:
        server.server_close()
    if not result:
        raise TimeoutError("Geen callback van Polar ontvangen binnen de tijd.")
    return result


def exchange_code(
    client_id: str,
    client_secret: str,
    code: str,
    redirect_uri: str,
    *,
    transport: httpx.BaseTransport | None = None,
) -> Token:
    with httpx.Client(transport=transport, timeout=30) as http:
        resp = http.post(
            TOKEN_URL,
            data={"grant_type": "authorization_code", "code": code, "redirect_uri": redirect_uri},
            auth=(client_id, client_secret),
            headers={"Accept": "application/json;charset=UTF-8"},
        )
    if resp.status_code != 200:
        raise AccessLinkError(f"Token exchange failed: {resp.status_code} {resp.text[:300]}", resp.status_code)
    body = resp.json()
    return Token(
        access_token=body["access_token"],
        user_id=int(body["x_user_id"]),
        obtained_at=datetime.now(timezone.utc).isoformat(timespec="seconds"),
        expires_in=body.get("expires_in"),
        token_type=body.get("token_type", "bearer"),
    )


def register_user(
    token: Token,
    member_id: str,
    *,
    base_url: str = BASE_URL,
    transport: httpx.BaseTransport | None = None,
) -> str:
    """Register the user with our client. Data is only available from this moment on."""
    with httpx.Client(base_url=base_url, transport=transport, timeout=30) as http:
        resp = http.post(
            "/v3/users",
            json={"member-id": member_id},
            headers={"Authorization": f"Bearer {token.access_token}", "Accept": "application/json"},
        )
    if resp.status_code in (200, 201):  # spec says 200, the live API answers 201 Created
        return "registered"
    if resp.status_code == 409:
        return "already-registered"
    if resp.status_code == 403:
        raise ConsentError("Registratie geweigerd (403): accepteer eerst alle verplichte toestemmingen in Polar Flow.")
    raise AccessLinkError(f"User registration failed: {resp.status_code} {resp.text[:300]}", resp.status_code)


def run_auth_flow(settings: Settings, *, open_browser: bool = True, log: Callable[[str], None] = print) -> Token:
    if not settings.client_id or not settings.client_secret:
        raise SystemExit(
            "POLAR_CLIENT_ID / POLAR_CLIENT_SECRET ontbreken. Maak een client op "
            "https://admin.polaraccesslink.com en zet ze in .env (zie .env.example)."
        )
    state = secrets.token_urlsafe(24)
    url = authorize_url(settings.client_id, settings.redirect_uri, state)
    log("Open deze URL om neverhealth toegang te geven tot je Polar-data:")
    log(f"  {url}")
    if open_browser:
        webbrowser.open(url)
    log(f"Wachten op de callback op {settings.redirect_uri} ...")
    params = wait_for_callback(settings.redirect_uri)
    if "error" in params:
        raise SystemExit(f"Polar weigerde de toegang: {params['error']}")
    if params.get("state") != state:
        raise SystemExit("State komt niet overeen: callback genegeerd (mogelijk een oude of vreemde request).")

    token = exchange_code(settings.client_id, settings.client_secret, params["code"], settings.redirect_uri)
    token.member_id = f"neverhealth-{token.user_id}"
    save_token(settings.token_path, token)
    log(f"Token opgeslagen in {settings.token_path} (Polar user id {token.user_id}).")

    status = register_user(token, token.member_id)
    token.registered = True
    save_token(settings.token_path, token)
    log("Gebruiker geregistreerd bij de client." if status == "registered" else "Gebruiker was al geregistreerd.")
    return token
