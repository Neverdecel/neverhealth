"""Put all band data of the laptop on the phone, one time, so the app has the full history.

Usage: uv run python -I port.py WORK_DIR [--apply]

It needs a debug build on the phone (`neverhealth phone-setup`). An APK of a GitHub release refuses run-as.

- Reads the local copy of the app (debug build, adb run-as) and keeps it in WORK_DIR/phone-before.tar.
- For each band record: combines the phone version and the laptop version (data/raw/ble_*) with the
  rules of records.py, so that no sample is lost.
- Fills ble_hr247 from the AccessLink continuous_hr data where the band has no sample within 2 minutes
  (while Polar Flow was installed, Flow deleted the 24/7 heart rate on the band).
- With --apply: writes the result to files/local of the app, and moves the score rows to
  files/scores-before-port/. The app then calculates all score rows again at the next start of the
  home screen. Without --apply: only shows what it would write.

WORK_DIR holds health data: it must be outside the repository (use the scratchpad).
"""

import io
import json
import subprocess
import sys
import tarfile
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(ROOT / "src"))
from neverhealth import records  # noqa: E402

RAW = ROOT / "data/raw"
ADB = str(Path.home() / "Android/Sdk/platform-tools/adb")
PKG = "nl.neverhealth.loop"
FILL_GAP_S = 120

args = [a for a in sys.argv[1:] if not a.startswith("--")]
apply = "--apply" in sys.argv
if len(args) != 1:
    sys.exit(__doc__)
work = Path(args[0]).resolve()
if work == ROOT or ROOT in work.parents:
    sys.exit(f"Refused: {work} is in the repository. Use the scratchpad.")
work.mkdir(parents=True, exist_ok=True)


def adb(*cmd: str, data: bytes | None = None) -> bytes:
    return subprocess.run([ADB, *cmd], input=data, capture_output=True, check=True).stdout


# 1. The phone's local copy, as it is now.
before = adb("exec-out", "run-as", PKG, "tar", "-cf", "-", "-C", "files", "local")
(work / "phone-before.tar").write_bytes(before)
phone: dict[str, dict] = {}
with tarfile.open(fileobj=io.BytesIO(before)) as tar:
    for m in tar.getmembers():
        if m.isfile() and m.name.endswith(".json"):
            name = m.name.removeprefix("local/")
            phone[name] = json.loads(tar.extractfile(m).read())

# 2. The laptop's band records.
laptop: dict[str, dict] = {}
for f in sorted(RAW.glob("ble_*/*.json")):
    if f.parent.name == "ble_auto_raw":
        continue  # raw files of the band: the app does not read them
    laptop[f"{f.parent.name}/{f.name}"] = json.loads(f.read_text())


# 3. The 24/7 heart rate from AccessLink where the band has nothing near.
def seconds(t: str) -> float:
    h, m, s = t.split(":")
    return int(h) * 3600 + int(m) * 60 + float(s)


filled = 0
for f in sorted((RAW / "continuous_hr").glob("*.json")):
    date = f.stem
    name = f"ble_hr247/{date}.json"
    env = laptop.get(name) or {"kind": "ble_hr247", "key": date, "source": "accesslink-port",
                                "first_fetched_at": None, "fetched_at": None, "data": [{"date": date, "samples": []}]}
    day = next((d for d in env["data"] if d.get("date") == date), None)
    if day is None:
        day = {"date": date, "samples": []}
        env["data"].append(day)
    own = sorted(seconds(s["startTime"]) for s in day["samples"])
    extra = []
    for s in json.loads(f.read_text())["data"].get("heart_rate_samples", []):
        t = seconds(s["sample_time"])
        if not any(abs(t - o) < FILL_GAP_S for o in own):  # few band samples: a plain scan is fast enough
            extra.append({"hrSamples": [s["heart_rate"]], "startTime": s["sample_time"] + ".000",
                          "triggerType": "TRIGGER_TYPE_TIMED"})
    if extra:
        day["samples"] = sorted(day["samples"] + extra, key=lambda b: b["startTime"])
        laptop[name] = env
        filled += len(extra)

# 4. Combine per record; the result goes to the phone.
out: dict[str, dict] = {}
for name in sorted(set(phone) | set(laptop)):
    kind = name.split("/")[0]
    if name in phone and name in laptop:
        out[name] = records.combine(kind, phone[name], laptop[name])
    else:
        out[name] = phone.get(name) or laptop[name]
new = [n for n in out if n not in phone]
changed = [n for n in out if n in phone and out[n].get("data") != phone[n].get("data")]
print(f"Phone now: {len(phone)} records. After the port: {len(out)} ({len(new)} new, {len(changed)} with more data).")
print(f"Heart rate samples from AccessLink added: {filled}.")
for n in new + changed:
    print(f"  {'new    ' if n in new else 'more   '} {n}")
if not apply:
    print("Nothing written. Add --apply to write to the phone.")
    sys.exit(0)

# 5. Write: a tar through /data/local/tmp, unpacked by the app's own user.
buf = io.BytesIO()
with tarfile.open(fileobj=buf, mode="w") as tar:
    for name in new + changed:
        raw = json.dumps(out[name], ensure_ascii=False).encode()
        info = tarfile.TarInfo(f"local/{name}")
        info.size, info.mtime = len(raw), int(datetime.now().timestamp())
        tar.addfile(info, io.BytesIO(raw))
(work / "port.tar").write_bytes(buf.getvalue())
adb("push", str(work / "port.tar"), "/data/local/tmp/nh-port.tar")
try:
    adb("shell", "run-as", PKG, "tar", "-xf", "/data/local/tmp/nh-port.tar", "-C", "files")
finally:
    adb("shell", "rm", "-f", "/data/local/tmp/nh-port.tar")
stamp = datetime.now().strftime("%Y%m%d-%H%M")
# adb shell joins its arguments into one command line: quote the inner command as one string.
adb("shell", f"run-as {PKG} sh -c 'mkdir -p files/scores-before-port-{stamp} && mv files/scores/*.json files/scores-before-port-{stamp}/'")
print(f"Written: {len(new) + len(changed)} records. Score rows moved to files/scores-before-port-{stamp}/.")
print("The app calculates all score rows again at the next start of the home screen.")
