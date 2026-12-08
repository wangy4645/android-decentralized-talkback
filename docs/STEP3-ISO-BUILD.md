# step3 隔离包（`com.talkback.appprod.step3iso`）

与生产 `f8prod` 共用 **main @ origin/main** 会议/Java 逻辑，仅 WebRTC 原生制品与反向注入路径不同。

## 构建（离线）

```powershell
$env:GRADLE_USER_HOME = "d:\workspace\project\talkback\talkback\.gradle-home"
& "C:\Users\happy\.gradle\manual-gradle-8.7\gradle-8.7\bin\gradle.bat" --offline -p "d:\workspace\project\talkback\talkback-m03-rejoin-audio" :talkback-app:assembleStep3isoDebug
```

生产默认变体：`assembleF8prodDebug`（`applicationId=com.talkback.appprod`）。

**f8prodm1 + Native 下行 Opus（P0）：** 先 `.\scripts\vend-libopus.ps1` 或 `.\scripts\assemble-f8prodm1-debug.ps1`，详见 [native-opus-vendor.md](native-opus-vendor.md)。

## 差异摘要

| 项 | f8prod | step3iso |
|----|--------|----------|
| WebRTC | `1.3.10-talkback-f8-fix1` | `1.3.10-talkback-f8-reverse-m1`（M1 hybrid，见 `field-logs/.../M1-BUILD-RECORD.txt`） |
| applicationId | `com.talkback.appprod` | `com.talkback.appprod.step3iso` |
| ABI | 全平台 | arm64-v8a |
| TalkbackApm Java 壳 | `src/f8prod/java/org/webrtc` | AAR 内 |
| 入站 PCM | `WebRtcAudioTrackSinkCompat` | 同上（step3 无 `AudioTrackSink` class） |
| 反向注入 | 会前 `submitPlayoutPcm` | `AudioTrack.write` 后 lease 分帧 |
| 观测 `capture_observe` | fail-open | fail-open（`PostApmPcmDispatcher` / `CapturePcmAbDiagnostic`） |

APK 输出：`talkback-app/build/outputs/apk/step3iso/debug/`.