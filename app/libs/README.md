## Bundled native components: versions and provenance (2026-11-01)

User-facing licences and source links: `app/src/main/assets/licenses/THIRD_PARTY_NOTICES.md`. How each version
below was identified (read from the binaries and their upstream repos, spot-checked; the Media3 entry by the
2026-11-02 rebuild it records):

- Media3 AARs here: base 1.8.0 (`MediaLibraryInfo` in lib-common). Modified source: https://github.com/halibiram/media
  branch `feature/nuvio-engine-config-api` (both commits below are on it). lib-exoplayer =
  `d8a9c7f58fa321e5f389a877b3bc495ac52f8ade` (a child of `b5a11f5f9c581064ef64c098fc05133e36a331b4`), ysosrs
  328bb05c0, then the audio and native allocator splices below. lib-common, -extractor, -datasource, -datasource-okhttp and -exoplayer-hls =
  `4bb1cb1f4751fff095c3b8a3993caee5e39bcc55` (2026-06-25; arrived with ysosrs's 0.7.17-beta-nt1 squash), rebuild-verified
  2026-11-02: `git fetch --depth 1 https://github.com/halibiram/media <that commit>` and check out
  `FETCH_HEAD`; halibiram/media's own wrapper (Gradle 8.10.2, AGP 8.8.1) on JDK 21 (Temurin 21.0.13), SDK platform 35
  + build-tools 35.0.0 (NDK 28.2.13676358 installed by the build); `./gradlew :lib-<name>:assembleRelease` for the
  five, output `libraries/<dir>/buildout/outputs/aar/lib-<name>-release.aar`. Compared with the shipped AAR entry by
  entry, nested `classes.jar` and `annotations.zip` included, ignoring zip timestamps, order and compression and
  reading CRLF as LF in `.xml` / `.txt` / `.properties` / `.pro` entries (the shipped ones are CRLF, a Windows
  checkout): every entry identical. JDK 17 javac does not reproduce 6 datasource and 2 okhttp classes. lib-decoder-av1 =
  unmodified androidx/media 1.8.0 (`b7bbc6e2bc`) decoder_av1 + libgav1, built by NuvioTV upstream (project commit
  378042016) with JDK 17 and NDK 27.0.12077973; its 6 classes match 1.8.0 compiled with JDK 17 (javac-level check,
  no Gradle rebuild); the libgav1 / abseil / cpu_features revisions are not embedded, so `libgav1JNI.so` is
  unverified.
- `nextlib-mediainfo-local.aar`: nextlib 1.9.1-0.11.0 (`302adbfa91`) mediainfo classes + one `libmediainfo.so` per
  ABI (armeabi-v7a, arm64-v8a) with FFmpeg 6.1.7 and mbedTLS 3.6.8 linked statically, so its FFmpeg does not clash
  with mpv-android-lib's libav*.so. Built by `.github/workflows/build-nextlib-mediainfo.yml` with
  `.github/nextlib/nextlib-mediainfo-static.patch` (build changes only); it replaced the private build JFeverish
  f66e3b2b4 introduced upstream (same classes.jar byte for byte, the same JNI functions). Used only by the
  AFR preflight's local-file probe and second stage (`AfrMediaProbe`). Rebuild record: section below.
- `mpv-android-lib-local.aar`: mpv-android-lib 0.1.12 with its FFmpeg replaced by 8.1.4 (section below).
- `../src/main/jniLibs/*/libtorrserver.so`: YouROK TorrServer MatriX.152 release binaries (vcs.revision cfefc6c9,
  Go 1.25.14), byte for byte the upstream assets `TorrServer-android-{arm7,arm64,386,amd64}`, not UPX-packed (Spec 221
  D5: the APK stays the same size, about 23 MB more installed). Only v7a + arm64 ship (ABI splits). SHA-256:
  - arm7 `b0268b7394aa070b9272d94314dddc39d986f20dffb7ce582514a301fe15f486`
  - arm64 `168045641261c30cef6ce035ad0d14cda74b143f242f844a0733b04680401522`
  - 386 `1c46ec806f104606f6054ac6404cd67d41fde2b56917be028d37f1055c591a0b`
  - amd64 `f57e5b4df291cb6c66e669818350388b71c90ca5429e23b002bda5d921ef4810`

  On an update, compare upstream's `SetDefaultConfig` (`server/settings/btsets.go`) with `FIRST_START_SETTINGS` in
  `TorrServerBinary.kt`, and look for a new default that opens a port or announces on the home network.
- `../../DV7/libdovi/*/lib/libdovi.a` (linked into `libdovi_bridge.so` when `DOVI_ENABLE_LIBDOVI` is on, as in the
  release config): dolby_vision C API 3.3.2 from dovi_tool `main` between 53c80739cf and d1abe0e27f (bitstream-io
  4.9.0, rustc 1.93.0); exact commit unrecorded.
- FFmpeg in `lib-decoder-ffmpeg-release.aar`: n7.0.2, LGPL build (section below).

## mpv-android-lib-local.aar: FFmpeg 8.1.4 inside mpv-android-lib 0.1.12 (2026-12-23, Spec 221 X2-01)

SHA-256 `9250c3dc9dee0c1ccabffec4da586639dfb91ff255957815564a0eea24b0d443`. The Maven AAR (SHA-256 `bb1a007c545cc7ac3304293ae79866b5361a48449ee7648c4030d5355869effc`) with
only `libavcodec`, `libavdevice`, `libavfilter`, `libavformat`, `libavutil`, `libswresample` and `libswscale` replaced;
every other entry (libmpv, libplayer, libxml2, libc++_shared, classes, assets) is a byte copy. Why: 0.1.12's FFmpeg
(`a7522f3fefa7`, 2026-02-13) has CVE-2026-8461 (out-of-bounds write in the MagicYUV decoder, reachable from a stream)
and five later CVEs in libavcodec. Why not mpv-android-lib 0.2.x: Spec 221 § S0 findings.

- In the build: `app/build.gradle.kts` depends on this file instead of the Maven artifact, so the old libraries are not
  on the classpath. The AAR holds the two shipped ABIs only. An x86 emulator build (`-Pnuvio.genAbi=x86` / `x86_64`)
  takes the unpatched Maven library instead: never ship one, and an x86 check says nothing about these libraries.
- Rebuild: `app/libs/mpv-ffmpeg/build.sh <work dir>` (NDK r29, about 3 GB, 15 minutes). Archives, meson and
  ninja are pinned by SHA-256 (FFmpeg also by its release signature, key `FCF986EA15E6E293A5644F10B4322F04D67658D8`),
  mpv-android and dav1d by git commit; the NDK is the installed r29, not checked. It builds with
  mpv-android v0.1.12's own scripts, flags and mbedTLS 3.6.5 / dav1d `daef3962` / libxml2 2.13.5 pins, repacks, runs the
  check and copies the AAR here.
- Check: `app/libs/mpv-ffmpeg/check.py <AAR or APK> --ndk <NDK dir> --ffmpeg 8.1.4` fails when mpv would not load (a
  library or symbol nothing shipped or in Android API 24 provides), an old FFmpeg library is in the file, mbedTLS lacks its locks, or an FFmpeg library names a home directory. `scripts/release-assets.py` runs it on both release APKs and stops when it fails.
- Why the swap is safe: `a7522f3fefa7` is an ancestor of `n8.1.4`, the library majors are the same, no exported symbol
  is gone, and mpv accepts a newer minor (`check_library_versions`; an older one, or another major, makes it exit). So a
  later FFmpeg 8.1.x fits the same way; 9.x (libavcodec 63) does not.
- mbedTLS is built with `MBEDTLS_THREADING_C` and `MBEDTLS_THREADING_PTHREAD` (0.1.12 has neither): 3.6's TLS 1.3 uses
  process-wide state, and without the locks overlapping HTTPS connections crashed or failed in 10 of 20 desktop runs
  (16 threads, FFmpeg 8.1.4), with them in none of 20. `libavformat.so` exports `mbedtls_mutex_lock` only so that the
  check can see the locks.
- Components against 0.1.12 (`config_components.h` of a control build of `a7522f3fefa7`): decoders, demuxers, encoders
  and filters are the same set. Protocols: the old `hls` handler is gone (removed upstream; HLS plays through the
  demuxer). Added: the LCEVC parser and metadata bitstream filter. The recipe switches off the DTLS protocol and WHIP
  muxer, which 8.1 turns on with mbedTLS.
- Gotcha: libxml2 2.13.5's meson file forces `thread-alloc` on; `libavformat.so` then needs `__xmlFree` /
  `__xmlRealloc`, which the AAR's `libxml2.so` lacks, and mpv cannot load. The recipe turns it off; the check catches it.

## nextlib-mediainfo-local.aar: FFmpeg 6.1.7 and mbedTLS 3.6.8 (2026-12-23, Spec 221 X2-04)

SHA-256 `3f4f98025fef2c4b42ca70de97c5391aa881f8ae34bdc110c40840189d8e6c2a` (previous
`b5e3194c539bba09720b6224c5962ec568096fc73456b50e04c740e736adb6ac`, FFmpeg 6.0 and mbedTLS 3.4.1). Only the two
`jni/<abi>/libmediainfo.so` entries changed.

- Why: it parses untrusted files inside the app, and 6.0 lacks the fixes for CVE-2023-47342 and CVE-2024-36618, -36613,
  -35366 and -36616 (demuxers); mbedTLS 3.4.1 is covered by CVE-2025-27810. MediaExtractor cannot replace it: Spec 221
  § S4 desk check.
- Built on the desktop with the workflow's own mbedTLS and FFmpeg steps (NDK r25c, both sources pinned by SHA-256 in
  the workflow), then the patched module's CMakeLists.txt directly (`RelWithDebInfo`, API 23, `llvm-strip
  --strip-unneeded`) instead of through Gradle; the two `.so` files spliced in with `zip -X`. The previous sources,
  built the same way at the workflow's path, gave the previous `.so` files except the build-id.
- mbedTLS is built with `MBEDTLS_THREADING_C` and `MBEDTLS_THREADING_PTHREAD`, off by default: 3.6's TLS 1.3 uses
  process-wide state, and overlapping probes without them crashed in a desktop test (16 threads; none crashed with them).
- Checked on desktop builds of both versions: the same frame rate for MKV, MP4, TS and AVI cut as the app cuts them
  (Spec 221 § S4 proof), and HTTPS with TLS 1.2 and 1.3.

## Fork modification: lib-exoplayer-release.aar audio classes (2026-10-18)

SHA-256 `a09431c3ff12424f251250ad4ac9cb07948eb6ee69163a949ae6d82fcf34652b` (previous
`b4a9e7052a2d9d06fa164f0232cd9bb714ca8fc77ba7f03a2fb4f951fbf374e7`, from NuvioMedia upstream commit
`b9172d13f`).

The 13 differing classes `DefaultAudioSink` (+ `$Api23`, `$Api31`, `$Configuration`,
`$MediaPositionParameters`, `$OnRoutingChangedListenerApi24`, `$PendingExceptionHolder`,
`$PositionTrackerListener`, `$StreamEventCallbackV29`(+`$1`)), `AudioTrackPositionTracker` and
`AudioTimestampPoller` (+ `$AudioTimestampWrapper`) are byte copies from ysosrs `5d23cce09`'s AAR
(SHA-256 `4c3047e76a9cb64f03c95762a696ad2aba0e200431fefe4d8c5b3803ac409cca`; its own README there
gives the source build): the pre-syncframe drop
resync (halibiram/media #2: a dropped TrueHD chunk re-reads the media-time anchor instead of leaving
audio 13-107 ms ahead) and media3 `bc0652cb54` + `8ca4ef9db0` (clock holds during an underrun; new
timestamp on output-latency change). Every other entry is byte-identical to the previous AAR: the
`VideoFrameReleaseHelper`/`Control` classes stay 1.8.0 (an upstream change there is deferred) and every
`libmedia3_exoplayer_jni.so` stays pre-calloc (deferred likewise). Splice: copy those `classes.jar`
entries over ours, rewriting both zips in place with entry order and timestamps kept.

## Fork modification: lib-exoplayer-release.aar native allocator load (2026-12-25, Spec 228 F47)

SHA-256 `7c651aac34fccd0d0e2b47bf000e3a5c6360166352e3efe36569251307c218bb`, on top of the audio splice above. One class
changed, `androidx/media3/exoplayer/upstream/DefaultAllocatorNative`; its source is
`exoplayer-aar-src/DefaultAllocatorNative.java`: the `d8a9c7f58` file (Apache 2.0) with one change in `loadLibrary()`.

- Why: it set `loadAttempted` before `System.loadLibrary` ended, and `isAvailable()` reads the flag without the lock, so a
  second thread asking during the load was told the library is missing and got no native buffer (null). The flag is now
  set last, in a `finally`; until then every caller waits for the lock.
- Compile: Temurin 21 `javac -source 8 -target 8 -g -bootclasspath <SDK 37 android.jar> -cp <this AAR's classes.jar>:<lib-common
  classes.jar>:<annotation-jvm 1.9.1>`. The unchanged source compiled this way is the shipped class byte for byte.
- Splice: replace that `classes.jar` entry, rewriting both zips with entry order, timestamps, attributes and each
  entry's compression method kept (deflated again, so sizes differ). Checked entry by entry against the previous AAR: 178 AAR entries, only `classes.jar` differs; 891 `classes.jar`
  entries, only this class differs. No `.so` changed. R8 keeps its native methods by name (`app/proguard-rules.pro`), and
  their signatures did not change.

## lib-decoder-ffmpeg-release.aar: provenance and rebuild (2026-10-06)

`jni/*/libffmpegJNI.so` = `ffmpeg-decoder-downmix` source (JNI on the module's NDK 29) linked
against FFmpeg n7.0.2 static libs built with NDK 27.0.12077973 by the configure step in
`.github/workflows/build-ffmpeg-decoder.yml` (its decoder list + the AC-3 encoder; no
`--enable-gpl`/`--enable-nonfree`). Verified 2026-10-06: that step on the signed 7.0.2 release
tarball (the workflow itself clones the git tag) plus the source before the 2026-10-06 port reproduced the previous
`.so` files byte-for-byte except the GNU build-id. `classes.jar` is NOT
the module's: it carries the modified renderer below, which the app needs (`setDeniedTranscodeMimes`).

Rebuild: build FFmpeg with the workflow's configure step (the 2026-10-06 port used the signed release tarball), run
`FFMPEG_SOURCE_DIR=<ffmpeg src> FFMPEG_BUILD_DIR=<root with <abi>/lib*.a> ./gradlew
:ffmpeg-decoder-downmix:assembleRelease`, then replace ONLY the four `jni/<abi>/libffmpegJNI.so`
entries of this AAR with the module AAR's (`zip -X`); never replace the whole AAR (drops the modified renderer).
The ke22 upstream port spliced in the multi-frame output-growth fix this way (AAR SHA-256
`64ae858046b7611cbfd17912cb672463f28603ab738cb973ca0621ba86a0c2a7`).

2026-12-23 (Spec 221 X2-02), the current AAR, SHA-256
`fe6040986b9292c17a188b7d95f5e007d1d2176901dbf6405d94648c864d84a3`: the four `.so` files again, now keeping the AC-3 output rate out
of the decoder's own `sample_rate` ("Transcode to AC-3" of 96 / 192 kHz TrueHD was slow or silent). Signed 7.0.2
tarball (SHA-256 `8646515b638a3ad303e23af6a3587734447cb8fc0a0c064ecdb8e95c4fd8b389`); the JNI linked with the module's
CMakeLists.txt directly (NDK 29, `RelWithDebInfo`, API 24, then `llvm-strip --strip-unneeded`) instead of through
Gradle. The source before the fix, built the same way, gave the previous `.so` files except the build-id.

## Fork modification: lib-decoder-ffmpeg-release.aar (2026-08)

`FfmpegAudioRenderer.class` inside `classes.jar` was rebuilt from the reconstruction
source at `ffmpeg-aar-src/FfmpegAudioRenderer.java` (CFR 0.152 decompilation of the
original class, plus one change: `setDeniedTranscodeMimes` — the AC-3 transcode
decision is now per-MIME, consulting an app-supplied denied set as well as the global
`forceOpticalPassthrough` flag). With the set empty the behaviour is equivalent to the
original. All other AAR entries were byte-identical to the previous AAR at that change (the `.so`
files changed later, the 2026-10-06 port above). The transcode/downmix pipeline is the upstream NuvioTV
developer's work; its native and other Java source is the `ffmpeg-decoder-downmix` module
(an earlier claim that it existed only in this binary was wrong, see the 2026-10-06 section above). The
reconstruction source is provided as corresponding source for the modified class.

Rebuild recipe (JDK 21, CFR 0.152, media3-decoder 1.8.0 sources, android.jar API 34):
compile `ffmpeg-aar-src/FfmpegAudioRenderer.java` with `--release 11 -g` against
{android.jar, lib-common classes.jar, lib-exoplayer classes.jar, this AAR's
classes.jar, media3-decoder 1.8.0 classes, androidx-annotation, guava}; `jar uf` the
resulting class into `classes.jar`; `zip` it back into the AAR.
