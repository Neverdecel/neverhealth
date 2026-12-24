#!/usr/bin/env bash
# Screenshot of the phone over adb, plus a copy at 1/3 size to read.
# Usage: phone-shot.sh <output dir> [name]. Use the scratchpad: the image shows health data.
set -euo pipefail
ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
out="${1:?give an output directory (the scratchpad)}"
name="${2:-phone}"
mkdir -p "$out"
"$ADB" exec-out screencap -p > "$out/$name.png"
uv run --quiet --with pillow python -I - "$out/$name.png" "$out/$name-small.png" <<'PY'
import sys
from PIL import Image
im = Image.open(sys.argv[1])
im.resize((im.width // 3, im.height // 3)).save(sys.argv[2])
print(sys.argv[2])
PY
