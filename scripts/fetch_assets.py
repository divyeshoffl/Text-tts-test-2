#!/usr/bin/env python3
"""
Downloads everything the APK needs that is too big to keep in git, and shrinks it:

  * sherpa-onnx native libraries (arm64-v8a + armeabi-v7a only)
  * 4 Piper English voices, quantised to int8 (63 MB -> ~19 MB each)
  * a pruned, English-only espeak-ng data folder (19 MB -> ~2 MB)

Bundled voices go into app/src/main/assets; every voice is also zipped into dist/voices/
so it can be offered as an optional download.

Usage:  pip install onnxruntime onnx numpy sherpa-onnx==1.12.40
        python scripts/fetch_assets.py [--verify]
"""
import argparse
import os
import shutil
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from pathlib import Path

SHERPA_VERSION = "1.12.40"
BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
ABIS = ["arm64-v8a", "armeabi-v7a"]
LIBS = ["libsherpa-onnx-jni.so", "libonnxruntime.so"]

# id used by the app -> sherpa-onnx package name
VOICES = {
    "amy": "vits-piper-en_US-amy-low",
    "ryan": "vits-piper-en_US-ryan-low",
    "lessac": "vits-piper-en_US-lessac-low",
    "alan": "vits-piper-en_GB-alan-low",
}
BUNDLED = ["amy", "ryan"]
ESPEAK_KEEP = ["intonations", "lang", "voices", "phondata", "phondata-manifest",
               "phonindex", "phontab", "en_dict"]

# Tesseract OCR model ("fast" = small and quick, good accuracy on printed pages).
TESSDATA = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main"
OCR_LANGS = ["eng"]

ROOT = Path(__file__).resolve().parent.parent
MAIN = ROOT / "app" / "src" / "main"
DIST = ROOT / "dist" / "voices"


def download(url: str, dest: Path):
    print(f"  downloading {url.split('/')[-1]} ...", flush=True)
    urllib.request.urlretrieve(url, dest)


def extract(archive: Path, into: Path):
    with tarfile.open(archive, "r:bz2") as t:
        try:
            t.extractall(into, filter="data")
        except TypeError:  # older Python
            t.extractall(into)


def fetch_libs(tmp: Path):
    print("== native libraries")
    arc = tmp / "android.tar.bz2"
    download(f"{BASE}/v{SHERPA_VERSION}/sherpa-onnx-v{SHERPA_VERSION}-android.tar.bz2", arc)
    out = tmp / "android"
    extract(arc, out)
    for abi in ABIS:
        dest = MAIN / "jniLibs" / abi
        dest.mkdir(parents=True, exist_ok=True)
        for lib in LIBS:
            src = next(out.rglob(f"{abi}/{lib}"))
            shutil.copy2(src, dest / lib)
            print(f"  {abi}/{lib}  {src.stat().st_size / 1e6:.1f} MB")


def quantize(src: Path, dst: Path):
    from onnxruntime.quantization import QuantType, quantize_dynamic
    quantize_dynamic(str(src), str(dst), weight_type=QuantType.QUInt8)


def verify(model: Path, tokens: Path, espeak: Path, name: str):
    import sherpa_onnx
    cfg = sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        vits=sherpa_onnx.OfflineTtsVitsModelConfig(model=str(model), tokens=str(tokens), data_dir=str(espeak)),
        num_threads=1))
    audio = sherpa_onnx.OfflineTts(cfg).generate("Hello there. This is a test of the voice.", sid=0, speed=1.0)
    secs = len(audio.samples) / audio.sample_rate
    if secs < 1.0:
        sys.exit(f"VERIFY FAILED: {name} produced only {secs:.2f}s of audio")
    print(f"  verified {name}: {secs:.1f}s of audio at {audio.sample_rate} Hz")


def fetch_voices(tmp: Path, do_verify: bool):
    print("== voices")
    DIST.mkdir(parents=True, exist_ok=True)
    espeak_done = False
    for vid, pkg in VOICES.items():
        print(f"- {vid} ({pkg})")
        arc = tmp / f"{pkg}.tar.bz2"
        download(f"{BASE}/tts-models/{pkg}.tar.bz2", arc)
        ex = tmp / pkg
        extract(arc, ex)
        arc.unlink()
        folder = next(ex.iterdir())
        onnx = next(p for p in folder.glob("*.onnx"))
        tokens = folder / "tokens.txt"

        if not espeak_done:  # same data in every English voice; keep one pruned copy
            dest = MAIN / "assets" / "espeak-ng-data"
            shutil.rmtree(dest, ignore_errors=True)
            dest.mkdir(parents=True)
            for name in ESPEAK_KEEP:
                s = folder / "espeak-ng-data" / name
                (shutil.copytree if s.is_dir() else shutil.copy2)(s, dest / name)
            espeak_done = True
            print(f"  espeak data: {sum(f.stat().st_size for f in dest.rglob('*') if f.is_file()) / 1e6:.1f} MB")

        small = tmp / f"{vid}.model.onnx"
        quantize(onnx, small)
        print(f"  {onnx.stat().st_size / 1e6:.1f} MB -> {small.stat().st_size / 1e6:.1f} MB")
        if do_verify:
            verify(small, tokens, MAIN / "assets" / "espeak-ng-data", vid)

        with zipfile.ZipFile(DIST / f"{vid}.zip", "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
            z.write(small, "model.onnx")
            z.write(tokens, "tokens.txt")
        if vid in BUNDLED:
            d = MAIN / "assets" / "voices" / vid
            shutil.rmtree(d, ignore_errors=True)
            d.mkdir(parents=True)
            shutil.copy2(small, d / "model.onnx")
            shutil.copy2(tokens, d / "tokens.txt")
        shutil.rmtree(ex, ignore_errors=True)
        small.unlink()


def fetch_tessdata():
    print("== OCR model")
    dest = MAIN / "assets" / "tessdata"
    dest.mkdir(parents=True, exist_ok=True)
    for lang in OCR_LANGS:
        out = dest / f"{lang}.traineddata"
        download(f"{TESSDATA}/{lang}.traineddata", out)
        if out.stat().st_size < 1_000_000:
            sys.exit(f"OCR model {lang} looks wrong ({out.stat().st_size} bytes)")
        print(f"  {lang}.traineddata  {out.stat().st_size / 1e6:.1f} MB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--verify", action="store_true", help="synthesise a test sentence with every shrunk voice")
    args = ap.parse_args()
    with tempfile.TemporaryDirectory() as t:
        tmp = Path(t)
        fetch_libs(tmp)
        fetch_tessdata()
        fetch_voices(tmp, args.verify)
    print("\nDone. Bundled voices:", ", ".join(BUNDLED))
    for f in sorted(DIST.glob("*.zip")):
        print(f"  dist/voices/{f.name}  {f.stat().st_size / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
