# M01 支持：M1 hybrid 双 ABI 制品

M01（MLD-AL10）仅 `armeabi-v7a`。候选 APK 需要 AAR 内同时包含：

- `jni/arm64-v8a/libjingle_peerconnection_so.so`（已有，SHA `6be4751d…`）
- `jni/armeabi-v7a/libjingle_peerconnection_so.so`（WSL 构建）

## 执行顺序（WSL）

```bash
cd /mnt/d/workspace/project/talkback/talkback/field-logs/webrtc-baseline-b831eb81-20261126
chmod +x 06-build-armv7-f8-reverse-m1.sh 07-merge-m1-dual-abi-aar.sh
# 需已有 arm64 产物：05-build-arm64-f8-reverse-m1.sh 或 out/libwebrtc-arm64-f8-reverse-m1.aar
./06-build-armv7-f8-reverse-m1.sh    # 约 30–90+ 分钟，视缓存而定
./07-merge-m1-dual-abi-aar.sh
```

门禁：`out/f8-reverse-m1-armv7-artifact-gates.txt` 须 `GATE_PASS`（lease JNI + 无 F8_NATIVE）。

## 发布到应用仓库（Windows）

```powershell
cd d:\workspace\project\talkback\talkback-m03-rejoin-audio
.\scripts\publish-m1-dual-abi-to-local-maven.ps1
.\scripts\assemble-echo-candidate.ps1
.\scripts\verify-f8prodm1-apm-bridge.ps1   # 发布后会校验双 ABI
.\scripts\echo-candidate-field-install-capture.ps1
```

`field-logs\M1-DUAL-ABI-PUBLISH.txt` 记录 v7a SHA。

## Gradle（已改）

`f8prodm1` 的 `abiFilters` = `arm64-v8a` + `armeabi-v7a`；`extractStep3WebrtcJni` 打包 `jni/**`。

## 注意

- **不能**用生产 f8-fix1 的 v7a `.so` 凑数：无 lease JNI，M01 仍无法消回声。
- arm64 与 v7a 须同一 WebRTC 树 @ 同一 HEAD（`b831eb81`）分别编出再合并。