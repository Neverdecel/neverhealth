"""Check that each arm64 native library in the APK is aligned to 16 KB pages (ELF LOAD segments).

Usage: python3 -I check-apk.py [path/to/app.apk]. Exit 1 when a library is not aligned.
"""

import struct
import sys
import zipfile
from pathlib import Path

DEFAULT = Path(__file__).resolve().parents[4] / "android/app/build/outputs/apk/debug/app-debug.apk"


def load_alignments(elf: bytes) -> list[int]:
    phoff = struct.unpack_from("<Q", elf, 0x20)[0]
    phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    out = []
    for i in range(phnum):
        off = phoff + i * phentsize
        if struct.unpack_from("<I", elf, off)[0] == 1:  # PT_LOAD
            out.append(struct.unpack_from("<Q", elf, off + 48)[0])
    return out


def main() -> int:
    apk = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT
    bad = 0
    with zipfile.ZipFile(apk) as z:
        for name in sorted(n for n in z.namelist() if n.startswith("lib/arm64-v8a/") and n.endswith(".so")):
            aligns = load_alignments(z.read(name))
            ok = min(aligns) >= 16384
            bad += not ok
            print(f"{'OK      ' if ok else 'NOT 16KB'} {name} {sorted(set(aligns))}")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
