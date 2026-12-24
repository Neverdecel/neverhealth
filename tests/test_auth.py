import base64
import socket
import threading
import urllib.request
from urllib.parse import parse_qs, urlparse

import httpx
import pytest

from neverhealth.auth import (
    Token,
    authorize_url,
    exchange_code,
    load_token,
    register_user,
    save_token,
    wait_for_callback,
)
from neverhealth.client import ConsentError


def test_authorize_url():
    q = parse_qs(urlparse(authorize_url("cid", "http://localhost:5000/cb", "st")).query)
    assert q == {
        "response_type": ["code"], "client_id": ["cid"], "redirect_uri": ["http://localhost:5000/cb"],
        "scope": ["accesslink.read_all"], "state": ["st"],
    }


def test_exchange_code_uses_basic_auth_and_form():
    seen = {}

    def handler(req):
        seen["auth"] = req.headers["Authorization"]
        seen["body"] = parse_qs(req.content.decode())
        return httpx.Response(200, json={
            "access_token": "abc", "token_type": "bearer", "expires_in": 31535999, "x_user_id": 627139,
        })

    token = exchange_code("cid", "secret", "the-code", "http://localhost:5000/cb", transport=httpx.MockTransport(handler))
    assert seen["auth"] == "Basic " + base64.b64encode(b"cid:secret").decode()
    assert seen["body"] == {
        "grant_type": ["authorization_code"], "code": ["the-code"], "redirect_uri": ["http://localhost:5000/cb"],
    }
    assert token.user_id == 627139 and token.access_token == "abc"
    assert token.expires_at is not None


@pytest.mark.parametrize("status,expected", [(200, "registered"), (201, "registered"), (409, "already-registered")])
def test_register_user(status, expected):
    seen = {}

    def handler(req):
        seen["json"] = req.content
        return httpx.Response(status, json={})

    token = Token(access_token="abc", user_id=1, obtained_at="2026-12-07T00:00:00+00:00")
    assert register_user(token, "m-1", transport=httpx.MockTransport(handler)) == expected
    assert seen["json"] == b'{"member-id":"m-1"}'


def test_register_user_consent():
    token = Token(access_token="abc", user_id=1, obtained_at="2026-12-07T00:00:00+00:00")
    with pytest.raises(ConsentError):
        register_user(token, "m-1", transport=httpx.MockTransport(lambda r: httpx.Response(403)))


def test_token_roundtrip_is_private(tmp_path):
    path = tmp_path / ".secrets" / "token.json"
    save_token(path, Token(access_token="abc", user_id=1, obtained_at="2026-12-07T00:00:00+00:00"))
    assert path.stat().st_mode & 0o777 == 0o600
    assert path.parent.stat().st_mode & 0o777 == 0o700
    assert load_token(path).access_token == "abc"


def test_callback_server_ignores_other_paths():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    redirect = f"http://127.0.0.1:{port}/oauth2_callback"

    def browser():
        for path in ("/favicon.ico", "/oauth2_callback?code=xyz&state=st"):
            for _ in range(50):
                try:
                    urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=2).read()
                    break
                except urllib.error.HTTPError:
                    break
                except OSError:
                    threading.Event().wait(0.05)

    t = threading.Thread(target=browser)
    t.start()
    result = wait_for_callback(redirect, timeout_s=10)
    t.join()
    assert result == {"code": "xyz", "state": "st"}
