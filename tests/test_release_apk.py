"""The rules that stop a release (scripts/check_release_apk.py), each with a bad example. No Android tools: the
tests give the output of aapt2 and apksigner. All keys and tokens here are invented."""

import importlib.util
import re
import zipfile
from pathlib import Path

import pytest

spec = importlib.util.spec_from_file_location(
    "check_release_apk", Path(__file__).parents[1] / "scripts/check_release_apk.py")
rel = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rel)

CERT = "ab" * 32
BADGING = "package: name='nl.neverhealth.loop' versionCode='{code}' versionName='{name}' compileSdkVersion='35'\n"
SIGNED = f"Signer #1 certificate DN: CN=Android Debug\nSigner #1 certificate SHA-256 digest: {CERT}\n"
GOOD = {
    "classes.dex": b"\x00neverhealth-config.json\x00secretAccessKey\x00" + next(iter(rel.PUBLIC)) + b"\x00",
    "assets/licenses.txt": b"text",
}


@pytest.fixture
def release(tmp_path, monkeypatch):
    """Check an APK with the given files and tool output."""
    def run(files=None, code=26, name="0.19.0", extra="", signature=SIGNED, cert=CERT, old=None):
        apk, previous = tmp_path / "new.apk", tmp_path / "old.apk"
        with zipfile.ZipFile(apk, "w") as z:
            for path, data in {**GOOD, **(files or {})}.items():
                z.writestr(path, data)
        out = {str(apk): BADGING.format(code=code, name=name) + extra,
               str(previous): BADGING.format(code=old, name="0.18.9")}
        monkeypatch.setattr(rel, "tool", lambda t, *a: signature if t == "apksigner" else out[a[-1]])
        return rel.check(apk, cert, previous if old is not None else None)
    return run


def test_a_good_apk_passes(release):
    assert release() == (26, "0.19.0")
    assert release(old=25) == (26, "0.19.0")
    assert release(cert=None, signature="") == (26, "0.19.0")
    # The form of keytool.
    assert release(cert=":".join(["AB"] * 32) + "\n") == (26, "0.19.0")


@pytest.mark.parametrize("files, reason", [
    ({"assets/neverhealth-config.json": b"{}"}, "configuration of phone-setup"),
    ({"res/raw/neverhealth-config.json": b"{}"}, "configuration of phone-setup"),
    ({"assets/other.json": b"{}"}, "unknown asset"),
    ({"res/debug.keystore": b"x"}, "key file"),
    ({"res/a": b'{"secretAccessKey": "x"}'}, "a configuration"),
    ({"res/a": '{"secretAccessKey": "x"}'.encode("utf-16-le")}, "a configuration"),
    ({"classes2.dex": b"https://" + b"0a" * 16 + b".eu.r2.cloudflarestorage.com"}, "address of a bucket"),
    ({"classes2.dex": b"\x00" + b"0a" * 32 + b"\x00"}, "a secret of 64"),
    ({"res/a": b"-----BEGIN PRIVATE KEY-----\n" + b"A" * 64}, "a private key"),
    ({"res/a": b"ghp_" + b"a" * 36}, "a token of a service"),
])
def test_a_secret_stops_the_release(release, files, reason):
    with pytest.raises(rel.Refused, match=reason) as e:
        release(files)
    assert "0a0a" not in str(e.value) and "ghp_" not in str(e.value)  # never the secret itself in a public log


@pytest.mark.parametrize("change, reason", [
    ({"extra": "application-debuggable\n"}, "debuggable"),
    ({"extra": "testOnly='-1'\n"}, "only for tests"),
    ({"name": "0.19.0+20261226.0700"}, "version name"),
    ({"name": "1;id"}, "version name"),
    ({"old": 26}, "not higher than 26"),
    ({"old": 27}, "not higher than 27"),
    ({"signature": SIGNED.replace("ab", "cd")}, "not the expected"),
    ({"signature": SIGNED * 2}, "2 certificates"),
    ({"signature": ""}, "0 certificates"),
    ({"cert": ""}, "RELEASE_CERT_SHA256"),
    ({"cert": "ab" * 20}, "RELEASE_CERT_SHA256"),
])
def test_a_bad_build_stops_the_release(release, change, reason):
    with pytest.raises(rel.Refused, match=reason):
        release(**change)


def test_another_app_stops_the_release():
    with pytest.raises(rel.Refused, match="package"):
        rel.badging(BADGING.format(code=1, name="1.0.0").replace("neverhealth", "other"))


ROOT = Path(__file__).parents[1]
RISK = (
    "> **Use at your own risk.** neverhealth is free software from a hobby project, without any warranty. To the extent "
    "that the law permits, the author is not liable for any damage or loss from the use of the app, for example lost data "
    "or a problem with the band. The app is not a medical device and gives no medical advice. It is not affiliated with, or "
    "endorsed by, Polar. The full terms are in the [MIT License]("
)


@pytest.mark.parametrize("text", [ROOT / "docs/release.md", *sorted((ROOT / "docs/releases").glob("*.md"))],
                         ids=lambda p: p.name)
def test_the_release_texts_say_use_at_your_own_risk(text):
    before, found, after = text.read_text().partition(RISK)
    assert found
    assert "\n## " not in before and "## Install" in after  # above the steps


def test_the_workflow_signs_with_the_release_key_and_a_secret_password():
    """Not the debug key of Android, and no password on the command line."""
    workflow = (ROOT / ".github/workflows/release.yml").read_text()
    assert "androiddebugkey" not in workflow
    assert re.findall(r"--ks-key-alias[ =](\S+)", workflow) == ["neverhealth"]
    assert re.findall(r"--(?:ks|key)-pass[ =](\S+)", workflow) == ["env:RELEASE_KEYSTORE_PASSWORD"] * 2
    assert re.findall(r"RELEASE_KEYSTORE_PASSWORD: (.+)", workflow) == ["${{ secrets.RELEASE_KEYSTORE_PASSWORD }}"]


def test_the_apk_has_the_license_of_neverhealth():
    licenses = (ROOT / "android/app/src/main/assets/licenses.txt").read_text()
    assert (ROOT / "LICENSE").read_text().strip() in licenses


def test_the_apk_has_the_license_of_libffi():
    """libffi is in libjnidispatch.so of JNA. Its license asks for the notice in each copy."""
    licenses = (ROOT / "android/app/src/main/assets/licenses.txt").read_text()
    section = licenses.partition("\n9. libffi: MIT\n")[2]
    assert "libffi - Copyright (c) 1996-2022  Anthony Green, Red Hat, Inc and others." in section
    assert "Permission is hereby granted, free of charge" in section
    assert "shall be\nincluded in all copies or substantial portions of the Software." in section
    assert "THE SOFTWARE IS PROVIDED ``AS IS''" in section
