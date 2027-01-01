#!/usr/bin/env python3
"""Name and check a public build's APKs for a GitHub release.

Run after `./gradlew assembleFullRelease -PnuvioPublic=true`. Reads the build's output-metadata.json and copies each
ABI's APK to builds/release/NuvioKE-<versionName>-<versionCode>-<abi>.apk, the name the in-app update check parses
(core/update/UpdateRelease.kt). Names are never typed by hand. Fails, writing nothing, when any APK entry contains
the TMDB key from local.properties (a public APK ships without one), an APK is not signed by exactly the pinned
release certificate (Spec 159 U1; `apksigner` from the newest build-tools under local.properties' sdk.dir), the mpv
libraries in an APK fail their check (Spec 221: an old FFmpeg, a build path in it, mbedTLS without its locks, or one
mpv cannot load), or the build is not a two-ABI release.
stdlib only: python3 scripts/release-assets.py
"""
import json
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / "app" / "build" / "outputs" / "apk" / "full" / "release"
OUT = ROOT / "builds" / "release"
ABIS = {"armeabi-v7a", "arm64-v8a"}
MPV_RECIPE = ROOT / "app" / "libs" / "mpv-ffmpeg"
# SHA-256 of the nuviotv.jks release certificate (CN=Nuvio NT fork, O=Arshad, C=CA), the one place it is pinned;
# SECURITY.md publishes it. Never the keystore or its password.
RELEASE_CERT_SHA256 = "78fc25d0386f16a291f7459429dccf1d80ddaf8c38b2bb4ded4340347743c6e8"
SIGNER_LINE = re.compile(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", re.MULTILINE)


def local_values(name):
    """Every non-empty value of name in local.properties, in file order (java.util.Properties keeps the last)."""
    values = []
    for line in (ROOT / "local.properties").read_text().splitlines():
        key, _, value = line.partition("=")
        if key.strip() == name and value.strip():
            values.append(value.strip())
    return values


def sdk_dir():
    """The SDK local.properties names: apksigner and the NDK the mpv check needs are in it."""
    sdk = (local_values("sdk.dir") or [None])[-1]
    if not sdk:
        sys.exit("local.properties has no sdk.dir: cannot check the signing certificate and the mpv libraries")
    return Path(sdk)


def apksigner():
    """apksigner of the newest build-tools in the SDK."""
    sdk = sdk_dir()
    def version(tool):  # "36.0.0" sorts above "36.0.0-rc1"
        base, _, suffix = tool.parent.name.partition("-")
        return [int(x) if x.isdigit() else -1 for x in base.split(".")], not suffix
    tools = sorted((sdk / "build-tools").glob("*/apksigner"), key=version)
    if not tools:
        sys.exit(f"no build-tools/*/apksigner under {sdk}")
    return tools[-1]


def check_signer(tool, apk):
    """Fails unless apk verifies and is signed by exactly one certificate, the pinned release one."""
    run = subprocess.run([str(tool), "verify", "--print-certs", str(apk)], capture_output=True, text=True)
    if run.returncode != 0:
        detail = [l for l in (run.stderr + run.stdout).splitlines() if l.strip() and not l.startswith("WARNING:")]
        sys.exit(f"{apk.name}: apksigner verify failed: {' '.join(detail)[:500]}")
    digests = SIGNER_LINE.findall(run.stdout)
    if digests != [RELEASE_CERT_SHA256]:
        sys.exit(f"{apk.name}: signed by {digests or 'no readable certificate'}, not the release certificate "
                 f"{RELEASE_CERT_SHA256} (a debug-signed or wrongly signed build)")
    print(f"{apk.name}: signed by the release certificate")


def check_mpv(apk):
    """Fails unless check.py passes apk's mpv libraries, against the FFmpeg version and NDK build.sh names."""
    recipe = (MPV_RECIPE / "build.sh").read_text()
    ffmpeg = re.search(r"^FFMPEG=(\S+)$", recipe, re.MULTILINE).group(1)
    ndk = sdk_dir() / "ndk" / re.search(r"/ndk/([\d.]+)", recipe).group(1)
    if not ndk.is_dir():
        sys.exit(f"no NDK at {ndk}: cannot check the mpv libraries")
    run = subprocess.run([sys.executable, str(MPV_RECIPE / "check.py"), str(apk), "--ndk", str(ndk), "--ffmpeg", ffmpeg])
    if run.returncode != 0:
        sys.exit(f"{apk.name}: the mpv libraries failed their check (app/libs/README.md)")
    print(f"{apk.name}: mpv libraries complete, with FFmpeg {ffmpeg}")


def local_tmdb_key():
    """Every TMDB_API_KEY value in local.properties (java.util.Properties, which the build reads, keeps the last)."""
    keys = [v.encode() for v in local_values("TMDB_API_KEY")]
    if not keys:
        sys.exit("local.properties has no TMDB_API_KEY: nothing to check the APKs against")
    return keys


def main():
    meta = json.loads((BUILD / "output-metadata.json").read_text())
    apks = {}
    for el in meta["elements"]:
        abi = next((f["value"] for f in el.get("filters", []) if f["filterType"] == "ABI"), None)
        apks[abi] = (BUILD / el["outputFile"], el["versionName"], el["versionCode"])
    if set(apks) != ABIS:
        sys.exit(f"expected the ABIs {sorted(ABIS)}, the build has {sorted(map(str, apks))}")
    keys = local_tmdb_key()
    tool = apksigner()
    for abi, (apk, _, _) in apks.items():
        check_signer(tool, apk)
        check_mpv(apk)
        with zipfile.ZipFile(apk) as z:
            leaked = [n for n in z.namelist() if any(k in z.read(n) for k in keys)]
        if leaked:
            sys.exit(f"{apk.name}: the local TMDB key is in {leaked[:3]}: not a public build (-PnuvioPublic=true)")
        print(f"{apk.name}: no TMDB key in any entry")
    OUT.mkdir(parents=True, exist_ok=True)
    for abi, (apk, name, code) in sorted(apks.items()):
        target = OUT / f"NuvioKE-{name}-{code}-{abi}.apk"
        shutil.copyfile(apk, target)
        print(f"wrote {target.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
