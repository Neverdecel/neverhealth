"""Install over Wi-Fi: pairing and finding the phone through adb's mDNS, with a fake adb."""

import stat

import pytest

from neverhealth import phone

MDNS = """List of discovered mdns services
adb-1A2B3C4D-AbCdEf\t_adb-tls-pairing._tcp\t192.168.1.23:41235
adb-1A2B3C4D-AbCdEf\t_adb-tls-connect._tcp.\t192.168.1.23:37115
"""

# Answers like adb: no device until `adb connect` to the address that mDNS gave.
FAKE_ADB = """#!/bin/sh
state="{state}"
echo "$@" >> "$state.calls"
case "$1" in
  devices) echo "List of devices attached"; [ -f "$state.connected" ] && printf '192.168.1.23:37115\\tdevice\\n' ;;
  mdns) printf '{mdns}' ;;
  connect) [ "$2" = "192.168.1.23:37115" ] && touch "$state.connected"; echo "connected to $2" ;;
  pair) [ "$3" = "123456" ] && echo "Successfully paired to $2 [guid=adb-1A2B3C4D]" || echo "Failed: Wrong password" ;;
esac
exit 0
"""


@pytest.fixture
def fake_adb(tmp_path, monkeypatch):
    tool = tmp_path / "adb"
    tool.write_text(FAKE_ADB.format(state=tmp_path / "s", mdns=MDNS.replace("\t", "\\t").replace("\n", "\\n")))
    tool.chmod(tool.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setattr(phone, "adb", lambda: str(tool))
    monkeypatch.setattr(phone.time, "sleep", lambda s: None)
    return tmp_path / "s.calls"


def test_parse():
    assert phone.mdns_services(MDNS) == {
        phone.PAIRING: ["192.168.1.23:41235"],
        phone.CONNECT: ["192.168.1.23:37115"],
    }
    assert phone.ready_devices("List of devices attached\nA1\tdevice\nB2\tunauthorized\nC3\toffline\n") == ["A1"]


def test_pair(fake_adb):
    assert phone.pair("123456") == "192.168.1.23:41235"
    with pytest.raises(phone.PhoneSetupError, match="Koppelen mislukt"):
        phone.pair("000000")


def test_install_over_wifi(fake_adb, tmp_path):
    apk = tmp_path / "app.apk"
    apk.write_bytes(b"apk")
    assert phone.install(apk) == "wifi"
    calls = fake_adb.read_text()
    assert "connect 192.168.1.23:37115" in calls
    assert f"-s 192.168.1.23:37115 install -r {apk}" in calls


def test_no_phone(tmp_path, monkeypatch):
    tool = tmp_path / "adb"
    tool.write_text('#!/bin/sh\n[ "$1" = devices ] && echo "List of devices attached"\nexit 0\n')
    tool.chmod(tool.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setattr(phone, "adb", lambda: str(tool))
    assert phone.find_phone(str(tool), wait_s=0) is None


def test_freshness_warns_when_the_phone_stopped_reading(tmp_path):
    from datetime import datetime, timezone

    from neverhealth.phone import freshness
    from neverhealth.store import RawStore

    store = RawStore(tmp_path)
    assert freshness(store) is None
    store.put("_phone_state", "2026-11-11", {"taken_at": "2026-11-11T09:00:00Z",
                                            "status": {"last_loop_sync": "2026-11-11T08:00:00Z"}}, source="t")
    line, stale = freshness(store, now=datetime(2026, 11, 11, 9, 30, tzinfo=timezone.utc))
    assert not stale and "1 u 30 min geleden" in line and "30 min geleden" in line
    _, stale = freshness(store, now=datetime(2026, 11, 11, 14, 1, tzinfo=timezone.utc))
    assert stale
