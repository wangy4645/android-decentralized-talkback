# Native libopus vendor (P0 downlink decode)

Downlink decode can use JNI + libopus (`debug.talkback.opus.native_decode=1`). The codec **source tree is not in git**; populate it before any `assembleF8prodm1Debug` that builds native code.

## Vendor (network once)

```powershell
cd D:\workspace\project\talkback\talkback-m03-rejoin-audio
.\scripts\vend-libopus.ps1
# or one-shot build:
.\scripts\assemble-f8prodm1-debug.ps1
```

| Item | Value |
|------|--------|
| Upstream | [xiph/opus](https://github.com/xiph/opus) |
| Pin | tag **`v1.5.2`** (record `git -C third_party/opus rev-parse HEAD` after clone) |
| License | `third_party/opus/COPYING` (BSD-style; read on device ship decisions) |
| CMake entry | `android-board-talkback/src/androidTest/cpp/CMakeLists.txt` → `talkback_opus_jni` |
| ABIs | `arm64-v8a`, `armeabi-v7a` only (M03 + M01) |

Do **not** use `field-logs/**/libopus.a` as a build input.

Gradle remains **offline** (`talkback\.gradle-home`, local Gradle 8.7, `--offline`). Only `vend-libopus.ps1` uses the network.

## APK check

After assemble, confirm inside `talkback-app-f8prodm1-debug.apk`:

- `lib/arm64-v8a/libtalkback_opus_jni.so`
- `lib/armeabi-v7a/libtalkback_opus_jni.so`

## Runtime A/B (same APK)

| `debug.talkback.opus.native_decode` | Backend |
|-------------------------------------|---------|
| `0` or unset | Concentus (default) |
| `1` | Native (`libtalkback_opus_jni.so`); falls back to Concentus if load fails |

Cold start after `setprop`. Per meeting, logcat:

`PROFILE01_SHADOW_RUNTIME phase=OPUS_DECODE_BACKEND ... requested=... actual=... reason=...`

Performance (do not use `A3_MIX_CYCLE` interval as decode speedup):

- `phase=DECODE_BUDGET` — four successful decodes per tick: `fourDecodeUsP*`, `workerCpuUsP*`, `workerWallUsP*`

## Desk gate (before field)

Install the APK, then on **arm64** and **M01 (armeabi-v7a)**:

```bash
adb shell am instrument -w -e class com.talkback.core.conference.runtime.NativeOpusDecoderSeamAndroidTest \
  com.talkback.appprod.test/androidx.test.runner.AndroidJUnitRunner
```

## Five-device field sketch (M03 focus)

Same APK; only toggle M03 downlink backend. Others keep send load identical.

1. **A** — `native_decode=0`, M03 `cmd package compile -m verify -f com.talkback.appprod`, cold start, meet ~same duration.
2. **B** — `native_decode=1`, same verify + cold start.
3. **A′** — `native_decode=0` again.

Record per round: `sessionId`, temperature, `OPUS_DECODE_BACKEND actual`, `DECODE_BUDGET` percentiles, `A3_MIX_CYCLE` ≥30ms rate, M03 listen. M01: one **B** round with rejoin.

Store artifacts under `field-logs/` locally; do not commit `field-logs/` unless the team policy says otherwise.

## armv7 build note

CMake libopus does not compile `celt_pitch_xcorr_arm.s`. **armeabi-v7a** uses float + `OPUS_PRESUME_NEON` (not fixed-point) so the JNI link succeeds and M01 loads the same `.so` name as arm64.