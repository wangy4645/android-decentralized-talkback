# M02 发声 / M04 返流 — 硬件 vs 软件 AEC 对照（Phase 1）

## 目标

确认 **谁在消回声**：`setUseHardwareAcousticEchoCanceler` 与 WebRTC `apm echo_canceller.enabled` 的运行组合，对 **M04 返回流里话后尾音/咕咕** 的影响。

## 前置（已具备）

- apmbridge APK、`POST` 送编路径已验证（Gate 2a PASS）。
- `debug.talkback.d2.post_apm_mux=1` 仅在对照期间需要；听感段结束恢复。

## Java 实验开关（冷启有效）

| Prop | 默认 | 含义 |
|------|------|------|
| `debug.talkback.aec.use_hw_aec` | `1` | ADM `setUseHardwareAcousticEchoCanceler(true)` |
| `debug.talkback.aec.use_hw_aec` | `0` | 请求软件 EC 路径（WebRTC 通常不再因 HW 成功而关 `echo_canceller`） |

**必须在 force-stop 冷启前 setprop**；shared factory 只建一次。

## 日志判读（Phase 1，无需新 AAR）

1. **`AEC_ADM_CONFIG`**（`MEETING_MEDIA_SHADOW`）：`requestedUseHwAec`、`platformBuiltInAecAvailable`
2. **`WebRtcVoiceEngine` / `webrtc`**（需日志 filter 放宽）：`Disabling EC since built-in EC will be used instead`
3. 仍缺 **`apmEchoCancellerEnabled`** → Phase 2 JNI（见下）

## 场测步骤（M02 单源）

1. **Arm A（基线）**：M04 `use_hw_aec=1`，冷启，进会；M04 **无人说话**，外放+上行开。
2. M02 另一房间说 **固定短词**（如「一二三四五」×3），**M02 听 M04 单源流**，记录话后是否带延迟重复/咕咕。
3. **Arm B（对照）**：M04 `use_hw_aec=0`，冷启，同音量/同路由/同样 POST mux；M02 重复。
4. 归档：谁在说话、谁判听、**返回流是否 M04 单源**、两臂听感差异。

## Phase 2（需 M1 AAR 增量）

在 native 应用 audio options 后暴露：

- `TalkbackApmDiagnostics.getEchoCancellerEnabled()` ← `apm->GetConfig().echo_canceller.enabled`
- 可选：`lastBuiltInAecEnableResult`

与 `AEC_ADM_CONFIG` 同一 PID/epoch 关联。

## 分叉

| 观测 | 工程动作 |
|------|----------|
| A 中软件 EC 关 + M02 听 M04 尾音重；B 中软件 EC 开 + 尾音明显减弱 | 生产策略：关 HW AEC 走软件 + 已验证 reverse lease |
| B 软件 EC 开但尾音不变 | 查参考时序/ERLE/非 AEC 伪影（编码、PLC） |
| 听感在 **M04 自听** 而非 M02 听 M04 | 转查其他终端 AEC，非本实验目标 |

## 脚本辅助

```powershell
# Arm A  prep（仅 M04）
adb -s 192.168.31.151:5555 shell setprop debug.talkback.aec.use_hw_aec 1
adb -s 192.168.31.151:5555 shell am force-stop com.talkback.appprod

# Arm B
adb -s 192.168.31.151:5555 shell setprop debug.talkback.aec.use_hw_aec 0
adb -s 192.168.31.151:5555 shell am force-stop com.talkback.appprod
```

Capture：在现有 `echo-m04-pickup-field-start-run.ps1` 中增加 filter `WebRtcVoiceEngine:V`，或临时 `logcat *:S WebRtcVoiceEngine:V MEETING_MEDIA_SHADOW:V Talkback:V`。