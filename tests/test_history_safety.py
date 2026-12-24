"""Nothing may destroy a good copy of the history: not a damaged file, not a new phone (synthetic data only)."""

import base64
import hashlib
import itertools
import json
from pathlib import Path

import pytest

from neverhealth.build import build_database
from neverhealth.remote import SUFFIX, Crypto, DirRemote, keygen, sync
from neverhealth.store import RawStore

HR = "raw/ble_hr247/2026-11-10.json"


@pytest.fixture
def crypto(tmp_path):
    keygen(tmp_path / "storage.key")
    return Crypto.from_key_file(tmp_path / "storage.key")


def hr_day(*starts):
    return [{"date": "2026-11-10", "samples": [{"startTime": s, "hrSamples": [60]} for s in starts]}]


def envelope(kind, key, data, fetched="2026-11-10T20:00:00Z"):
    return json.dumps({"kind": kind, "key": key, "source": "test", "first_fetched_at": fetched, "fetched_at": fetched,
                       "data": data}).encode()


def starts(blob):
    return [s["startTime"] for s in json.loads(blob)["data"][0]["samples"]]


# --- A damaged file on the laptop --------------------------------------------------------------


@pytest.mark.parametrize("damaged", [b"", b"\0" * 200, b'{"kind": "ble_hr247", "data": [{"da', b"[]", b'{"kind": "ble_hr247"}'])
def test_a_damaged_file_never_replaces_a_good_object(tmp_path, crypto, damaged):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    RawStore(laptop / "raw").put("ble_hr247", "2026-11-10", hr_day("08:00", "09:00"), source="t")
    sync(laptop, bucket, crypto)
    good = (laptop / HR).read_bytes()

    (laptop / HR).write_bytes(damaged)
    result = sync(laptop, bucket, crypto)
    assert crypto.open(bucket.get(HR + SUFFIX)) == good
    assert (laptop / HR).read_bytes() == good  # the good version is back
    assert list(result.damaged) == [HR] and not result.uploaded
    kept = [p for p in (laptop / "damaged").rglob("*") if p.is_file()]
    assert [p.read_bytes() for p in kept] == [damaged]  # and the damaged file is not deleted
    assert "beschadigd" in result.summary()
    assert not sync(laptop, bucket, crypto).damaged


def test_a_damaged_file_without_an_object_is_not_uploaded(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    (laptop / HR).parent.mkdir(parents=True)
    (laptop / HR).write_bytes(b'{"kind"')
    result = sync(laptop, bucket, crypto)
    assert list(result.damaged) == [HR] and not bucket.list()
    assert (laptop / HR).read_bytes() == b'{"kind"'  # no good version: the file stays where it is


def test_a_damaged_file_does_not_block_a_new_object(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    RawStore(laptop / "raw").put("ble_hr247", "2026-11-10", hr_day("08:00"), source="t")
    sync(laptop, bucket, crypto)
    (laptop / HR).write_bytes(b"")
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("08:00", "10:00"))))
    result = sync(laptop, bucket, crypto)
    assert starts((laptop / HR).read_bytes()) == ["08:00", "10:00"] and not result.failed


def test_a_damaged_object_never_replaces_a_good_file(tmp_path, crypto):
    """An older laptop version could upload half a file: it decrypts, but it is no record."""
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.put(HR + SUFFIX, crypto.seal(b'{"kind": "ble_hr2'))
    result = sync(laptop, bucket, crypto)
    assert list(result.failed) == [HR] and not (laptop / HR).exists()


def test_half_a_notes_file_and_a_changed_fit_file_do_not_replace_the_object(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    RawStore(laptop / "raw").put_bytes("exercise_fit", "X1", "fit", b"0123.FITDATA")
    notes, fit = laptop / "notes.txt", laptop / "raw/exercise_fit/X1.fit"
    notes.write_bytes(b"# header\n2026-11-01  one\n2026-11-02  two\n")
    sync(laptop, bucket, crypto)
    before = {n: crypto.open(bucket.get(n)) for n in bucket.list()}
    notes.write_bytes(b"# header\n2026-11-01  one\n2026-11")
    fit.write_bytes(b"0123.FIT")
    result = sync(laptop, bucket, crypto)
    assert sorted(result.damaged) == ["notes.txt", "raw/exercise_fit/X1.fit"]
    assert {n: crypto.open(bucket.get(n)) for n in bucket.list()} == before
    # A note that the user removed is no damage.
    notes.write_bytes(b"# header\n2026-11-02  two\n")
    assert sync(laptop, bucket, crypto).uploaded == ["notes.txt"]


def test_a_shorter_band_record_is_merged_before_it_replaces_the_object(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    RawStore(laptop / "raw").put("ble_hr247", "2026-11-10", hr_day("08:00", "09:00"), source="t")
    sync(laptop, bucket, crypto)
    # Only the laptop file changed: valid JSON with less data, and one new block.
    (laptop / HR).write_bytes(envelope("ble_hr247", "2026-11-10", hr_day("19:00"), "2099-01-01T00:00:00Z"))
    sync(laptop, bucket, crypto)
    assert starts(crypto.open(bucket.get(HR + SUFFIX))) == ["08:00", "09:00", "19:00"]
    assert starts((laptop / HR).read_bytes()) == ["08:00", "09:00", "19:00"]


def test_a_fuller_phone_version_is_taken_as_it_is(tmp_path, crypto):
    """The laptop must not write its own copy of the same data: that hides from the phone that the object is its own."""
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("08:00"), "2026-11-10T08:00:00Z")))
    sync(laptop, bucket, crypto)
    later = json.loads(envelope("ble_hr247", "2026-11-10", hr_day("08:00", "09:00"), "2026-11-10T09:00:00Z"))
    later["first_fetched_at"] = "2026-11-10T08:00:00Z"
    bucket.put(HR + SUFFIX, crypto.seal(json.dumps(later).encode()))
    etags = bucket.list()
    result = sync(laptop, bucket, crypto)
    assert result.downloaded == [HR] and not result.uploaded and bucket.list() == etags


# --- Lock rules of the bucket ------------------------------------------------------------------


class _S3Errors:
    """A fake S3 client with the answers of R2: a locked object gives 409 ObjectLockedByBucketPolicy, also when the
    condition would fail (R2 documentation, "Error codes"). A failed condition gives 412 PreconditionFailed."""

    def __init__(self, bucket, locked):
        self.bucket, self.locked, self.denied, self.requests = bucket, locked, (), 0

    def _access(self, Key, operation):
        from botocore.exceptions import ClientError

        self.requests += 1
        if Key.startswith(self.denied):
            raise ClientError({"Error": {"Code": "AccessDenied"}, "ResponseMetadata": {"HTTPStatusCode": 403}}, operation)

    def get_object(self, *, Bucket, Key):
        import io

        self._access(Key, "GetObject")
        return {"Body": io.BytesIO(self.bucket.get(Key))}

    def put_object(self, *, Bucket, Key, Body, ContentType, IfMatch=None, IfNoneMatch=None):
        from botocore.exceptions import ClientError

        def refuse(status, code):
            raise ClientError({"Error": {"Code": code}, "ResponseMetadata": {"HTTPStatusCode": status}}, "PutObject")

        self._access(Key, "PutObject")
        old = self.bucket.list().get(Key)
        if old and Key.startswith(self.locked):
            refuse(409, "ObjectLockedByBucketPolicy")
        if (IfNoneMatch and old) or (IfMatch and IfMatch.strip('"') != old):
            refuse(412, "PreconditionFailed")
        return {"ETag": f'"{self.bucket.put(Key, Body)}"'}


def locked_bucket(root, *prefixes):
    from neverhealth.remote import S3Remote

    disk = DirRemote(root)
    remote = S3Remote.__new__(S3Remote)
    remote.bucket, remote.client = "test", _S3Errors(disk, prefixes)
    remote.list = disk.list
    return remote


def test_a_locked_object_is_not_a_conflict_and_does_not_stop_the_sync(tmp_path, crypto):
    bucket, laptop = locked_bucket(tmp_path / "bucket", "raw/sleep/"), tmp_path / "laptop"
    store = RawStore(laptop / "raw")
    store.put("sleep", "2026-11-08", {"v": 1}, source="accesslink")
    first = sync(laptop, bucket, crypto)
    assert first.uploaded == ["raw/sleep/2026-11-08.json"] and not first.locked  # a new object is allowed

    # `sync --polar` gets a changed day and a new day.
    store.put("sleep", "2026-11-08", {"v": 2}, source="accesslink")
    store.put("sleep", "2026-11-09", {"v": 1}, source="accesslink")
    store.put("sport", "z", {"v": 1}, source="accesslink")
    result = sync(laptop, bucket, crypto)
    assert result.locked == ["raw/sleep/2026-11-08.json"] and not result.conflicts
    assert result.uploaded == ["raw/sleep/2026-11-09.json", "raw/sport/z.json"]
    assert "vergrendeld" in result.summary() and "tegelijk gewijzigd" not in result.summary()
    assert json.loads(crypto.open(bucket.get("raw/sleep/2026-11-08.json" + SUFFIX)))["data"] == {"v": 1}
    assert store.read("sleep", "2026-11-08")["data"] == {"v": 2}  # the new version stays on the laptop


def test_a_changed_object_is_still_a_conflict(tmp_path, crypto):
    from neverhealth.remote import Conflict

    bucket = locked_bucket(tmp_path / "bucket", "raw/sleep/")
    bucket.put("raw/ble_sleep/x.json.nh", b"1", if_none_match=True)
    with pytest.raises(Conflict):
        bucket.put("raw/ble_sleep/x.json.nh", b"2", if_none_match=True)


# --- A phone that finds an object that is not its own ------------------------------------------

PARTS = "raw/_phone_parts/"


def part(bucket, crypto, kind, key, data, fetched, tag="0123456789ab"):
    """What R2Client uploads when the object of the day is not its own (Outbox.kt)."""
    name = f"{PARTS}{kind}.{key}.{tag}.json"
    phone = Crypto.for_upload_only(crypto.public_b64)
    bucket.put(name + SUFFIX, phone.seal(envelope(kind, key, data, fetched)), if_none_match=True)
    return name


def test_a_new_phone_after_a_reset_keeps_the_full_day(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("00:00", "08:00"))))
    name = part(bucket, crypto, "ble_hr247", "2026-11-10", hr_day("19:00"), "2026-11-10T21:00:00Z")
    result = sync(laptop, bucket, crypto)
    assert not result.failed and not result.rejected
    assert starts((laptop / HR).read_bytes()) == ["00:00", "08:00", "19:00"]
    assert starts(crypto.open(bucket.get(HR + SUFFIX))) == ["00:00", "08:00", "19:00"]
    assert (laptop / name).exists() and name + SUFFIX in bucket.list()  # the part itself stays
    quiet = sync(laptop, bucket, crypto)
    assert not (quiet.uploaded or quiet.downloaded or quiet.merged or quiet.conflicts)

    # The phone replaces its own part later that day.
    bucket.put(name + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("19:00", "20:00"), "2026-11-10T22:00:00Z")))
    sync(laptop, bucket, crypto)
    assert starts(crypto.open(bucket.get(HR + SUFFIX))) == ["00:00", "08:00", "19:00", "20:00"]

    # A restore on an empty machine, and the laptop file lost with only the bucket left.
    sync(tmp_path / "restored", bucket, crypto)
    assert starts((tmp_path / "restored" / HR).read_bytes()) == ["00:00", "08:00", "19:00", "20:00"]


def test_a_part_without_a_day_object_makes_the_day(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    part(bucket, crypto, "ble_hr247", "2026-11-10", hr_day("19:00"), "2026-11-10T21:00:00Z")
    sync(laptop, bucket, crypto)
    assert starts((laptop / HR).read_bytes()) == ["19:00"] and HR + SUFFIX in bucket.list()


def test_an_older_laptop_mirrored_the_part_and_the_new_version_merges_it(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("00:00"))))
    name = part(bucket, crypto, "ble_hr247", "2026-11-10", hr_day("19:00"), "2026-11-10T21:00:00Z")
    sync(laptop, bucket, crypto)
    # The older version: the part is a plain file for it, and it did not merge it.
    state = json.loads((laptop / ".remote-state.json").read_text())
    state[name].pop("merged")
    (laptop / ".remote-state.json").write_text(json.dumps(state))
    (laptop / HR).unlink()
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("00:00"))))
    sync(laptop, bucket, crypto)
    assert starts((laptop / HR).read_bytes()) == ["00:00", "19:00"]


def test_a_part_can_only_name_a_phone_record(tmp_path, crypto):
    """The phone token can write any object: the names inside a part are not trusted."""
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    for i, (kind, key) in enumerate([("sleep", "2026-11-08"), ("ble_x/../..", "y"), ("ble_sleep", "../../../evil"), ("_phone_parts", "x")]):
        bucket.put(f"{PARTS}p{i}.json{SUFFIX}", crypto.seal(envelope(kind, key, [1])))
    result = sync(laptop, bucket, crypto)
    assert len(result.failed) == 4
    assert {p.parent.name for p in laptop.rglob("*.json") if p.name != ".remote-state.json"} <= {"_phone_parts"}


def test_a_damaged_laptop_file_and_a_restore_with_parts(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.put(HR + SUFFIX, crypto.seal(envelope("ble_hr247", "2026-11-10", hr_day("00:00"))))
    sync(laptop, bucket, crypto)
    (laptop / HR).write_bytes(b"\0\0\0\0")
    part(bucket, crypto, "ble_hr247", "2026-11-10", hr_day("19:00"), "2026-11-10T21:00:00Z")
    result = sync(laptop, bucket, crypto)
    assert list(result.damaged) == [HR]
    sync(laptop, bucket, crypto)
    sync(tmp_path / "restored", bucket, crypto)
    for root in (laptop, tmp_path / "restored"):
        assert starts((root / HR).read_bytes()) == ["00:00", "19:00"]


def test_the_bucket_that_two_phones_wrote(tmp_path):
    """End to end: tests/fixtures/phone-bucket is what NewPhoneTest (android) uploaded: the old phone with the full day,
    then a new phone after a reset of the band. The laptop merges it, and a restore from the bucket has it all."""
    import shutil

    from nacl.public import PrivateKey

    secret = PrivateKey(bytes(range(32)))
    crypto = Crypto(secret.public_key, secret)
    shutil.copytree(Path(__file__).parent / "fixtures/phone-bucket", tmp_path / "bucket")
    bucket = DirRemote(tmp_path / "bucket")
    for machine in ("laptop", "restored"):
        result = sync(tmp_path / machine, bucket, crypto)
        assert not result.failed and not result.rejected
        assert starts((tmp_path / machine / HR).read_bytes()) == ["00:00", "08:00", "19:00", "20:00"]
    assert starts(crypto.open(bucket.get(HR + SUFFIX))) == ["00:00", "08:00", "19:00", "20:00"]


def test_an_older_laptop_version_keeps_every_object(tmp_path, crypto):
    """The older sync knows no parts: it must accept the name and mirror the file, so nothing is lost."""
    from neverhealth.remote import valid_name

    assert valid_name("raw/_phone_parts/ble_training.2026-11-11_U-0-20261111-E-080000-TSESS.BPB.0123456789ab.json")


# --- The order of the versions, and refused files ----------------------------------------------


def night(hours):
    return [{"date": "2026-11-10", "result": {"sleepStartTime": "2026-11-09T23:00:00+01:00",
                                              "sleepEndTime": f"2026-11-10T{hours - 1:02}:00:00+01:00"}}]


@pytest.mark.parametrize("base, newer", [((6, "06"), (8, "09")), ((8, "09"), (6, "06")), ((8, "06"), (1, "15"))])
def test_the_longest_night_survives_a_part(tmp_path, crypto, base, newer):
    bucket, laptop, name = DirRemote(tmp_path / "bucket"), tmp_path / "laptop", "raw/ble_sleep/2026-11-10.json"
    bucket.put(name + SUFFIX, crypto.seal(envelope("ble_sleep", "2026-11-10", night(base[0]), f"2026-11-10T{base[1]}:00:00Z")))
    part(bucket, crypto, "ble_sleep", "2026-11-10", night(newer[0]), f"2026-11-10T{newer[1]}:00:00Z")
    sync(laptop, bucket, crypto)
    assert json.loads((laptop / name).read_bytes())["data"] == night(8)
    assert json.loads(crypto.open(bucket.get(name + SUFFIX)))["data"] == night(8)


@pytest.mark.parametrize("as_part", [True, False])
def test_a_shorter_phone_training_does_not_win(tmp_path, crypto, as_part):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    kind, key = "phone_training", "2026-11-10T08-00-00"
    name = f"raw/{kind}/{key}.json"
    bucket.put(name + SUFFIX, crypto.seal(envelope(kind, key, {"hr": [120] * 50})))
    sync(laptop, bucket, crypto)
    short, later = {"hr": [120]}, "2026-11-10T21:00:00Z"
    if as_part:
        part(bucket, crypto, kind, key, short, later)
    else:  # an older app replaced the object
        bucket.put(name + SUFFIX, crypto.seal(envelope(kind, key, short, later)))
    sync(laptop, bucket, crypto)
    for blob in ((laptop / name).read_bytes(), crypto.open(bucket.get(name + SUFFIX))):
        assert len(json.loads(blob)["data"]["hr"]) == 50


@pytest.mark.parametrize("read", [True, False])
def test_one_refused_file_does_not_stop_the_sync(tmp_path, crypto, read):
    bucket, laptop = locked_bucket(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.client.denied = ("raw/ble_hr247/2026-11-10",)
    names = [f"raw/ble_hr247/2026-11-{d}.json" for d in (10, 11, 12)]
    for d in (10, 11, 12):
        if read:
            DirRemote(tmp_path / "bucket").put(names[d - 10] + SUFFIX, crypto.seal(envelope("ble_hr247", f"2026-11-{d}", hr_day("08:00"))))
        else:
            RawStore(laptop / "raw").put("ble_hr247", f"2026-11-{d}", hr_day("08:00"), source="t")
    result = sync(laptop, bucket, crypto)
    assert list(result.refused) == names[:1] and "403 AccessDenied" in result.refused[names[0]]
    assert (result.downloaded if read else result.uploaded) == names[1:]
    assert "geweigerd" in result.summary()
    bucket.client.denied = ()
    again = sync(laptop, bucket, crypto)
    assert (again.downloaded if read else again.uploaded) == names[:1] and not again.refused


def test_a_wrong_token_stops_early_with_one_message(tmp_path, crypto):
    from neverhealth.remote import RemoteError

    bucket, laptop = locked_bucket(tmp_path / "bucket"), tmp_path / "laptop"
    bucket.client.denied = ("",)
    for d in range(10, 30):
        RawStore(laptop / "raw").put("ble_hr247", f"2026-11-{d}", hr_day("08:00"), source="t")
    with pytest.raises(RemoteError, match="weigert elk bestand.*403 AccessDenied.*token"):
        sync(laptop, bucket, crypto)
    assert bucket.client.requests == 5
    assert len(list((laptop / "raw").rglob("*.json"))) == 20


def test_a_refused_list_gives_the_same_message(tmp_path, crypto):
    from botocore.exceptions import ClientError

    from neverhealth.remote import RemoteError, S3Remote

    class Client:
        def get_paginator(self, _):
            raise ClientError({"Error": {"Code": "AccessDenied"}, "ResponseMetadata": {"HTTPStatusCode": 403}}, "ListObjectsV2")

    remote = S3Remote.__new__(S3Remote)
    remote.bucket, remote.client = "test", Client()
    with pytest.raises(RemoteError, match="403 AccessDenied.*token"):
        sync(tmp_path / "laptop", remote, crypto)


# --- The recharge belongs to the night that wins ------------------------------------------------

RECHARGE = "raw/ble_nightly_recharge/2026-11-10.json"
# The same cases run on the phone (BandReadTest).
RECHARGES = json.loads((Path(__file__).parent / "fixtures/merge/recharge.json").read_text())


def recharges_in(bucket, crypto):
    """The data of each recharge version in the bucket."""
    return [json.loads(crypto.open(bucket.get(n)))["data"] for n in bucket.list() if "ble_nightly_recharge" in n]


@pytest.mark.parametrize("each", [True, False], ids=["a sync after each record", "one sync"])
@pytest.mark.parametrize("case", RECHARGES, ids=lambda c: c["name"])
def test_the_recharge_of_the_winning_night(tmp_path, crypto, case, each):
    """In each order of arrival. The first record of a kind is the object of the day, the others are parts."""
    versions = [(kind, r[kind], r["fetched_at"]) for r in case["reads"] for kind in ("ble_sleep", "ble_nightly_recharge") if r[kind]]
    for i, order in enumerate(itertools.permutations(versions)):
        bucket, laptop = DirRemote(tmp_path / f"b{i}"), tmp_path / f"l{i}"
        for n, (kind, data, at) in enumerate(order):
            if any(k == kind for k, _, _ in order[:n]):
                part(bucket, crypto, kind, "2026-11-10", data, at, tag=f"{n:012}")
            else:
                bucket.put(f"raw/{kind}/2026-11-10.json{SUFFIX}", crypto.seal(envelope(kind, "2026-11-10", data, at)))
            if each:
                sync(laptop, bucket, crypto)
        sync(laptop, bucket, crypto)
        etags = bucket.list()
        assert json.loads((laptop / RECHARGE).read_bytes())["data"] == case["expect"], order
        assert json.loads(crypto.open(bucket.get(RECHARGE + SUFFIX)))["data"] == case["expect"]
        for kind, data, _ in versions:
            assert kind != "ble_nightly_recharge" or data in recharges_in(bucket, crypto)  # no version is lost
        quiet = sync(laptop, bucket, crypto)
        assert not (quiet.uploaded or quiet.downloaded or quiet.merged or quiet.conflicts or quiet.failed)
        assert bucket.list() == etags
        sync(tmp_path / f"r{i}", bucket, crypto)  # a restore gives the same, and changes nothing
        assert json.loads((tmp_path / f"r{i}" / RECHARGE).read_bytes())["data"] == case["expect"]
        assert bucket.list() == etags


def test_a_wrong_part_does_not_stop_the_selection(tmp_path, crypto):
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    for read, put in zip(RECHARGES[0]["reads"], ("object", "part")):
        for kind in ("ble_sleep", "ble_nightly_recharge"):
            if put == "object":
                bucket.put(f"raw/{kind}/2026-11-10.json{SUFFIX}", crypto.seal(envelope(kind, "2026-11-10", read[kind], read["fetched_at"])))
            else:
                part(bucket, crypto, kind, "2026-11-10", read[kind], read["fetched_at"])
    bucket.put(f"{PARTS}ble_nightly_recharge.x.json{SUFFIX}", crypto.seal(envelope("sleep", "2026-11-10", [1])))
    result = sync(laptop, bucket, crypto)
    assert list(result.failed) == [f"{PARTS}ble_nightly_recharge.x.json"]
    assert json.loads((laptop / RECHARGE).read_bytes())["data"] == RECHARGES[0]["expect"]


def test_a_replaced_recharge_object_stays_as_a_part(tmp_path, crypto):
    """An older app replaces the object itself. The laptop has the only copy of the version before it."""
    bucket, laptop = DirRemote(tmp_path / "bucket"), tmp_path / "laptop"
    long, short = RECHARGES[0]["reads"]
    for read in (long, short):
        for kind in ("ble_nightly_recharge", "ble_sleep"):
            bucket.put(f"raw/{kind}/2026-11-10.json{SUFFIX}", crypto.seal(envelope(kind, "2026-11-10", read[kind], read["fetched_at"])))
        sync(laptop, bucket, crypto)
    assert json.loads(crypto.open(bucket.get(RECHARGE + SUFFIX)))["data"] == long["ble_nightly_recharge"]
    assert short["ble_nightly_recharge"] in recharges_in(bucket, crypto)
    etags = bucket.list()
    assert not sync(laptop, bucket, crypto).uploaded and bucket.list() == etags


def test_the_recharge_is_not_replaced_when_its_copy_cannot_be_stored(tmp_path, crypto):
    bucket, laptop = locked_bucket(tmp_path / "bucket"), tmp_path / "laptop"
    disk = DirRemote(tmp_path / "bucket")
    long, short = RECHARGES[0]["reads"]
    base = envelope("ble_nightly_recharge", "2026-11-10", short["ble_nightly_recharge"], short["fetched_at"])
    disk.put(RECHARGE + SUFFIX, crypto.seal(base))
    disk.put(f"raw/ble_sleep/2026-11-10.json{SUFFIX}", crypto.seal(envelope("ble_sleep", "2026-11-10", long["ble_sleep"], long["fetched_at"])))
    part(disk, crypto, "ble_nightly_recharge", "2026-11-10", long["ble_nightly_recharge"], long["fetched_at"], tag="f" * 12)
    put = bucket.put

    def refuse_parts(name, *a, **k):
        bucket.client.denied = (PARTS,)
        try:
            return put(name, *a, **k)
        finally:
            bucket.client.denied = ()

    bucket.put = refuse_parts
    for _ in range(2):  # the second time, the copy is on the laptop but not in the bucket
        assert sync(laptop, bucket, crypto).refused
        assert (laptop / RECHARGE).read_bytes() == base == crypto.open(disk.get(RECHARGE + SUFFIX))
    bucket.put = put
    sync(laptop, bucket, crypto)
    assert json.loads(crypto.open(disk.get(RECHARGE + SUFFIX)))["data"] == long["ble_nightly_recharge"]
    assert short["ble_nightly_recharge"] in recharges_in(disk, crypto)


# --- the raw 24/7 file of the band (ble_auto_raw) -------------------------------------------------


def raw_file(content: bytes, day="2026-11-10", fetched="2026-11-15T09:00:00Z"):
    sha = hashlib.sha256(content).hexdigest()
    key = f"{day}_{sha}"
    return f"raw/ble_auto_raw/{key}.json", envelope("ble_auto_raw", key, {
        "date": day, "sha256": sha, "file": base64.b64encode(content).decode()}, fetched)


def test_a_raw_file_is_stored_as_it_is_and_the_build_ignores_it(tmp_path, crypto):
    laptop, bucket = tmp_path / "laptop", DirRemote(tmp_path / "bucket")
    one, two = raw_file(b"first"), raw_file(b"second", fetched="2026-11-16T09:00:00Z")
    wrong_date = raw_file(b"third", day="2019-01-01")
    for name, blob in (one, two, wrong_date):
        bucket.put(name + SUFFIX, crypto.seal(blob))
    assert not sync(laptop, bucket, crypto).rejected
    for name, blob in (one, two, wrong_date):
        assert (laptop / name).read_bytes() == blob
    assert sync(laptop, bucket, crypto).uploaded == []
    RawStore(laptop / "raw").put("ble_hr247", "2026-11-10", [{"date": "2026-11-10", "samples": [
        {"startTime": "08:00:00.000", "hrSamples": [60], "triggerType": "TRIGGER_TYPE_TIMED"}]}], source="t")
    build_database(RawStore(laptop / "raw"), laptop / "t.duckdb")


def test_the_same_raw_file_from_a_second_upload_changes_nothing(tmp_path, crypto):
    """The phone lost its index: the object is there, thus the same file comes as a part."""
    laptop, bucket = tmp_path / "laptop", DirRemote(tmp_path / "bucket")
    name, blob = raw_file(b"first")
    bucket.put(name + SUFFIX, crypto.seal(blob))
    sync(laptop, bucket, crypto)
    later = json.loads(raw_file(b"first", fetched="2026-11-20T09:00:00Z")[1])
    part(bucket, crypto, "ble_auto_raw", later["key"], later["data"], later["fetched_at"])
    result = sync(laptop, bucket, crypto)
    assert (laptop / name).read_bytes() == blob
    assert (result.uploaded, result.failed, result.rejected) == ([], {}, [])


@pytest.mark.parametrize("damaged_side", ["laptop", "bucket"])
def test_a_raw_file_that_does_not_match_its_name_never_wins(tmp_path, crypto, damaged_side):
    laptop, bucket = tmp_path / "laptop", DirRemote(tmp_path / "bucket")
    name, good = raw_file(b"first")
    record = json.loads(good)
    bad = json.dumps({**record, "fetched_at": "2099-01-01T00:00:00Z", "data": {**record["data"], "file": "AAAA"}}).encode()
    bucket.put(name + SUFFIX, crypto.seal(good))
    sync(laptop, bucket, crypto)
    if damaged_side == "laptop":
        (laptop / name).write_bytes(bad)
    else:
        bucket.put(name + SUFFIX, crypto.seal(bad))
    sync(laptop, bucket, crypto)
    assert (laptop / name).read_bytes() == good
    assert crypto.open(bucket.get(name + SUFFIX)) == good
