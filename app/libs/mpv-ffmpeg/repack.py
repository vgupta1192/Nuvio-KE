#!/usr/bin/env python3
"""repack.py <0.1.12 AAR> <out AAR> <NDK dir> <abi>=<lib dir>...: the AAR with its FFmpeg libraries replaced.

Every other entry is copied as it is. ABIs not named on the command line are left out, so no old FFmpeg stays in.
"""
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

FFMPEG_LIBS = {f"lib{n}.so" for n in ("avcodec", "avdevice", "avfilter", "avformat", "avutil", "swresample", "swscale")}


def main():
    src, out, ndk, *pairs = sys.argv[1:]
    dirs = dict(p.split("=", 1) for p in pairs)
    strip = Path(ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
    replaced = 0
    with zipfile.ZipFile(src) as old, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as new:
        for info in old.infolist():
            data = old.read(info)
            parts = info.filename.split("/")
            if parts[0] == "jni" and len(parts) > 1 and parts[1]:
                if parts[1] not in dirs:
                    continue
                if parts[-1] in FFMPEG_LIBS:
                    with tempfile.TemporaryDirectory() as tmp:
                        stripped = Path(tmp) / parts[-1]
                        subprocess.run([strip, "--strip-unneeded", "-o", stripped, Path(dirs[parts[1]]) / parts[-1]],
                                       check=True)
                        data = stripped.read_bytes()
                    replaced += 1
            entry = zipfile.ZipInfo(info.filename, info.date_time)  # same names and times: a rebuild is comparable
            entry.compress_type = zipfile.ZIP_DEFLATED
            entry.external_attr = info.external_attr
            new.writestr(entry, data)
    if replaced != len(FFMPEG_LIBS) * len(dirs):
        sys.exit(f"replaced {replaced} libraries, expected {len(FFMPEG_LIBS) * len(dirs)}")


if __name__ == "__main__":
    main()
