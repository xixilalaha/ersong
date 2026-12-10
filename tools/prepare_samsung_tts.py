#!/usr/bin/env python3
"""Extract locally supplied Samsung engine and two verified voice APKs. No network access."""
import argparse
import hashlib
import zipfile
from contextlib import ExitStack
from pathlib import Path

ENGINE_SHA256 = "5bc5c63e82932a92cf35daa9b18b6a65e332deda2c62a3f25e4078bb8156790b"
VOICES = {
    "l02": ("0828829254e8ad49cb5dd65efa574591af6e2cc9f52461af25a32f4615a6fa10", "regular.ivc"),
    "g02": ("6c4f6e93d79a32143a84c7f47ff171bc5dcc6d3a5ad2ffb310ede80608a2a4e0", "regular.ivc"),
}

def checked_apk(path, expected):
    actual = hashlib.sha256(path.read_bytes()).hexdigest()
    if actual != expected:
        raise SystemExit(f"Untested APK: {path.name}; expected {expected}, got {actual}")
    return zipfile.ZipFile(path)

def copy_member(archive, name, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(destination.suffix + ".tmp")
    temporary.write_bytes(archive.read(name))
    temporary.replace(destination)

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("engine_apk", type=Path)
for voice_id in VOICES:
    parser.add_argument(voice_id + "_apk", type=Path)
args = parser.parse_args()
root = Path(__file__).resolve().parent.parent / "app/src/main"
with ExitStack() as stack:
    engine = stack.enter_context(checked_apk(args.engine_apk, ENGINE_SHA256))
    voices = {key: stack.enter_context(checked_apk(getattr(args, key + "_apk"), spec[0])) for key, spec in VOICES.items()}
    # Validate every input before writing any assets.
    for name in ("libsamsungttse.so", "libsmtloader.so", "libsmtfeloader.so"):
        copy_member(engine, "lib/arm64-v8a/" + name, root / "jniLibs/arm64-v8a" / name)
    for key, archive in voices.items():
        for name in ("cfg", "lng", VOICES[key][1], "cache.tsv"):
            copy_member(archive, "assets/" + name, root / ("assets/samsung_tts/voice-" + key) / name)
print("Prepared engine and two original Chinese voice models locally.")
