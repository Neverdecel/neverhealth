"""Encrypted mirror of the data directory in the user's own object storage (Cloudflare R2).

Files leave this machine only as libsodium sealed boxes for the user's own public key, so the
bucket, Cloudflare and the phone app that uploads to it only ever hold ciphertext. Reading needs
the secret key (.secrets/storage.key). Back it up outside this machine: without it the bucket
cannot be read by anyone, including you.

Mirrored: raw/<kind>/<file> (except raw/_responses) and notes.txt, as objects "<path>.nh".
An object is MAGIC + sealed_box(gzip(file bytes)); the phone app writes the same format.

sync() is two-way and never deletes. When both sides changed a file since the last sync, raw
JSON records keep the version fetched last and notes.txt is merged line by line. Band records keep the
samples of both versions (records.py).

The phone writes to the same bucket at any time. Thus each write of the laptop is conditional: it replaces
only the object version that it read (If-Match), and it creates only an object that does not exist
(If-None-Match). When the phone wrote in between, the write stops (Conflict) and the next sync merges the
new version. Without this, the laptop could overwrite a phone upload that it never saw.

When the phone finds an object that it did not write itself (a new phone, an erased app), it never replaces it. It
uploads its version as raw/_phone_parts/<kind>.<key>.<hash>.json (Outbox.kt). The sync mirrors such a part like each
other file, and merges it into raw/<kind>/<key>.json with the rules of records.py.

A damaged object stops only its own file: the other files sync, and the result names it. A damaged file on this
machine never goes to the bucket (damage). The good version from the bucket comes back, and the damaged file moves
to <data_dir>/damaged/.

An object name from the bucket becomes a path on this machine. The phone token can write any name, thus the sync
accepts only the names that it makes itself (valid_name). Any other name ("..", an absolute path) is skipped.

A file whose size and modification time did not change since the last sync, and whose object did not change, is
not read again: the store grows by approximately 17 MB of beat-to-beat data each day.
"""

from __future__ import annotations

import base64
import gzip
import zlib
import hashlib
import json
import os
import re
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol

from nacl.exceptions import CryptoError
from nacl.public import PrivateKey, PublicKey, SealedBox

from . import records
from .store import _atomic_write

MAGIC = b"NH1\n"
SUFFIX = ".nh"
STATE_FILE = ".remote-state.json"
NOTES = "notes.txt"
PARTS = "raw/_phone_parts/"
RECHARGE = "raw/ble_nightly_recharge/"


class RemoteError(Exception):
    pass


class Conflict(Exception):
    """A conditional write stopped: the object in the bucket changed after this machine read it."""


class Locked(Exception):
    """A lock rule of the bucket refused the write: the object can never change (docs/phone-app.md, "Bucket locks")."""


class Refused(RemoteError):
    """The storage refused a request (for example 403 AccessDenied)."""


# When the storage refuses the first requests and accepts none, the cause is not the file: the sync stops.
MAX_REFUSED = 5

# Errors of one object (damaged, wrong key, not JSON). Other errors (network) stop the sync.
BAD_OBJECT = (RemoteError, CryptoError, ValueError, EOFError, gzip.BadGzipFile, zlib.error, KeyError, TypeError)


# --- keys and encryption ---------------------------------------------------------------------


def keygen(path: Path) -> str:
    """Create a new key pair at `path` (secret key, mode 600). Returns the public key (base64)."""
    if path.exists():
        raise RemoteError(f"{path} bestaat al; een nieuwe sleutel maakt bestaande data onleesbaar.")
    secret = PrivateKey.generate()
    path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as fh:
        fh.write(base64.b64encode(bytes(secret)).decode() + "\n")
    return base64.b64encode(bytes(secret.public_key)).decode()


class Crypto:
    def __init__(self, public: PublicKey, secret: PrivateKey | None = None) -> None:
        self.public = public
        self.secret = secret

    @classmethod
    def from_key_file(cls, path: Path) -> Crypto:
        if not path.exists():
            raise RemoteError(f"Geen sleutel in {path}. Maak er een met `uv run neverhealth keygen`.")
        secret = PrivateKey(base64.b64decode(path.read_text().strip()))
        return cls(secret.public_key, secret)

    @classmethod
    def for_upload_only(cls, public_b64: str) -> Crypto:
        """What the phone has: it can encrypt, not decrypt."""
        return cls(PublicKey(base64.b64decode(public_b64)))

    @property
    def public_b64(self) -> str:
        return base64.b64encode(bytes(self.public)).decode()

    def seal(self, plain: bytes) -> bytes:
        return MAGIC + SealedBox(self.public).encrypt(gzip.compress(plain, mtime=0))

    def open(self, blob: bytes) -> bytes:
        if self.secret is None:
            raise RemoteError("Geen geheime sleutel: deze kant kan alleen versleutelen.")
        if not blob.startswith(MAGIC):
            raise RemoteError("Onbekend objectformaat (verkeerde MAGIC).")
        return gzip.decompress(SealedBox(self.secret).decrypt(blob[len(MAGIC):]))


# --- storage backends ------------------------------------------------------------------------


class Remote(Protocol):
    def list(self) -> dict[str, str]:
        """Object name -> etag."""
        ...

    def get(self, name: str) -> bytes: ...

    def put(self, name: str, data: bytes, *, if_match: str | None = None, if_none_match: bool = False) -> str:
        """Store an object, return its etag. [if_match]: only over the object with this etag. [if_none_match]:
        only when the object does not exist. Raises Conflict when the condition fails, Locked when a lock rule of
        the bucket protects the object."""
        ...


class DirRemote:
    """A directory as bucket: for tests, a NAS or a USB disk."""

    def __init__(self, root: Path) -> None:
        self.root = root

    def list(self) -> dict[str, str]:
        if not self.root.is_dir():
            return {}
        return {p.relative_to(self.root).as_posix(): hashlib.md5(p.read_bytes()).hexdigest()
                for p in self.root.rglob("*") if p.is_file() and not p.name.endswith(".tmp")}

    def get(self, name: str) -> bytes:
        return (self.root / name).read_bytes()

    def put(self, name: str, data: bytes, *, if_match: str | None = None, if_none_match: bool = False) -> str:
        path = self.root / name
        if if_none_match and path.exists():
            raise Conflict(name)
        if if_match is not None and (not path.exists() or hashlib.md5(path.read_bytes()).hexdigest() != if_match):
            raise Conflict(name)
        _atomic_write(path, data)
        return hashlib.md5(data).hexdigest()


def _refused(exc: Any) -> Refused:
    """The status and the code of a botocore ClientError."""
    status = exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
    return Refused(f"{status} {exc.response.get('Error', {}).get('Code')}")


class S3Remote:
    """Any S3-compatible bucket; for R2 the endpoint is https://<account-id>.r2.cloudflarestorage.com."""

    def __init__(self, endpoint: str, bucket: str, access_key_id: str, secret_access_key: str) -> None:
        import boto3
        from botocore.config import Config

        self.bucket = bucket
        self.client = boto3.client(
            "s3", endpoint_url=endpoint, region_name="auto",
            aws_access_key_id=access_key_id, aws_secret_access_key=secret_access_key,
            # R2 rejects some of the newer default integrity headers; only send them when required.
            config=Config(request_checksum_calculation="when_required", response_checksum_validation="when_required",
                          retries={"max_attempts": 5, "mode": "standard"}),
        )

    def list(self) -> dict[str, str]:
        from botocore.exceptions import ClientError

        out: dict[str, str] = {}
        try:
            for page in self.client.get_paginator("list_objects_v2").paginate(Bucket=self.bucket):
                for obj in page.get("Contents", []):
                    out[obj["Key"]] = obj["ETag"].strip('"')
        except ClientError as exc:
            raise _refused(exc) from exc
        return out

    def get(self, name: str) -> bytes:
        from botocore.exceptions import ClientError

        try:
            return self.client.get_object(Bucket=self.bucket, Key=name)["Body"].read()
        except ClientError as exc:
            raise _refused(exc) from exc

    def put(self, name: str, data: bytes, *, if_match: str | None = None, if_none_match: bool = False) -> str:
        from botocore.exceptions import ClientError

        conditions: dict[str, str] = {}
        if if_match is not None:
            conditions["IfMatch"] = f'"{if_match}"'
        if if_none_match:
            conditions["IfNoneMatch"] = "*"
        try:
            resp = self.client.put_object(Bucket=self.bucket, Key=name, Body=data,
                                          ContentType="application/octet-stream", **conditions)
        except ClientError as exc:
            # R2 gives this code also when the condition fails. Thus a locked object never looks like a conflict.
            if exc.response.get("Error", {}).get("Code") == "ObjectLockedByBucketPolicy":
                raise Locked(name) from exc
            # 412: the condition failed. 409: a different conditional write of the same key ran at that time.
            if exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode") in (409, 412):
                raise Conflict(name) from exc
            raise _refused(exc) from exc
        return resp["ETag"].strip('"')


# --- two-way sync ----------------------------------------------------------------------------


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


# raw/<kind>/<file> as RawStore and the phone app make them (store.safe_key), and notes.txt.
_NAME = re.compile(r"raw/[a-z0-9_]+/[A-Za-z0-9._-]+|notes\.txt")


def valid_name(name: str) -> bool:
    """A name that the sync may write on this machine: inside the data directory, never "..", never absolute."""
    return _NAME.fullmatch(name) is not None and name.rsplit("/", 1)[-1] not in (".", "..")


def _part_target(plain: bytes) -> str:
    """The record that a part belongs to. The phone token can write any object, thus check the names in it."""
    record = json.loads(plain)
    name = f"raw/{record['kind']}/{record['key']}.json"
    if not (valid_name(name) and _from_phone(name)):
        raise RemoteError(f"onbekend record in een los deel: {name!r}")
    return name


def _from_phone(name: str) -> bool:
    """A health record that the phone makes."""
    return records.is_band(name) or name.startswith("raw/phone_training/")


def _stat(path: Path) -> dict[str, int]:
    st = path.stat()
    return {"size": st.st_size, "mtime_ns": st.st_mtime_ns}


def local_files(data_dir: Path) -> dict[str, Path]:
    """Mirrored files by name (path relative to the data directory)."""
    out: dict[str, Path] = {}
    raw = data_dir / "raw"
    if raw.is_dir():
        for path in raw.rglob("*"):
            rel = path.relative_to(data_dir)
            if path.is_file() and not path.name.endswith(".tmp") and rel.parts[1] != "_responses":
                out[rel.as_posix()] = path
    if (data_dir / NOTES).is_file():
        out[NOTES] = data_dir / NOTES
    return out


def damage(name: str, data: bytes) -> str | None:
    """Why [data] is not a complete file, or None. Such a file never replaces a good one."""
    if not data.strip(b"\0 \t\r\n"):
        return "leeg"
    if name.endswith(".json"):
        try:
            record = json.loads(data)
        except ValueError:
            return "geen geldige JSON"
        if not isinstance(record, dict) or "data" not in record:
            return "geen record"
    return None


def _cut_off(name: str, local: bytes, remote: bytes) -> str | None:
    """Why the changed file [local] cannot be a real change of [remote], or None."""
    if name == NOTES:  # each note ends with a new line
        return "afgebroken" if remote.startswith(local) and local != remote and not local.endswith(b"\n") else None
    return None if name.endswith(".json") or local == remote else "een binair bestand verandert nooit"


def merge(name: str, local: bytes, remote: bytes) -> bytes:
    """Resolve a file both sides changed."""
    if name == NOTES:
        remote_lines = remote.decode().splitlines()
        seen = set(remote_lines)
        extra = [line for line in local.decode().splitlines() if line not in seen]
        return ("\n".join(remote_lines + extra) + "\n").encode()
    if _from_phone(name):
        return records.combine_bytes(name, local, remote)  # keep the samples of both reads
    if name.endswith(".json"):
        mine, theirs = json.loads(local), json.loads(remote)
        newest = max(mine, theirs, key=lambda env: env.get("fetched_at") or "")
        firsts = [env.get("first_fetched_at") for env in (mine, theirs) if env.get("first_fetched_at")]
        if firsts and newest.get("first_fetched_at") != min(firsts):
            newest = {**newest, "first_fetched_at": min(firsts)}
        if newest == theirs:
            return remote
        return local if newest is mine else json.dumps(newest, ensure_ascii=False, indent=1).encode()
    return remote  # binary files (FIT) are immutable: either copy is fine


@dataclass
class SyncResult:
    uploaded: list[str] = field(default_factory=list)
    downloaded: list[str] = field(default_factory=list)
    merged: list[str] = field(default_factory=list)
    unchanged: int = 0
    # Changed in the bucket during this sync: the next sync merges them.
    conflicts: list[str] = field(default_factory=list)
    # A lock rule of the bucket refused the write: the changed version stays only on this machine.
    locked: list[str] = field(default_factory=list)
    # The storage refused the request for this file: name -> status and code. The next sync tries again.
    refused: dict[str, str] = field(default_factory=dict)
    # Damaged files on this machine: name -> what is wrong and what the sync did. They were not uploaded.
    damaged: dict[str, str] = field(default_factory=dict)
    # Damaged objects: name -> error. They stay as they are on both sides.
    failed: dict[str, str] = field(default_factory=dict)
    # Names that the sync does not make (valid_name): skipped on both sides.
    rejected: list[str] = field(default_factory=list)

    def summary(self) -> str:
        text = (f"{len(self.uploaded)} geüpload, {len(self.downloaded)} gedownload, "
                f"{len(self.merged)} samengevoegd, {self.unchanged} ongewijzigd")
        if self.conflicts:
            text += f", {len(self.conflicts)} tegelijk gewijzigd (volgende sync)"
        if self.locked:
            text += f", {len(self.locked)} vergrendeld in de opslag (niet gewijzigd)"
        if self.refused:
            text += f", {len(self.refused)} geweigerd door de opslag (volgende sync)"
        if self.damaged:
            text += f", {len(self.damaged)} beschadigd op deze laptop (niet geüpload)"
        if self.failed:
            text += f", {len(self.failed)} onleesbaar"
        if self.rejected:
            text += f", {len(self.rejected)} met een ongeldige naam overgeslagen"
        return text


def sync(data_dir: Path, remote: Remote, crypto: Crypto,
         progress: Callable[[str], None] | None = None) -> SyncResult:
    state_path = data_dir / STATE_FILE
    # Per name: the etag of the object and the sha256 of the file at the last sync, and the size and modification
    # time of the file after it.
    state: dict[str, dict[str, Any]] = json.loads(state_path.read_text()) if state_path.exists() else {}
    result = SyncResult()
    reached = False  # the storage accepted a request for a file, or gave a normal answer to it

    def ask[T](request: Callable[[], T]) -> T:
        nonlocal reached
        try:
            answer = request()
        except Refused:
            raise
        except (Conflict, Locked):
            reached = True
            raise
        reached = True
        return answer

    def no_access(what: str, exc: Refused) -> RemoteError:
        return RemoteError(f"De opslag weigert {what} ({exc}). Sync gestopt. Controleer het token en de naam van de "
                           "bucket in .env.")

    try:
        listed = remote.list()
    except Refused as exc:
        raise no_access("de lijst van bestanden", exc) from exc
    objects = {name[: -len(SUFFIX)]: etag for name, etag in listed.items() if name.endswith(SUFFIX)}
    local = local_files(data_dir)

    def upload(name: str, plain: bytes, *, etag: str | None = None) -> None:
        """Write [plain] over the object version [etag], or create the object when [etag] is None. The local file
        holds [plain]."""
        try:
            new_etag = ask(lambda: remote.put(name + SUFFIX, crypto.seal(plain), if_match=etag, if_none_match=etag is None))
        except Conflict:
            result.conflicts.append(name)  # the state stays: the next sync reads the new version and merges
            return
        except Locked:
            result.locked.append(name)
            return
        state[name] = {"etag": new_etag, "sha256": _sha(plain), **_stat(data_dir / name)}
        result.uploaded.append(name)

    def fetch(name: str) -> bytes:
        plain = crypto.open(ask(lambda: remote.get(name + SUFFIX)))
        if why := damage(name, plain):
            raise RemoteError(f"object beschadigd: {why}")
        return plain

    def set_aside(name: str, bad: bytes) -> None:
        """Keep a damaged file outside the store before a good version replaces it: never delete data."""
        _atomic_write(data_dir / "damaged" / f"{name}.{_sha(bad)[:12]}", bad)

    def restore(name: str, why: str, bad: bytes, good: bytes, etag: str) -> None:
        path = data_dir / name
        set_aside(name, bad)
        _atomic_write(path, good)
        state[name] = {"etag": etag, "sha256": _sha(good), **_stat(path)}
        result.damaged[name] = f"{why}; de goede versie uit de opslag is teruggezet, het beschadigde bestand staat in damaged/"

    def save_state() -> None:
        _atomic_write(state_path, json.dumps(state, indent=0, sort_keys=True).encode())

    def store(name: str, mine: bytes | None, theirs: bytes, new: bytes, etag: str) -> None:
        """[new] holds the data of both sides: write it where it is not there yet."""
        path = data_dir / name
        if name.startswith(RECHARGE):  # the one exception: [new] is one of the two
            for side in (mine, theirs):
                if side is not None and json.loads(side)["data"] != json.loads(new)["data"]:
                    keep_recharge(name, side)
        if new != mine:
            _atomic_write(path, new)
            (result.merged if new != theirs else result.downloaded).append(name)  # merged: parts of both
        if new != theirs:
            upload(name, new, etag=etag)
        else:
            state[name] = {"etag": etag, "sha256": _sha(new), **_stat(path)}

    def recharge_parts(name: str) -> dict[str, dict[str, Any]]:
        """The other versions of the recharge [name]: part name -> envelope."""
        blobs = {PARTS + p.name: p.read_bytes() for p in (data_dir / PARTS).glob("ble_nightly_recharge.*.json")}
        parts = {n: json.loads(b) for n, b in blobs.items() if not damage(n, b)}
        return {n: p for n, p in parts.items() if f"raw/{p.get('kind')}/{p.get('key')}.json" == name}

    def keep_recharge(name: str, version: bytes) -> None:
        """Store [version] as a part, here and in the bucket, before a different version replaces it. An error of the
        bucket goes up, and stops the replacement."""
        data = json.loads(version)["data"]
        if any(n in state and part["data"] == data for n, part in recharge_parts(name).items()):
            return
        part = f"{PARTS}{name[len('raw/'):-len('.json')].replace('/', '.')}.{_sha(version)[:12]}.json"
        _atomic_write(data_dir / part, version)
        recharges.add(name)
        upload(part, version)
        if part not in state:
            raise Refused("een andere versie is nog niet veilig bewaard")

    def settle_recharge(name: str) -> None:
        """Select the recharge of the night that won, from the record and its parts. The last step of the sync, thus
        the order in which the night and the recharges came has no effect."""
        path, night = data_dir / name, data_dir / name.replace(RECHARGE, "raw/ble_sleep/")
        base = path.read_bytes() if path.exists() else None
        # The record has a problem in this sync, or its object is not here: the next sync does it.
        if (base is not None and damage(name, base)) or (name in objects and name not in state) or any(
                name in names for names in (result.conflicts, result.locked, result.refused, result.failed)):
            return
        versions = ([json.loads(base)] if base is not None else []) + list(recharge_parts(name).values())
        nights = json.loads(night.read_bytes())["data"] if night.exists() and not damage(name, night.read_bytes()) else None
        best = records.select_recharge(nights, versions)
        if base is not None:
            if best["data"] == versions[0]["data"]:
                return
            keep_recharge(name, base)
        new = json.dumps(best, ensure_ascii=False, indent=1).encode()
        _atomic_write(path, new)
        upload(name, new, etag=state.get(name, {}).get("etag"))

    def one(name: str) -> None:
        seen = state.get(name, {})
        path = data_dir / name
        etag = objects.get(name)
        if name in local and etag is not None and etag == seen.get("etag") and _stat(path) == {
                "size": seen.get("size"), "mtime_ns": seen.get("mtime_ns")}:
            result.unchanged += 1  # the same object, and the file was not touched: no read, no hash
            return
        mine = local[name].read_bytes() if name in local else None
        if mine is not None and (why := damage(name, mine)):
            result.damaged[name] = f"{why}; er is geen goede versie in de opslag"
            if etag is not None:
                restore(name, why, mine, fetch(name), etag)
            return
        if etag is None:  # only here
            upload(name, mine)
        elif etag != seen.get("etag") or mine is None:  # new or changed remotely (or missing here)
            theirs = fetch(name)
            changed_here = mine is not None and _sha(mine) != seen.get("sha256")
            # A record of the phone is merged also when only the bucket changed: a later read of the band can hold
            # less (after a reset), and must not delete what an earlier read gave.
            combine = mine is not None and mine != theirs and (changed_here or _from_phone(name))
            store(name, mine, theirs, merge(name, mine, theirs) if combine else theirs, etag)
        elif _sha(mine) != seen.get("sha256"):  # changed here only
            theirs = mine if name.endswith(".json") and not _from_phone(name) else fetch(name)
            if why := _cut_off(name, mine, theirs):
                restore(name, why, mine, theirs, etag)
            elif _from_phone(name):  # the changed file can hold less than the object
                store(name, mine, theirs, merge(name, mine, theirs), etag)
            else:
                upload(name, mine, etag=etag)
        else:
            state[name] = {**seen, **_stat(path)}  # touched, not changed (or a state from before the size check)
            result.unchanged += 1

    def merge_part(name: str) -> None:
        """Merge a part of the phone into the local record. The sync of that record then writes it to the bucket."""
        part = data_dir / name
        if part.exists() and name.startswith(f"{PARTS}ble_nightly_recharge."):
            recharges.add(_part_target(part.read_bytes()))  # each sync: the night can change later
            return
        if not part.exists() or name not in state or state[name].get("merged") == state[name]["sha256"]:
            return
        plain = part.read_bytes()
        target = _part_target(plain)
        path = data_dir / target
        if path.exists() and damage(target, path.read_bytes()):
            if target in objects:
                return  # the good version comes back first; the next sync merges the part
            set_aside(target, path.read_bytes())
            path.unlink()
        old = path.read_bytes() if path.exists() else None
        new = merge(target, old, plain) if old is not None else plain
        if new != old:
            _atomic_write(path, new)
            local[target] = path
        state[name]["merged"] = state[name]["sha256"]

    done = 0
    recharges: set[str] = set()  # the recharge records that have more than one version
    # The parts first: they can change or make a record of the second group.
    for step in ("parts", "records", "recharges"):
        parts = step == "parts"
        names = recharges if step == "recharges" else {n for n in set(local) | set(objects) if n.startswith(PARTS) == parts}
        for name in sorted(names):
            if not valid_name(name):
                result.rejected.append(name)
                continue
            try:
                if step == "recharges":
                    settle_recharge(name)
                    continue
                one(name)
                if parts:
                    merge_part(name)
            except Refused as exc:
                result.refused[name] = str(exc)
                if not reached and len(result.refused) >= MAX_REFUSED:
                    save_state()
                    raise no_access("elk bestand", exc) from exc
            except BAD_OBJECT as exc:
                result.failed[name] = f"{type(exc).__name__}: {exc}"
            done += 1
            if done % 50 == 0:
                save_state()  # an interrupted first upload resumes where it stopped
                if progress:
                    progress(f"  {done} bestanden bekeken")
    save_state()
    return result
