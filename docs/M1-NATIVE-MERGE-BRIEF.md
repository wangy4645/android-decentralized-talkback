# M1 原生合流立项简报（f8-fix1 基线 + reverse/APM 双向闭环）

> 核对日期：2026-12-03。与架构 review、`field-logs/webrtc-baseline-b831eb81-20261126` 制品记录对齐。

## 1. f8-fix1 源码与构建是否齐全？

| 项 | 状态 | 说明 |
|----|------|------|
| **生产 AAR（手机在跑）** | ✅ 本仓库 | `talkback-m03-rejoin-audio/libs/talkback-production-stream-webrtc-android.aar` |
| **arm64 `.so` SHA256** | `f0ffd6fb8890281134663f24283b630df303236aa4d8cbacdc9f6501af272d6f` | 与 BUILD-RECORD 一致 |
| **WSL 脏树 @ b831eb81** | ✅ 本机可达 | `/root/webrtc_local/src`，HEAD `b831eb816e` |
| **授权语义 diff** | ✅ 已归档 | `inputs/tracked.diff`、`adr0057-f8-fix1-production-artifact-integration.md` |
| **Step2/3 接线记录** | ✅ | `STEP2-RECORD.txt`、`STEP3-RECORD.txt`、`STEP3-LEASE-APK-RECORD.txt` |

**结论**：M1 **可以一次最小语义合流**，不必先“猜”补丁；缺的是 **产出新 hybrid AAR + 五机短验收**，不是从零找树。

## 2. 三份 `.so` 分工（制品对照）

| 制品 | SHA256 (arm64) | 能力 |
|------|----------------|------|
| **production f8-fix1** | `f0ffd6fb…` | ICE 物化 + `AudioTrackSink`；**无** reverse lease JNI |
| **step2 closed-loop** | `3998edab…` | `InjectMulticast*` + `RegisterSharedAudioProcessing` + `OnApmOutputPcm16Frame` |
| **step3-lease** | `2a7229f7…` | step3 owner + **`nativeInjectPcm16WithLease`** / lease id（场测曾 501/501 accept） |

**字符串/JNI 快扫（本机 2026-12-03）**

- f8：有 `nativeInjectPcm16`、`nativeSetEnabled`；**无** `WithLease` / `GetActiveReverseLeaseId`
- step3：有 `WithLease` + `GetActiveReverseLeaseId`
- 两者均无导出符号表（strip 后 `llvm-nm` 无符号）；以 **JNI 名 + STEP 记录 + 场测** 为准

**生产 `Δaccepted=0`**：Java `injectJni=ok` 与 f8 仅有 3 参 JNI、且 **step2 C++ 未链入 f0ffd6fb** 一致 → **native 拒帧是预期**，不是应用层回归。

## 3. WSL 脏树现状（M1 起点）

- `audio/BUILD.gn` 已含 `talkback_apm_reverse_feed.cc`
- JNI 已引用 `InjectMulticastReversePcmInterleavedForLease`
- `stun_port.cc` 有候选同网补丁（须按 **ADR F8 全部门控** 审核，避免 step3 现场 `NO_SUPPLEMENT` 类问题）
- **禁止**合入：`f8_native_trace.*`、`pnsrd_instrumentation.*`（ADR 禁止列表）

## 4. M1 交付定义（DoD）

1. **构建**：自 WSL 脏树产出 **hybrid AAR**（建议坐标 `1.3.10-talkback-f8-reverse-m1` 或 bump）
2. **符号/字符串门禁**：含 Step2 链路 + Step3 lease JNI + `OnApmOutput` 接线；**不含** F8_NATIVE / pnsrd 调查串
3. **保留 f8 媒体**：`AudioTrackSink`、生产级 `stun_port` 语义（ADR 条文）
4. **应用侧**：`talkback-m03-rejoin-audio` 已有 `step3iso` flavor + `f8prod`；M1 仅换 Maven 坐标做旁路 APK
5. **验收 A**（单台/五机短测）：`dAccepted>0`、退会重入 stale lease、`APM_OUT` 回调、`post_apm_mux=1` 时 `POST_APM` 主导
6. **验收 B**（听感，单独立项）：`POST_APM` 送编 + 分房单讲，咕咕可重复减弱；**不**用验收 A 失败推断听感失败

## 5. 建议下一步（执行序）

```text
① WSL：audit stun_port vs ADR f8 全语义；必要时从 production-only 补丁分叉，再叠 step2+step3 源
② WSL：按 STEP2+tracked.diff 确认 GN 全链进 libjingle_peerconnection_so（含 reverse_feed + pcm_tap）
③ 产出 hybrid AAR → talkback-m03 local-maven + sha256 记入 BUILD-RECORD 续篇
④ assembleStep3isoDebug（或新 flavor f8reversem1）— M04 仍可用 f8prod 开会
⑤ 短场测：仅第 1 关 jniAccepted；听感另开验收 B
```

## 6. 风险

- **双 AEC**：硬件 AEC + 软件 APM；验收 B 预留关 HW AEC 对照
- **PRE vs POST**：`D2ConferenceMicFrameSource` stale 150ms；无稳定 `APM_OUT` 时开 mux 会回退 PRE
- **无 WSL 构建环境**：本机已有 `/root/webrtc_local/src`；换机需用 `inputs/key-sources-sha256.txt` 复现脏树