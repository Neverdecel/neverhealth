import httpx
import pytest

from neverhealth.client import AccessLink, AccessLinkError, AuthError, ConsentError


def make_client(handler, **kw):
    sleeps = []
    client = AccessLink("tok", 42, transport=httpx.MockTransport(handler), sleep=sleeps.append, **kw)
    return client, sleeps


def test_sends_bearer_and_lowercase_bools():
    seen = {}

    def handler(req):
        seen["auth"] = req.headers["Authorization"]
        seen["query"] = dict(req.url.params)
        return httpx.Response(200, json={"ok": True})

    client, _ = make_client(handler)
    assert client.get_json("/v3/exercises/x", params={"samples": True, "route": False}) == {"ok": True}
    assert seen["auth"] == "Bearer tok"
    assert seen["query"] == {"samples": "true", "route": "false"}


@pytest.mark.parametrize("status", [204, 404])
def test_no_data_statuses_return_none(status):
    client, _ = make_client(lambda req: httpx.Response(status))
    assert client.get_json("/v3/users/sleep") is None


def test_429_waits_for_reset_then_retries():
    calls = []

    def handler(req):
        calls.append(1)
        headers = {"RateLimit-Usage": "520, 900", "RateLimit-Limit": "520, 5100", "RateLimit-Reset": "37, 3000"}
        if len(calls) == 1:
            return httpx.Response(429, headers=headers)
        return httpx.Response(200, json=[], headers=headers)

    client, sleeps = make_client(handler)
    assert client.get_json("/v3/users/sleep") == []
    assert sleeps == [38]
    assert client.rate.usage == (520, 900)
    assert client.requests == 2


def test_5xx_retries_then_raises():
    client, sleeps = make_client(lambda req: httpx.Response(503), max_retries=2)
    with pytest.raises(AccessLinkError):
        client.get_json("/v3/users/sleep")
    assert len(sleeps) == 2


def test_auth_and_consent_errors():
    client, _ = make_client(lambda req: httpx.Response(401))
    with pytest.raises(AuthError):
        client.get_json("/v3/users/sleep")
    client, _ = make_client(lambda req: httpx.Response(403))
    with pytest.raises(ConsentError):
        client.get_json("/v3/users/sleep")
