# libmpv JNI bridge (rebuilt)

`app/src/main/jniLibs/<abi>/libplayer.so` replaces the `libplayer.so` inside `dev.jdtech.mpv:libmpv:1.1.0`.
Everything else from that AAR (libmpv, FFmpeg, libc++_shared and the Kotlin `MPVLib` class) is used unchanged.

## Why

Upstream's bridge writes mpv's log messages to logcat in every build, release included, so logcat receives lines
such as `[cplayer:v] Opening http://host/live/<user>/<pass>/<id>.ts`: provider usernames, passwords and tokens.
In 1.0.0 this went through `ALOGV` with `#define DEBUG 1`; in 1.1.0 `event.cpp` calls `__android_log_print`
for every message directly, no longer behind `DEBUG`. `MPVLib.requestLogMessages` (new in 1.1.0) only sets the
level mpv sends, and messages the app needs (`Opening …`, errors) carry URLs at every level, so it cannot fix this.

## The changes (the only ones to the upstream sources)

- `src/log.h`: `DEBUG 0` (commented in place). No event name or debug line is printed by the bridge.
- `src/event.cpp`: the per-message `__android_log_print` call in the `MPV_EVENT_LOG_MESSAGE` case is removed
  (commented in place).

mpv's messages still reach `MPVLib.LogObserver`, where the app keeps errors and real failures and redacts them with
`SensitiveText` before they are logged, stored or shown. The `ALOGE` lines (property names and mpv error strings
only, no values) are unchanged.

Upstream 1.1.0 also delivers `MPV_EVENT_END_FILE` through `eventEndFile(reason, error)` instead of `event(int)`;
`OwnTVPlayer` overrides `eventEndFile` and runs its existing END_FILE handling from there.

## Sources

- `src/`: `libmpv/src/main/cpp` of https://github.com/jarnedemeulemeester/libmpv-android at tag `v1.1.0`
  (commit `85a24450`), MIT, see `LICENSE`.
- `include/mpv/`: mpv 0.42.0 client API headers (ISC, notice in each header), the mpv version the AAR uses.
- `include/libavcodec/jni.h`: FFmpeg 9.0.2 (LGPL-2.1-or-later, notice in the header), declarations only;
  unchanged from 8.1.

## Rebuilding

Needs Android NDK `30.0.16248370` (the version upstream used for 1.1.0) and the published AAR from the Gradle cache:

```
python third_party/mpv-bridge/build.py --ndk <sdk>/ndk/30.0.16248370 --aar <gradle cache>/libmpv-1.1.0.aar
python third_party/mpv-bridge/build.py --ndk ... --aar ... --check   # verifies the committed libraries
```

The build is deterministic: `--check` rebuilds into a temporary directory and compares byte for byte.
All four ABIs the AAR carries are rebuilt (arm64-v8a, armeabi-v7a, x86, x86_64), so none can fall back to
upstream's copy. The libraries export the same 17 `Java_dev_jdtech_mpv_MPVLib_*` functions as upstream's 1.1.0
copy and link the same libraries (libmpv, libavcodec, liblog, libc++_shared, libm, libdl, libc).

## Guards

- `packaging.jniLibs.pickFirsts` packages the project's copy, and `verifyMpvBridge` (`app/build.gradle.kts`)
  fails the build if any packaged `libplayer.so` differs from the one in `src/main/jniLibs`.
- `MpvBridgeTest` fails if the per-message log format returns or an entry point goes missing.

When upgrading `libmpv`, rebuild the bridge from the new tag's sources and re-check that upstream still logs
messages itself; drop this override only once upstream no longer writes mpv messages to logcat.
