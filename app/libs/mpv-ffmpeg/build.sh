#!/bin/bash
# Builds ../mpv-android-lib-local.aar: mpv-android-lib 0.1.12 with its FFmpeg replaced by the pinned release below
# (Spec 221 X2-01). Why, what changed and how to update: ../README.md § mpv-android-lib-local.aar.
# Needs NDK r29 (29.0.14206865), git, gpg, make, curl, pkg-config, python3. About 15 minutes on 4 cores.
#   app/libs/mpv-ffmpeg/build.sh <work dir, about 3 GB, not in /tmp>        (ANDROID_HOME: default ~/android-sdk)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
work="$(mkdir -p "${1:?usage: build.sh <work dir>}" && cd "$1" && pwd)"
sdk="${ANDROID_HOME:-$HOME/android-sdk}"
ndk="$sdk/ndk/29.0.14206865"
[ -d "$ndk" ] || { echo "NDK r29 not found at $ndk" >&2; exit 1; }

FFMPEG=8.1.4
FFMPEG_SHA=8155bdaf6640bfcec206d543a152832d1737a225eb64edf7d9e4f912f0f04bac
FFMPEG_KEY=FCF986EA15E6E293A5644F10B4322F04D67658D8
AAR_SHA=bb1a007c545cc7ac3304293ae79866b5361a48449ee7648c4030d5355869effc
BUILDSCRIPTS=96c3507c5fc8eedbf5fff458101cad794392eca7   # mpv-android v0.1.12
# The versions 0.1.12 was built with (depinfo.sh; dav1d from the commit the AAR reports)
MBEDTLS=3.6.5
MBEDTLS_SHA=4a11f1777bb95bf4ad96721cac945a26e04bf19f57d905f241fe77ebeddf46d8
LIBXML2=2.13.5
LIBXML2_SHA=37cdec8cd20af8ab0decfa2419b09b4337c2dbe9da5615d2a26f547449fecf2a
DAV1D=daef39627713a3e09873e78df65b268386cb4c20
export cores="${cores:-4}"

fetch() { # <file> <sha256> <url>
  [ -f "$1" ] || { curl -fsSL -o "$1.part" "$3" && mv "$1.part" "$1"; }
  echo "$2  $1" | sha256sum -c --quiet || { echo "checksum mismatch: $1" >&2; exit 1; }
}
clone() { # <dir> <url> <commit>
  [ -d "$1/.git" ] || git init -q "$1"
  git -C "$1" fetch -q --depth 1 "$2" "$3"
  git -C "$1" -c advice.detachedHead=false checkout -qf FETCH_HEAD
  [ "$(git -C "$1" rev-parse HEAD)" = "$3" ]
}

cd "$work"
fetch mpv-android-lib-0.1.12.aar "$AAR_SHA" \
  https://repo1.maven.org/maven2/io/github/abdallahmehiz/mpv-android-lib/0.1.12/mpv-android-lib-0.1.12.aar
fetch "ffmpeg-$FFMPEG.tar.xz" "$FFMPEG_SHA" "https://ffmpeg.org/releases/ffmpeg-$FFMPEG.tar.xz"
curl -fsSL -o "ffmpeg-$FFMPEG.tar.xz.asc" "https://ffmpeg.org/releases/ffmpeg-$FFMPEG.tar.xz.asc"
curl -fsSL -o ffmpeg-devel.asc https://ffmpeg.org/ffmpeg-devel.asc
export GNUPGHOME="$work/gpg"; mkdir -p -m700 "$GNUPGHOME"
gpg -q --import ffmpeg-devel.asc
gpg --status-fd 1 --verify "ffmpeg-$FFMPEG.tar.xz.asc" "ffmpeg-$FFMPEG.tar.xz" 2>/dev/null |
  grep -q "^\[GNUPG:\] VALIDSIG .*$FFMPEG_KEY" || { echo "FFmpeg signature check failed" >&2; exit 1; }
fetch "mbedtls-$MBEDTLS.tar.bz2" "$MBEDTLS_SHA" \
  "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-$MBEDTLS/mbedtls-$MBEDTLS.tar.bz2"
fetch "libxml2-$LIBXML2.tar.gz" "$LIBXML2_SHA" \
  "https://gitlab.gnome.org/GNOME/libxml2/-/archive/v$LIBXML2/libxml2-v$LIBXML2.tar.gz"
[ -d venv ] || python3 -m venv venv
venv/bin/pip -q install --no-deps --only-binary :all: --require-hashes -r /dev/stdin <<'PINS'
meson==1.13.1 --hash=sha256:a00d772ab99f1388b360f9641563927261b27856f61d0f34e3efee791967acf7
ninja==1.13.2 --hash=sha256:65a24341b5ac09fcadcc37082660be40a94174e51a937fabf6e2cae26225fa2c
PINS
export PATH="$work/venv/bin:$PATH"

clone mpv-android https://github.com/abdallahmehiz/mpv-android "$BUILDSCRIPTS"
cd mpv-android/buildscripts
rm -rf deps prefix; mkdir -p deps sdk
ln -sfn "$ndk" sdk/android-ndk-r29
for d in mbedtls libxml2 ffmpeg; do mkdir "deps/$d"; done
tar xjf "$work/mbedtls-$MBEDTLS.tar.bz2" -C deps/mbedtls --strip-components=1
tar xzf "$work/libxml2-$LIBXML2.tar.gz" -C deps/libxml2 --strip-components=1
tar xJf "$work/ffmpeg-$FFMPEG.tar.xz" -C deps/ffmpeg --strip-components=1
clone deps/dav1d https://github.com/videolan/dav1d "$DAV1D"

# mbedTLS 3.6's TLS 1.3 uses process-wide state and its locks are off by default, but mpv and FFmpeg open HTTPS
# connections on several threads. In the header, not CFLAGS: FFmpeg must see the same.
for opt in MBEDTLS_THREADING_C MBEDTLS_THREADING_PTHREAD; do
  python3 deps/mbedtls/scripts/config.py -f deps/mbedtls/include/mbedtls/mbedtls_config.h set $opt
  grep -q "^#define $opt\$" deps/mbedtls/include/mbedtls/mbedtls_config.h
done
# The locks make its sample programs, which `make install` builds, ask for a libpthread. Android has that in libc.
sed -i 's/ -lpthread\b//' deps/mbedtls/scripts/common.make deps/mbedtls/programs/Makefile
# Exists only with the locks compiled in. Exported so that check.py can see them in the stripped library.
sed -i 's/^\( *\)av\*;$/&\n\1mbedtls_mutex_lock;/' deps/ffmpeg/libavformat/libavformat.v
grep -q '^ *mbedtls_mutex_lock;$' deps/ffmpeg/libavformat/libavformat.v
# On by default since 8.1 with mbedTLS, for WebRTC publishing: not in 0.1.12's set, nothing here uses them.
sed -i 's/--disable-{encoders,devices}/&\n\t--disable-protocol=dtls --disable-muxer=whip/' scripts/ffmpeg.sh
grep -q -- --disable-protocol=dtls scripts/ffmpeg.sh
# FFmpeg embeds its configure line and some source paths. Take the work dir out of both: it is normally under the
# builder's home, which the public release guard refuses in a library.
sed -i "s|--extra-cflags=\"|&-ffile-prefix-map=$PWD=. |; s|^make -j.*|sed -i '/FFMPEG_CONFIGURATION/s\|$PWD\|.\|g' config.h\n&|" scripts/ffmpeg.sh
grep -q -- "-ffile-prefix-map=$PWD=\\. " scripts/ffmpeg.sh
grep -q "^sed -i '/FFMPEG_CONFIGURATION/" scripts/ffmpeg.sh
# libxml2 is only linked against here: the APK keeps the AAR's own libxml2.so. That one has thread-alloc off, but
# 2.13.5's meson file forces it on, and libavformat.so would then need __xmlFree / __xmlRealloc, which the AAR's
# libxml2.so lacks: libavformat.so, and so mpv, would not load.
sed -i 's/^want_thread_alloc = threads_dep.found()$/want_thread_alloc = false/' deps/libxml2/meson.build
grep -q '^want_thread_alloc = false$' deps/libxml2/meson.build

# buildall.sh's functions without its command line
sed '/^while \[ \$# -gt 0 \]/,$d' buildall.sh > functions.sh
libxml2() (
  . include/path.sh; cd deps/libxml2; unset CC CXX
  meson setup "_b$ndk_suffix" --cross-file "$prefix_dir/crossfile.txt" --default-library shared -Dpython=false -Diconv=disabled
  ninja -C "_b$ndk_suffix" libxml2.so   # its runtest needs glob(), API 28
  DESTDIR="$prefix_dir" meson install -C "_b$ndk_suffix" --no-rebuild --tags devel
  cp "_b$ndk_suffix/libxml2.so" "$prefix_dir/lib/"
  sed -i 's|^Cflags:.*|Cflags: -I${includedir}/libxml2|' "$prefix_dir/lib/pkgconfig/libxml-2.0.pc"
)
for target_arch in armv7l arm64; do   # functions.sh sets $arch itself
  (
    set +u; . include/depinfo.sh; . ./functions.sh
    nodeps=1; loadarch $target_arch; setup_prefix
    [ "$prefix_dir" = "$PWD/prefix/$target_arch" ]
    build mbedtls; build dav1d; libxml2; build ffmpeg
  )
done

python3 "$here/repack.py" "$work/mpv-android-lib-0.1.12.aar" "$work/mpv-android-lib-local.aar" "$ndk" \
  armeabi-v7a="$PWD/prefix/armv7l/lib" arm64-v8a="$PWD/prefix/arm64/lib"
python3 "$here/check.py" "$work/mpv-android-lib-local.aar" --ndk "$ndk" --ffmpeg "$FFMPEG" \
  --old "$work/mpv-android-lib-0.1.12.aar"
cp "$work/mpv-android-lib-local.aar" "$here/../"
sha256sum "$here/../mpv-android-lib-local.aar"
echo "BUILD OK"
