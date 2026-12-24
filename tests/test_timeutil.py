from datetime import date, datetime

from neverhealth.timeutil import anchor, duration_s, epoch_to_local, night_ref, utc_to_local, wallclock


def test_duration_s():
    assert duration_s("PT1H2M3.5S") == 3723.5
    assert duration_s("PT45M") == 2700
    assert duration_s("P1DT1S") == 86401
    assert duration_s("PT0S") == 0
    assert duration_s(None) is None
    assert duration_s("garbage") is None


def test_wallclock_keeps_explicit_offset():
    assert wallclock("2020-01-01T00:39:07+03:00") == datetime(2020, 1, 1, 0, 39, 7)
    assert wallclock("2022-11-20T20:52:20.57") == datetime(2022, 11, 20, 20, 52, 20, 570000)


def test_wallclock_converts_z(monkeypatch):
    monkeypatch.setenv("NEVERHEALTH_TZ", "Europe/Amsterdam")
    assert wallclock("2026-12-07T10:00:00Z") == datetime(2026, 12, 7, 11, 0)


def test_utc_to_local_prefers_record_offset(monkeypatch):
    monkeypatch.setenv("NEVERHEALTH_TZ", "Europe/Amsterdam")
    assert utc_to_local("2022-11-20T20:52:20", 120) == datetime(2022, 11, 20, 22, 52, 20)
    assert utc_to_local("2026-07-01T20:00:00") == datetime(2026, 7, 1, 22, 0)  # CEST


def test_epoch_to_local():
    assert epoch_to_local(0, 60) == datetime(1970, 1, 1, 1, 0)


def test_anchor_crosses_midnight():
    start = datetime(2026, 12, 6, 23, 10)
    assert anchor(start, "23:10") == datetime(2026, 12, 6, 23, 10)
    assert anchor(start, "23:05") == datetime(2026, 12, 6, 23, 5)  # within slack
    assert anchor(start, "00:41") == datetime(2026, 12, 7, 0, 41)
    assert anchor(start, "06:59") == datetime(2026, 12, 7, 6, 59)


def test_anchor_after_midnight_start():
    start = datetime(2026, 12, 7, 0, 39, 7)
    assert anchor(start, "00:39") == datetime(2026, 12, 7, 0, 39)
    assert anchor(start, "05:00") == datetime(2026, 12, 7, 5, 0)


def test_night_ref_fallback():
    ref = night_ref(date(2026, 12, 7))
    assert anchor(ref, "23:30", slack=ref - ref) == datetime(2026, 12, 6, 23, 30)
    assert anchor(ref, "03:00", slack=ref - ref) == datetime(2026, 12, 7, 3, 0)
