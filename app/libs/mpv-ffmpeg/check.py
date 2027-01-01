#!/usr/bin/env python3
"""check.py <AAR or APK> --ndk <NDK dir> [--ffmpeg <version>] [--old <0.1.12 AAR>]: can mpv load, and is it the new FFmpeg?

For each ABI in the file, starting at libplayer.so and libmpv.so (what is.xyz.mpv.MPV loads) and following DT_NEEDED:
every library must be in the file or an NDK library of API 24 (the app's minSdk), and every symbol a library needs
must be defined by one it loads, with the same symbol version. A missing one stops mpv from starting on a device.
--ffmpeg: every FFmpeg library reports that version and names no home directory, and libavcodec holds the
CVE-2026-8461 fix, and libavformat has mbedTLS's locks.
--old: no symbol the old FFmpeg libraries exported is gone. Exit 0 with "CHECK OK" only when all hold.
"""
import argparse
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

API = 24
TRIPLES = {"armeabi-v7a": "arm-linux-androideabi", "arm64-v8a": "aarch64-linux-android"}
FFMPEG_LIBS = ["avcodec", "avdevice", "avfilter", "avformat", "avutil", "swresample", "swscale"]
# magicyuv.c, FFmpeg 374b726ffa (in 8.1.2 as 9516e6900a): the check on the slice height the exploit used
CVE_2026_8461 = b"is not aligned to chroma vertical"
# Overlapping HTTPS connections crash without the locks. build.sh exports this symbol; it exists only with them
MBEDTLS_LOCKS = "mbedtls_mutex_lock"


class Elf:
    def __init__(self, path, tools):
        def run(*args):
            return subprocess.run([str(a) for a in args], check=True, capture_output=True, text=True).stdout
        dyn = run(tools / "llvm-readelf", "-dW", path)
        self.needed = re.findall(r"\(NEEDED\).*\[(.*)\]", dyn)
        self.defined, self.undefined = set(), set()
        for line in run(tools / "llvm-nm", "-D", path).splitlines():
            *_, kind, name = line.split()
            if kind == "U":
                self.undefined.add(name)
            elif kind not in "wv":  # a weak import may stay unresolved
                base, _, version = name.replace("@@", "@").partition("@")
                self.defined |= {base, f"{base}@{version}"} if version else {base}


def members(archive, abi):
    prefix = next(p for p in (f"jni/{abi}/", f"lib/{abi}/") if any(n.startswith(p) for n in archive.namelist()))
    return {n[len(prefix):]: n for n in archive.namelist() if n.startswith(prefix) and n.endswith(".so")}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("file")
    ap.add_argument("--ndk", required=True)
    ap.add_argument("--ffmpeg")
    ap.add_argument("--old")
    args = ap.parse_args()
    tools = Path(args.ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    problems = []
    with zipfile.ZipFile(args.file) as z, tempfile.TemporaryDirectory() as tmp:
        abis = sorted({n.split("/")[1] for n in z.namelist() if re.match(r"(jni|lib)/[^/]+/libmpv\.so$", n)})
        if not abis or set(abis) - set(TRIPLES):
            sys.exit(f"unexpected ABIs with libmpv.so: {abis}")
        for abi in abis:
            shipped = members(z, abi)
            system = tools.parent / "sysroot/usr/lib" / TRIPLES[abi] / str(API)
            loaded = {}

            def load(name):
                if name in loaded:
                    return loaded[name]
                if name in shipped:
                    path = Path(tmp) / abi / name
                    path.parent.mkdir(exist_ok=True)
                    path.write_bytes(z.read(shipped[name]))
                elif (system / name).exists():
                    path = system / name
                else:
                    loaded[name] = None
                    return None
                loaded[name] = Elf(path, tools)
                return loaded[name]

            def closure(name, seen):
                for dep in load(name).needed:
                    if dep not in seen:
                        seen.add(dep)
                        if load(dep) and dep in shipped:
                            closure(dep, seen)
                return seen

            needed = 0
            todo = ["libmpv.so", "libplayer.so"]
            done = set()
            while todo:
                name = todo.pop()
                if name in done:
                    continue
                done.add(name)
                deps = closure(name, set())
                for dep in sorted(d for d in deps if loaded[d] is None):
                    problems.append(f"{abi} {name}: needs {dep}, neither shipped nor in Android API {API}")
                defined = set().union(loaded[name].defined, *(loaded[d].defined for d in deps if loaded[d]))
                missing = {s for s in loaded[name].undefined if s not in defined}
                needed += len(loaded[name].undefined)
                if missing:
                    problems.append(f"{abi} {name}: no library it loads defines {', '.join(sorted(missing))}")
                todo += [d for d in deps if d in shipped]
            if args.ffmpeg:
                for lib in FFMPEG_LIBS:
                    data = z.read(shipped[f"lib{lib}.so"])
                    # libswscale carries no release string, only its own configure line
                    mark = f"FFmpeg version {args.ffmpeg}\0" if lib != "swscale" else "--disable-protocol=dtls"
                    if mark.encode() not in data:
                        problems.append(f"{abi} lib{lib}.so is not FFmpeg {args.ffmpeg}")
                    if b"/home/" in data:
                        problems.append(f"{abi} lib{lib}.so holds the path of the directory it was built in")
                if CVE_2026_8461 not in z.read(shipped["libavcodec.so"]):
                    problems.append(f"{abi} libavcodec.so lacks the CVE-2026-8461 check")
                if MBEDTLS_LOCKS not in loaded["libavformat.so"].defined:
                    problems.append(f"{abi} libavformat.so has mbedTLS without its locks (MBEDTLS_THREADING_C)")
            if args.old:
                with zipfile.ZipFile(args.old) as old:
                    was = members(old, abi)
                    for lib in FFMPEG_LIBS:
                        path = Path(tmp) / f"old-{abi}-{lib}.so"
                        path.write_bytes(old.read(was[f"lib{lib}.so"]))
                        lost = Elf(path, tools).defined - loaded[f"lib{lib}.so"].defined
                        if lost:
                            problems.append(f"{abi} lib{lib}.so no longer exports {', '.join(sorted(lost))}")
            print(f"{abi}: {len(done)} libraries, {needed} symbols they need")
    if problems:
        sys.exit("CHECK FAILED\n  " + "\n  ".join(problems))
    print("CHECK OK")


if __name__ == "__main__":
    main()
