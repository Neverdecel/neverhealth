"""Stop a release when the APK is not safe to publish. The workflow release.yml runs this two times: on the
unsigned APK, and on the signed APK (docs/release.md, "What stops a release").

Usage: python3 -I scripts/check_release_apk.py APK (--unsigned | --cert-sha256 HEX) [--previous OLD_APK]

It needs aapt2 and apksigner from the Android build tools (ANDROID_HOME). Exit 1 when a rule fails. If all rules
pass, the last two lines of the output are `version_code=` and `version_name=`.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

BUILD_TOOLS = "35.0.0"
PACKAGE = "nl.neverhealth.loop"
CONFIG = "neverhealth-config.json"  # CONFIG_ASSET of phone.py
# Each asset that a release can have. A new asset stops the release until someone adds it here.
ASSETS = {"assets/licenses.txt", "assets/polar_device_capabilities.json",
          "assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
KEY_FILES = (".keystore", ".jks", ".p12", ".pfx", ".pem", ".key", ".env")
# The text of a setting or a secret. The code has the field names and the file name of the configuration, thus they
# alone are not a sign of a secret.
SECRETS = {
    "a configuration": rb'"(?:secretAccessKey|accessKeyId|deviceId|publicKey)"\s*:',
    "the address of a bucket": rb"[0-9a-f]{32}(?:\.[a-z]+)?\.r2\.cloudflarestorage\.com",
    "a private key": rb"-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----\s*[A-Za-z0-9+/=]{16}",
    "a token of a service": rb"(?:AKIA[0-9A-Z]{16}|gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{40})",
    "a secret of 64 hexadecimal characters": rb"(?<![0-9A-Za-z])[0-9a-f]{64}(?![0-9A-Za-z])",
}
# Public values with the form of a secret.
PUBLIC = {b"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"}  # SHA-256 of an empty body (SigV4)


class Refused(Exception):
    pass


def content_problems(apk: Path) -> list[str]:
    """What the files in the APK hold that a public APK must not hold. Never shows the secret itself."""
    found = []
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            base = name.rsplit("/", 1)[-1].lower()
            if base == CONFIG:
                found.append(f"{name}: the configuration of phone-setup")
            elif base.endswith(KEY_FILES):
                found.append(f"{name}: a key file")
            elif name.startswith("assets/") and not name.endswith("/") and name not in ASSETS:
                found.append(f"{name}: an unknown asset")
            data = z.read(name)
            # Android writes some texts with two bytes for each character.
            for text in (data, data.replace(b"\0", b"")) if b"\0" in data else (data,):
                for what, pattern in SECRETS.items():
                    if any(m.group() not in PUBLIC for m in re.finditer(pattern, text)):
                        found.append(f"{name}: {what}")
    return list(dict.fromkeys(found))


def badging(text: str) -> tuple[int, str]:
    """(versionCode, versionName) from `aapt2 dump badging`."""
    m = re.search(r"^package: name='([^']*)' versionCode='(\d+)' versionName='([^']*)'", text, re.M)
    if not m:
        raise Refused("aapt2 gives no version")
    if m[1] != PACKAGE:
        raise Refused(f"the package is {m[1]}, not {PACKAGE}")
    return int(m[2]), m[3]


def manifest_problems(text: str) -> list[str]:
    found = []
    if re.search(r"^application-debuggable", text, re.M):
        found.append("the APK is debuggable")
    if re.search(r"^testOnly=", text, re.M):
        found.append("the APK is only for tests")
    name = badging(text)[1]
    if not re.fullmatch(r"\d+\.\d+\.\d+", name):
        found.append(f"the version name {name!r} is not like 1.2.3")
    return found


def fingerprint(value: str) -> str:
    """The form of apksigner. keytool writes the same value with colons and capital letters."""
    value = value.strip().replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", value):
        raise Refused("the expected SHA-256 of the certificate is missing or is not a SHA-256. "
                      "Set the variable RELEASE_CERT_SHA256 (docs/release.md)")
    return value


def signature_problems(text: str, expected: str) -> list[str]:
    """[text]: `apksigner verify --print-certs`. Exactly one certificate, and it is the expected one."""
    found = re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", text)
    if len(found) != 1:
        return [f"the APK has {len(found)} certificates, not 1"]
    return [] if found[0] == expected else [f"the certificate has the SHA-256 {found[0]}, not the expected {expected}"]


def tool(name: str, *args: str) -> str:
    path = Path(os.environ.get("ANDROID_HOME", "")) / "build-tools" / BUILD_TOOLS / name
    result = subprocess.run([str(path), *args], capture_output=True, text=True)
    if result.returncode != 0:
        raise Refused(f"{name} failed: {(result.stderr or result.stdout).strip()[:400]}")
    return result.stdout


def check(apk: Path, cert: str | None, previous: Path | None) -> tuple[int, str]:
    """[cert] None: the APK has no signature yet."""
    expected = fingerprint(cert) if cert is not None else None
    text = tool("aapt2", "dump", "badging", str(apk))
    code, name = badging(text)
    found = manifest_problems(text) + content_problems(apk)
    if previous:
        old, old_name = badging(tool("aapt2", "dump", "badging", str(previous)))
        if code <= old:
            found.append(f"versionCode {code} is not higher than {old} of the last release ({old_name})")
    if expected:
        found += signature_problems(tool("apksigner", "verify", "--print-certs", str(apk)), expected)
    if found:
        raise Refused("\n".join(found))
    return code, name


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("apk", type=Path)
    p.add_argument("--previous", type=Path, help="the APK of the last release")
    signed = p.add_mutually_exclusive_group(required=True)
    signed.add_argument("--unsigned", action="store_true")
    signed.add_argument("--cert-sha256")
    args = p.parse_args()
    try:
        code, name = check(args.apk, None if args.unsigned else args.cert_sha256, args.previous)
    except (Refused, OSError, zipfile.BadZipFile) as e:
        for line in str(e).splitlines():
            print(f"STOP: {line}", file=sys.stderr)
        return 1
    print(f"version_code={code}\nversion_name={name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
