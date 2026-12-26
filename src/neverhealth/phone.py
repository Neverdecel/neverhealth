"""Build the phone app (android/) with its configuration baked in, and install it over USB or Wi-Fi when
the phone is reachable (otherwise: send the APK to yourself).

Wi-Fi uses Android's wireless debugging: `pair()` once, after that adb finds the phone on the network
itself (mDNS) whenever wireless debugging is on.

The configuration holds the phone's own R2 token (NEVERHEALTH_PHONE_S3_* in .env, so it can be revoked
on its own), the public key (never the secret key), the band's device id, and the physical data for the
band's first-time setup after a factory reset (from Polar's last complete physical_info, with the settings of
`neverhealth body`), and the values of Polar that the scores use, each with its start date.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from . import body
from .config import PROJECT_ROOT, Settings
from .remote import Crypto
from .store import RawStore
from .timeutil import duration_s

PACKAGE = "nl.neverhealth.loop"
# The mDNS services of Android's wireless debugging: the pairing dialog, and the debug port itself.
PAIRING = "_adb-tls-pairing._tcp"
CONNECT = "_adb-tls-connect._tcp"
APK = PROJECT_ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"
# Baked into the APK by build_apk(), read by Config.kt on first start; removed right after the build.
CONFIG_ASSET = PROJECT_ROOT / "android/app/src/main/assets/neverhealth-config.json"
# What the app sends for debugging (Diagnostics.kt): one state snapshot per day (last one wins) and day logs.
STATE_KIND = "_phone_state"
LOG_KINDS = {"app": "_phone_log", "sdk": "_phone_sdklog"}
# Polar's training background levels, as the SDK's first-time setup expects them.
TRAINING_BACKGROUND = {"OCCASIONAL": 10, "REGULAR": 20, "FREQUENT": 30, "HEAVY": 40, "SEMI_PRO": 50, "PRO": 60}


class PhoneSetupError(Exception):
    pass


def device_id(store: RawStore) -> str | None:
    """The band's id as Polar reported it with the last night or workout."""
    for kind in ("sleep", "exercises"):
        for _, data in reversed(list(store.iter_data(kind))):
            if data and data.get("device_id"):
                return str(data["device_id"])
    return None


def ftu_from_physical_info(info: dict[str, Any]) -> dict[str, Any]:
    sleep_goal = duration_s(info.get("sleep_goal")) or 8 * 3600
    return {
        "sex": "FEMALE" if info.get("gender") == "FEMALE" else "MALE",
        "birthDate": info["birthday"],
        "heightCm": float(info["height"]),
        "weightKg": float(info["weight"]),
        "maxHr": int(info["maximum_heart_rate"]),
        "restingHr": int(info["resting_heart_rate"]),
        "vo2Max": int(info["vo2_max"]),
        "trainingBackground": TRAINING_BACKGROUND.get(info.get("training_background") or "", 10),
        "typicalDay": info.get("typical_day") or "MOSTLY_SITTING",
        "sleepGoalMinutes": min(660, max(300, round(sleep_goal / 60))),
    }


def _setup_data(store: RawStore) -> dict[str, Any] | None:
    """The data for the setup of the band: from the newest snapshot that has each necessary value. None: no such
    snapshot. Then the app cannot set up a band after a factory reset."""
    for _, info in reversed(list(store.iter_data("physical_info"))):
        try:
            return ftu_from_physical_info(info)
        except (AttributeError, KeyError, TypeError, ValueError):
            continue
    return None


def build_config(settings: Settings, device: str | None = None) -> dict[str, Any]:
    key_id = os.environ.get("NEVERHEALTH_PHONE_S3_ACCESS_KEY_ID")
    secret = os.environ.get("NEVERHEALTH_PHONE_S3_SECRET_ACCESS_KEY")
    missing = [name for name, value in [
        ("NEVERHEALTH_S3_ENDPOINT", settings.s3_endpoint), ("NEVERHEALTH_S3_BUCKET", settings.s3_bucket),
        ("NEVERHEALTH_PHONE_S3_ACCESS_KEY_ID", key_id), ("NEVERHEALTH_PHONE_S3_SECRET_ACCESS_KEY", secret),
    ] if not value]
    if missing:
        raise PhoneSetupError(f"Ontbreekt in .env: {', '.join(missing)}")
    store = RawStore(settings.raw_dir)
    device = device or device_id(store)
    if not device:
        raise PhoneSetupError("Geen device-id van de Loop gevonden; geef hem mee met --device-id.")
    ftu = _setup_data(store)
    polar = body.bases(body.polar(store))
    given = any(info for _, info in store.iter_data("physical_info"))
    if given and ftu is None and all(b["restingHr"] is None and b["vo2Max"] is None for b in polar):
        raise PhoneSetupError("De lichaamsgegevens van Polar (physical_info) hebben geen waarde die de app kan gebruiken. "
                              "Vul ze aan in Polar Flow en draai daarna: uv run neverhealth sync --polar")
    changes = body.load(store)
    return {
        "endpoint": settings.s3_endpoint,
        "bucket": settings.s3_bucket,
        "accessKeyId": key_id,
        "secretAccessKey": secret,
        "publicKey": Crypto.from_key_file(settings.storage_key_path).public_b64,
        "deviceId": device,
        "ftu": ftu,
        # The values of Polar for the scores, each with its start date.
        "polar": polar,
        # The settings of `neverhealth body` and of the app, each with its start date. They come after [ftu] and [polar].
        # An app from before the write times reads "body". The present app reads "changes".
        "body": [{k: v for k, v in s.items() if k != "written"} for s in body.in_order(changes)],
        "changes": changes,
    }


def adb() -> str | None:
    found = shutil.which("adb") or str(Path.home() / "Android/Sdk/platform-tools/adb")
    return found if Path(found).exists() else None


def _java_home() -> str:
    if os.environ.get("JAVA_HOME"):
        return os.environ["JAVA_HOME"]
    try:
        return subprocess.run(["mise", "where", "java@temurin-17"], capture_output=True, text=True,
                              check=True).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        raise PhoneSetupError("Geen JDK 17 gevonden: zet JAVA_HOME of installeer java@temurin-17 met mise.") from None


def build_apk(config: dict[str, Any]) -> Path:
    """Build the app with its configuration baked in. The APK then holds the phone token: treat it as a
    secret (send it only to yourself; revoke the phone token in Cloudflare if it ends up elsewhere)."""
    CONFIG_ASSET.parent.mkdir(parents=True, exist_ok=True)
    CONFIG_ASSET.write_text(json.dumps(config))
    try:
        subprocess.run(["./gradlew", "--no-daemon", "-q", ":app:assembleDebug"], cwd=PROJECT_ROOT / "android",
                       env={**os.environ, "JAVA_HOME": _java_home()}, check=True)
    except subprocess.CalledProcessError:
        raise PhoneSetupError("Bouwen van de app mislukt (zie de Gradle-uitvoer hierboven).") from None
    finally:
        CONFIG_ASSET.unlink(missing_ok=True)  # the token stays in .env and the APK, not in the source tree
        if CONFIG_ASSET.parent.exists() and not any(CONFIG_ASSET.parent.iterdir()):
            CONFIG_ASSET.parent.rmdir()
    return APK


def mdns_services(text: str) -> dict[str, list[str]]:
    """Parse `adb mdns services` into {service type: [host:port, ...]}."""
    found: dict[str, list[str]] = {}
    for line in text.splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[1].rstrip(".").startswith("_adb"):
            found.setdefault(parts[1].rstrip("."), []).append(parts[-1])
    return found


def ready_devices(text: str) -> list[str]:
    """Serials from `adb devices` that are ready (not offline, not unauthorized)."""
    return [line.split("\t")[0] for line in text.splitlines()[1:] if line.strip().endswith("\tdevice")]


def _run(*args: str, timeout: float = 30) -> subprocess.CompletedProcess[str]:
    return subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)


def find_phone(tool: str, address: str | None = None, wait_s: float = 8) -> str | None:
    """The serial of a phone over USB, or over Wi-Fi after `pair()`. adb connects to a paired phone on the
    network by itself when it sees it; this gives it [wait_s] seconds and also connects explicitly."""
    if address:
        _run(tool, "connect", address, timeout=15)
    deadline = time.monotonic() + wait_s
    while True:
        devices = ready_devices(_run(tool, "devices").stdout)
        if devices:
            return devices[0]
        if time.monotonic() >= deadline:
            return None
        for found in mdns_services(_run(tool, "mdns", "services").stdout).get(CONNECT, []):
            _run(tool, "connect", found, timeout=15)
        time.sleep(1)


def pair(code: str, address: str | None = None, wait_s: float = 30) -> str:
    """Pair this laptop with the phone, once. The phone shows the code (and the address) under
    Developer options → Wireless debugging → Pair device with pairing code. Returns the address used."""
    tool = adb()
    if tool is None:
        raise PhoneSetupError("adb niet gevonden: installeer de Android SDK platform-tools.")
    deadline = time.monotonic() + wait_s
    while address is None:
        address = next(iter(mdns_services(_run(tool, "mdns", "services").stdout).get(PAIRING, [])), None)
        if address is None:
            if time.monotonic() >= deadline:
                raise PhoneSetupError(
                    "Geen telefoon gevonden die wil koppelen. Open op de telefoon: Instellingen → Systeem → "
                    "Ontwikkelaarsopties → Draadloze foutopsporing → Apparaat koppelen met koppelingscode. "
                    "Laptop en telefoon moeten op hetzelfde wifi zitten. Lukt het dan nog niet, geef het adres "
                    "uit dat scherm mee: neverhealth phone-pair <code> <ip:poort>")
            time.sleep(1)
    result = _run(tool, "pair", address, code)
    if result.returncode != 0 or "Successfully paired" not in result.stdout:
        raise PhoneSetupError(f"Koppelen mislukt: {(result.stdout + result.stderr).strip() or 'geen antwoord'}")
    return address


def install(apk: Path, address: str | None = None) -> str | None:
    """Install on the phone over USB or Wi-Fi and start the app. Returns how ("USB" or "wifi"), or None when
    no phone is reachable."""
    tool = adb()
    if tool is None:
        return None
    serial = find_phone(tool, address)
    if serial is None:
        return None
    subprocess.run([tool, "-s", serial, "install", "-r", str(apk)], check=True)
    subprocess.run([tool, "-s", serial, "shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity"],
                   check=True, capture_output=True)
    return "wifi" if ":" in serial or CONNECT in serial else "USB"


def latest_state(store: RawStore) -> dict[str, Any] | None:
    """The phone's most recent state snapshot, or None before the app sent one."""
    keys = store.keys(STATE_KIND)
    record = store.read(STATE_KIND, keys[-1]) if keys else None
    return record["data"] if record else None


# The phone reads the band every 2 hours when it is near: a longer gap needs attention.
STALE_HOURS = 6


def _parse_utc(iso: str | None) -> datetime | None:
    if not iso:
        return None
    try:
        value = datetime.fromisoformat(iso.replace("Z", "+00:00"))
    except ValueError:
        return None
    return value if value.tzinfo else value.replace(tzinfo=timezone.utc)


def freshness(store: RawStore, now: datetime | None = None) -> tuple[str, bool] | None:
    """(One line about the phone data on this machine, True when it is too old). None before the first state.

    Based on the newest state snapshot that the app sent. When the app stops sending, the snapshot gets old,
    and that also shows."""
    state = latest_state(store)
    if not state:
        return None
    now = now or datetime.now(timezone.utc)
    status = state.get("status") or {}
    read = _parse_utc(status.get("last_loop_sync"))
    sent = _parse_utc(state.get("taken_at"))

    def ago(t: datetime | None) -> str:
        if t is None:
            return "nooit"
        minutes = max(0, int((now - t).total_seconds() // 60))
        when = t.astimezone().strftime("%d-%m %H:%M")
        return f"{when} ({minutes // 60} u {minutes % 60} min geleden)" if minutes >= 60 else f"{when} ({minutes} min geleden)"

    # A failed upload shows as an old message: the state goes through the same upload.
    line = f"Telefoon: Loop gelezen {ago(read)}, laatste bericht {ago(sent)}"
    stale = read is None or (now - read).total_seconds() > STALE_HOURS * 3600
    return line, stale


def log_lines(store: RawStore, stream: str = "app", day: str | None = None) -> tuple[str | None, list[str]]:
    """(day, lines) of one day log from the phone; the newest day when [day] is None."""
    kind = LOG_KINDS[stream]
    keys = store.keys(kind)
    if not keys:
        return None, []
    day = day or keys[-1]
    record = store.read(kind, day)
    return day, (record["data"]["lines"] if record else [])
