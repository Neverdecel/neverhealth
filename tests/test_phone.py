"""The configuration that `phone-setup` writes into the app (phone.py). Synthetic values only."""

import pytest

from neverhealth.config import Settings
from neverhealth.phone import PhoneSetupError, build_config
from neverhealth.remote import keygen
from neverhealth.store import RawStore


def test_phone_config_with_the_polar_values(tmp_path, monkeypatch, capsys):
    """Each different base goes to the app with its date. A missing value stops only the setup of the band."""
    monkeypatch.setenv("NEVERHEALTH_PHONE_S3_ACCESS_KEY_ID", "phone-id")
    monkeypatch.setenv("NEVERHEALTH_PHONE_S3_SECRET_ACCESS_KEY", "phone-secret")
    keygen(tmp_path / "storage.key")
    settings = Settings(client_id=None, client_secret=None, redirect_uri="", data_dir=tmp_path,
                        token_path=tmp_path / "t.json", storage_key_path=tmp_path / "storage.key",
                        s3_endpoint="https://example.invalid", s3_bucket="b")
    store = RawStore(tmp_path / "raw")

    def put(day, **values):
        data = {"weight": 75.0, "height": 180.0, "birthday": "1990-01-01", "gender": "MALE", "maximum_heart_rate": 190,
                "resting_heart_rate": 60, "vo2_max": 42} | values
        store.put("physical_info", day, {k: v for k, v in data.items() if v is not None}, source="t")

    assert build_config(settings, "X")["polar"] == [] and build_config(settings, "X")["ftu"] is None
    # No value that the app can use.
    put("2026-11-01", maximum_heart_rate=None, vo2_max=None)
    with pytest.raises(PhoneSetupError, match="physical_info") as stop:
        build_config(settings, "X")
    assert "phone-secret" not in str(stop.value) and "75" not in str(stop.value)
    # The scores can use it, the setup of the band cannot.
    put("2026-11-01", vo2_max=None)
    cfg = build_config(settings, "X")
    base = {"from": "0001-01-01", "sex": "MALE", "restingHr": 60.0, "maxHr": 190.0, "vo2Max": None}
    assert cfg["ftu"] is None and cfg["polar"] == [base]
    # An equal snapshot is not a new base. The band gets the newest complete snapshot.
    put("2026-11-05", vo2_max=None)
    put("2026-11-10", weight=76.0)
    put("2026-11-20", maximum_heart_rate=None, vo2_max=44, weight=77.0)
    cfg = build_config(settings, "X")
    assert cfg["polar"] == [base, base | {"from": "2026-11-10", "vo2Max": 42.0}, base | {"from": "2026-11-20", "vo2Max": 44.0}]
    assert cfg["ftu"]["weightKg"] == 76.0 and cfg["ftu"]["vo2Max"] == 42
    # Two complete snapshots: the newest one goes to the band, also with an incomplete one after it.
    put("2026-11-15", weight=79.0, vo2_max=43, resting_heart_rate=57)
    ftu = build_config(settings, "X")["ftu"]
    assert (ftu["weightKg"], ftu["vo2Max"], ftu["restingHr"]) == (79.0, 43, 57)
    # The changes of the app come back with a new phone-setup: a new phone does not lose them.
    change = {"from": "2026-11-21", "written": "2026-11-21T08:00:00Z", "maxHr": 185, "estimated": ["maxHr"]}
    store.put("_phone_body", "2026-11-21T08-00-00Z", change, source="neverhealth-app")
    assert build_config(settings, "X")["changes"] == [change]
    assert capsys.readouterr() == ("", "")
