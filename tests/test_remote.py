import json
import os
import stat

import pytest

from neverhealth.cli import main
from neverhealth.remote import MAGIC, Crypto, DirRemote, RemoteError, keygen, sync, valid_name
from neverhealth.store import RawStore


@pytest.fixture
def crypto(tmp_path):
    keygen(tmp_path / "storage.key")
    return Crypto.from_key_file(tmp_path / "storage.key")


def _write_note(data_dir, line):
    path = data_dir / "notes.txt"
    path.write_text((path.read_text() if path.exists() else "# header\n") + line + "\n")


def test_keygen(tmp_path):
    public = keygen(tmp_path / "k")
    assert stat.S_IMODE((tmp_path / "k").stat().st_mode) == 0o600
    assert Crypto.from_key_file(tmp_path / "k").public_b64 == public
    with pytest.raises(RemoteError):
        keygen(tmp_path / "k")  # never overwrite: that would orphan everything already uploaded


def test_two_machines_and_a_phone(tmp_path, crypto):
    bucket = DirRemote(tmp_path / "bucket")
    a, b = tmp_path / "a", tmp_path / "b"
    RawStore(a / "raw").put("sleep", "2026-11-09", {"sleep_score": 71, "marker": "PLAINTEXT-MARKER"}, source="t")
    RawStore(a / "raw").put_bytes("exercise_fit", "X1", "fit", b"FITDATA")
    (a / "raw/_responses").mkdir()
    (a / "raw/_responses/sleep.json").write_text("{}")
    _write_note(a, "2026-11-09  laat naar bed #laat")

    first = sync(a, bucket, crypto)
    assert sorted(first.uploaded) == ["notes.txt", "raw/exercise_fit/X1.fit", "raw/sleep/2026-11-09.json"]
    # Only ciphertext in the bucket, and debug responses stay local.
    for path in (tmp_path / "bucket").rglob("*.nh"):
        blob = path.read_bytes()
        assert blob.startswith(MAGIC) and b"PLAINTEXT" not in blob and b"laat" not in blob

    # The phone can encrypt with the public key only, and cannot read anything back.
    phone = Crypto.for_upload_only(crypto.public_b64)
    envelope = {"kind": "ble_sleep", "key": "2026-11-12", "source": "ble", "fetched_at": "2026-11-12T07:00:00+00:00",
                "data": {"x": 1}}
    bucket.put("raw/ble_sleep/2026-11-12.json.nh", phone.seal(json.dumps(envelope).encode()))
    with pytest.raises(RemoteError):
        phone.open(bucket.get("raw/ble_sleep/2026-11-12.json.nh"))

    second = sync(b, bucket, crypto)
    assert len(second.downloaded) == 4
    for name in ["raw/sleep/2026-11-09.json", "raw/exercise_fit/X1.fit", "notes.txt"]:
        assert (b / name).read_bytes() == (a / name).read_bytes()
    assert json.loads((b / "raw/ble_sleep/2026-11-12.json").read_text()) == envelope

    again = sync(a, bucket, crypto)
    assert again.downloaded == ["raw/ble_sleep/2026-11-12.json"] and not again.uploaded
    quiet = sync(a, bucket, crypto)
    assert not (quiet.uploaded or quiet.downloaded or quiet.merged) and quiet.unchanged == 4


def test_conflicts(tmp_path, crypto):
    bucket = DirRemote(tmp_path / "bucket")
    a, b = tmp_path / "a", tmp_path / "b"
    RawStore(a / "raw").put("sleep", "d", {"v": 1}, source="t")
    _write_note(a, "2026-11-01  één")
    sync(a, bucket, crypto)
    sync(b, bucket, crypto)

    # Both machines change the same record and both add a note before syncing.
    def envelope(v, fetched):
        return {"kind": "sleep", "key": "d", "source": "t", "first_fetched_at": "2026-11-01T00:00:00+00:00",
                "fetched_at": fetched, "data": {"v": v}}
    (a / "raw/sleep/d.json").write_text(json.dumps(envelope(2, "2026-11-03T00:00:00+00:00")))
    (b / "raw/sleep/d.json").write_text(json.dumps(envelope(3, "2026-11-02T00:00:00+00:00")))
    _write_note(a, "2026-11-02  twee")
    _write_note(b, "2026-11-03  drie")
    sync(a, bucket, crypto)
    result = sync(b, bucket, crypto)
    assert result.merged == ["notes.txt"] and result.downloaded == ["raw/sleep/d.json"]
    assert result.uploaded == ["notes.txt"]  # the newest record is already in the bucket
    assert json.loads((b / "raw/sleep/d.json").read_text())["data"] == {"v": 2}  # fetched last wins
    notes = (b / "notes.txt").read_text().splitlines()
    assert notes == ["# header", "2026-11-01  één", "2026-11-02  twee", "2026-11-03  drie"]

    sync(a, bucket, crypto)
    assert (a / "notes.txt").read_text() == (b / "notes.txt").read_text()


def test_cli_sync_with_remote_dir(tmp_path, monkeypatch, capsys):
    data, bucket, key = tmp_path / "data", tmp_path / "bucket", tmp_path / "storage.key"
    monkeypatch.setenv("NEVERHEALTH_REMOTE_DIR", str(bucket))
    monkeypatch.setenv("NEVERHEALTH_STORAGE_KEY", str(key))
    monkeypatch.setenv("NEVERHEALTH_TOKEN_PATH", str(tmp_path / "no-token.json"))
    main(["--data-dir", str(data), "keygen"])
    RawStore(data / "raw").put("sleep", "2026-11-09", {"sleep_score": 71}, source="t")
    main(["--data-dir", str(data), "sync"])
    out = capsys.readouterr().out
    assert "1 geüpload" in out and "Database gebouwd" in out
    assert (bucket / "raw/sleep/2026-11-09.json.nh").exists()


def test_sync_skips_accesslink_unless_asked(tmp_path, monkeypatch, capsys):
    """AccessLink is off by default: a plain sync never calls it, also when an old token is still there."""
    import pytest

    from neverhealth import cli

    data, bucket, key = tmp_path / "data", tmp_path / "bucket", tmp_path / "storage.key"
    monkeypatch.setenv("NEVERHEALTH_REMOTE_DIR", str(bucket))
    monkeypatch.setenv("NEVERHEALTH_STORAGE_KEY", str(key))
    monkeypatch.setenv("NEVERHEALTH_TOKEN_PATH", str(tmp_path / "no-token.json"))

    def no_polar(*_args):
        raise AssertionError("AccessLink was called")

    monkeypatch.setattr(cli, "_sync_polar", no_polar)
    main(["--data-dir", str(data), "keygen"])
    main(["--data-dir", str(data), "sync"])
    main(["--data-dir", str(data), "sync", "--no-polar"])  # the old option still works
    assert "Database gebouwd" in capsys.readouterr().out
    with pytest.raises(SystemExit, match="Geen Polar-token"):
        main(["--data-dir", str(data), "sync", "--polar"])


def test_opens_what_the_phone_app_seals():
    """tests/fixtures/phone-sealed.nh comes from android/app CryptoTest (test key: secret = bytes 0..31)."""
    from pathlib import Path

    from nacl.public import PrivateKey

    secret = PrivateKey(bytes(range(32)))
    blob = (Path(__file__).parent / "fixtures/phone-sealed.nh").read_bytes()
    plain = Crypto(secret.public_key, secret).open(blob)
    assert json.loads(plain) == {"kind": "ble_sleep", "key": "2026-11-12", "data": {"x": 1}}


def test_phone_config(tmp_path, monkeypatch):
    from datetime import date

    from neverhealth import body
    from neverhealth.remote import MAGIC
    from neverhealth.config import Settings
    from neverhealth.phone import PhoneSetupError, build_config

    store = RawStore(tmp_path / "raw")
    store.put("sleep", "2026-11-09", {"device_id": "TESTDEV1"}, source="t")
    store.put("physical_info", "2026-11-09", {
        "weight": 75.0, "height": 180.0, "birthday": "1990-01-01", "gender": "MALE", "maximum_heart_rate": 190,
        "resting_heart_rate": 60, "vo2_max": 42, "training_background": "REGULAR",
        "typical_day": "MOSTLY_SITTING", "sleep_goal": "PT8H"}, source="t")
    keygen(tmp_path / "storage.key")
    settings = Settings(client_id=None, client_secret=None, redirect_uri="", data_dir=tmp_path,
                        token_path=tmp_path / "t.json", storage_key_path=tmp_path / "storage.key",
                        s3_endpoint="https://acc.r2.cloudflarestorage.com", s3_bucket="neverhealth")
    monkeypatch.delenv("NEVERHEALTH_PHONE_S3_ACCESS_KEY_ID", raising=False)
    with pytest.raises(PhoneSetupError):
        build_config(settings)  # the phone gets its own token, never the laptop's
    monkeypatch.setenv("NEVERHEALTH_PHONE_S3_ACCESS_KEY_ID", "phone-id")
    monkeypatch.setenv("NEVERHEALTH_PHONE_S3_SECRET_ACCESS_KEY", "phone-secret")
    cfg = build_config(settings)
    assert cfg["deviceId"] == "TESTDEV1" and cfg["accessKeyId"] == "phone-id"
    assert cfg["publicKey"] == Crypto.from_key_file(tmp_path / "storage.key").public_b64
    assert "secret" not in json.dumps(cfg).replace("secretAccessKey", "").replace("phone-secret", "")
    assert cfg["ftu"]["trainingBackground"] == 20 and cfg["ftu"]["sleepGoalMinutes"] == 480
    assert cfg["body"] == []
    body.save(store, {"maxHr": 195}, date(2026, 11, 20))
    cfg = build_config(settings)
    assert cfg["body"] == [{"from": "2026-11-20", "maxHr": 195}] and cfg["ftu"]["maxHr"] == 190
    # The record goes to the bucket as physical_info does: encrypted, by the same sync.
    bucket = DirRemote(tmp_path / "bucket")
    sync(tmp_path, bucket, Crypto.from_key_file(tmp_path / "storage.key"))
    blobs = {name: bucket.get(name) for name in bucket.list()}
    for name in ("raw/physical_info/2026-11-09.json.nh", "raw/body_settings/2026-11-20.json.nh"):
        assert blobs[name].startswith(MAGIC) and b"maxHr" not in blobs[name] and b"birthday" not in blobs[name]


def test_phone_config_with_the_polar_values(tmp_path, monkeypatch, capsys):
    """Each different base goes to the app with its date. A missing value stops only the setup of the band."""
    from neverhealth.config import Settings
    from neverhealth.phone import PhoneSetupError, build_config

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
    assert capsys.readouterr() == ("", "")


def test_phone_log(tmp_path, capsys):
    """What the app sends for debugging (Diagnostics.kt) is readable with `phone-log` and shows in `status`."""
    data = tmp_path / "data"
    store = RawStore(data / "raw")
    store.put("_phone_state", "2026-11-09", {
        "taken_at": "2026-11-09T11:00:00Z", "status": {"last_result": "9 nov 12:00: ok, 12 geüpload",
        "band_firmware": {"version": "1.2.3", "read_at": "2026-11-09T12:00:00"}},
        "checks": {"bluetooth_on": True, "associated": False}}, source="neverhealth-app")
    store.put("_phone_log", "2026-11-08", {"date": "2026-11-08", "lines": ["10:00:00 oud"]}, source="neverhealth-app")
    store.put("_phone_log", "2026-11-09", {"date": "2026-11-09", "lines": [
        "11:59:01 Verbindingstest ok: batterij 80%", "12:00:00 Sync vanaf 2026-11-08: 9 nieuw/gewijzigd"]}, source="neverhealth-app")
    store.put("_phone_sdklog", "2026-11-09", {"date": "2026-11-09", "lines": ["11:59:00 GATT connected"]}, source="neverhealth-app")

    main(["--data-dir", str(data), "phone-log", "--no-sync"])
    out = capsys.readouterr().out
    assert '"version": "1.2.3"' in out and '"associated": false' in out and "Sync vanaf 2026-11-08" in out and "oud" not in out

    main(["--data-dir", str(data), "phone-log", "--no-sync", "--sdk", "--log-only"])
    out = capsys.readouterr().out
    assert "GATT connected" in out and "taken_at" not in out

    main(["--data-dir", str(data), "phone-log", "--no-sync", "--date", "2026-11-08", "--log-only"])
    assert "10:00:00 oud" in capsys.readouterr().out

    main(["--data-dir", str(data), "status"])
    assert "Telefoon: status van" in capsys.readouterr().out


def _band_envelope(fetched, blocks):
    return {"kind": "ble_hr247", "key": "2026-11-11", "source": "ble", "first_fetched_at": fetched, "fetched_at": fetched,
            "data": [{"date": "2026-11-11", "samples": [{"startTime": t, "hrSamples": [60]} for t in blocks]}]}


def test_laptop_never_overwrites_a_phone_upload_it_did_not_see(tmp_path, crypto):
    """The phone uploads between the laptop's read and its write: the write stops, the next sync merges."""
    bucket = DirRemote(tmp_path / "bucket")
    laptop = tmp_path / "laptop"
    phone = Crypto.for_upload_only(crypto.public_b64)
    name = "raw/ble_hr247/2026-11-11.json.nh"
    bucket.put(name, phone.seal(json.dumps(_band_envelope("2026-11-11T08:00:00+00:00", ["08:00"])).encode()))
    sync(laptop, bucket, crypto)
    # The laptop holds a block that the phone version lacks (a read after a reset of the band).
    record = laptop / "raw/ble_hr247/2026-11-11.json"
    record.write_text(json.dumps(_band_envelope("2026-11-11T08:00:00+00:00", ["07:00", "08:00"])))

    real_list = bucket.list

    def list_then_phone_uploads():
        listing = real_list()
        # The phone's next upload lands between the laptop's listing and its write.
        bucket.put(name, phone.seal(json.dumps(_band_envelope("2026-11-11T10:00:00+00:00", ["08:00", "10:00"])).encode()))
        return listing

    bucket.list = list_then_phone_uploads
    first = sync(laptop, bucket, crypto)
    assert first.conflicts == ["raw/ble_hr247/2026-11-11.json"] and not first.uploaded
    bucket.list = real_list

    second = sync(laptop, bucket, crypto)
    assert second.uploaded == ["raw/ble_hr247/2026-11-11.json"] and not second.conflicts
    blocks = [s["startTime"] for s in json.loads(crypto.open(bucket.get(name)))["data"][0]["samples"]]
    assert blocks == ["07:00", "08:00", "10:00"]  # the laptop's block and both phone uploads


def test_a_damaged_object_does_not_stop_the_sync(tmp_path, crypto):
    bucket = DirRemote(tmp_path / "bucket")
    phone = Crypto.for_upload_only(crypto.public_b64)
    bucket.put("raw/ble_sleep/2026-11-10.json.nh", b"NH1\nnot a sealed box")
    bucket.put("raw/ble_sleep/2026-11-11.json.nh", phone.seal(json.dumps({"data": [1]}).encode()))
    result = sync(tmp_path / "laptop", bucket, crypto)
    assert list(result.failed) == ["raw/ble_sleep/2026-11-10.json"]
    assert result.downloaded == ["raw/ble_sleep/2026-11-11.json"]
    assert not (tmp_path / "laptop/raw/ble_sleep/2026-11-10.json").exists()
    # It stays in the list until it is repaired; the rest is unchanged.
    again = sync(tmp_path / "laptop", bucket, crypto)
    assert list(again.failed) == ["raw/ble_sleep/2026-11-10.json"] and again.unchanged == 1


def test_a_new_local_file_does_not_replace_an_object_that_appeared(tmp_path, crypto):
    bucket = DirRemote(tmp_path / "bucket")
    RawStore(tmp_path / "laptop/raw").put("sleep", "d", {"v": 1}, source="t")
    real_list = bucket.list
    bucket.list = lambda: {}  # the object appears after the listing
    bucket.put("raw/sleep/d.json.nh", crypto.seal(b'{"data": {"v": 2}}'))
    result = sync(tmp_path / "laptop", bucket, crypto)
    assert result.conflicts == ["raw/sleep/d.json"]
    assert json.loads(crypto.open(bucket.get("raw/sleep/d.json.nh"))) == {"data": {"v": 2}}
    bucket.list = real_list


class _ListedRemote(DirRemote):
    """A bucket that also lists names that a directory cannot hold ("..", absolute): an S3 key can be anything."""

    def __init__(self, root, extra):
        super().__init__(root)
        self.extra = extra

    def list(self):
        return {**super().list(), **{name: "x" for name in self.extra}}

    def get(self, name):
        return self.extra[name] if name in self.extra else super().get(name)


def test_a_name_from_the_bucket_never_writes_outside_the_data_directory(tmp_path, crypto):
    # The phone token and the public key are in the APK: with them, anyone can put any name in the bucket.
    phone = Crypto.for_upload_only(crypto.public_b64)
    evil = phone.seal(b"from the bucket\n")
    outside = tmp_path / "outside.txt"
    bucket = _ListedRemote(tmp_path / "bucket", {
        "raw/../../outside.txt.nh": evil, f"{outside}.nh": evil, "raw/ble_sleep/...nh": evil, "raw/x/...nh": evil,
        "raw/ble_sleep/2026-11-11.json.nh": phone.seal(json.dumps({"data": [1]}).encode()),
    })
    result = sync(tmp_path / "laptop", bucket, crypto)
    assert result.downloaded == ["raw/ble_sleep/2026-11-11.json"]
    assert sorted(result.rejected) == sorted([str(outside), "raw/../../outside.txt", "raw/ble_sleep/..", "raw/x/.."])
    assert not outside.exists() and not (tmp_path / "laptop/raw/x").exists()
    assert "ongeldige naam" in result.summary()


def test_valid_names():
    for name in ("notes.txt", "raw/ble_ppi247/2026-11-13.json", "raw/_phone_state/2026-11-13.json",
                 "raw/exercise_fit/X1.fit", "raw/ble_training/2026-11-11_U-0-E-20261111-1.json"):
        assert valid_name(name), name
    for name in ("../x", "raw/../x", "raw/a/../b", "/etc/passwd", "raw/a/b/c", "raw/A/x", "raw/a/..", "notes.txt/x",
                 "raw/a/x y", ""):
        assert not valid_name(name), name


def test_an_untouched_file_is_not_read_again(tmp_path, crypto):
    bucket = DirRemote(tmp_path / "bucket")
    laptop = tmp_path / "laptop"
    RawStore(laptop / "raw").put("sleep", "d", {"v": 1}, source="t")
    path = laptop / "raw/sleep/d.json"
    assert sync(laptop, bucket, crypto).uploaded == ["raw/sleep/d.json"]

    # Same size and modification time: the sync does not read the file, so it does not see this change.
    st = path.stat()
    path.write_bytes(path.read_bytes().replace(b'"v": 1', b'"v": 2'))
    os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns))
    again = sync(laptop, bucket, crypto)
    assert again.unchanged == 1 and not again.uploaded

    # A new modification time: the sync reads the file and uploads the change.
    os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
    changed = sync(laptop, bucket, crypto)
    assert changed.uploaded == ["raw/sleep/d.json"]
    assert json.loads(crypto.open(bucket.get("raw/sleep/d.json.nh")))["data"] == {"v": 2}

    # Touched without a change: read one time, then the new time is in the state.
    os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 2_000_000_000))
    assert sync(laptop, bucket, crypto).unchanged == 1
    state = json.loads((laptop / ".remote-state.json").read_text())["raw/sleep/d.json"]
    assert state["mtime_ns"] == st.st_mtime_ns + 2_000_000_000 and state["size"] == path.stat().st_size
