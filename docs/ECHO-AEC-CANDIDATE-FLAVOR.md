# Echo AEC 团队候选包（`f8prodm1`）

## 构建

```powershell
.\scripts\assemble-echo-candidate.ps1
.\scripts\verify-f8prodm1-apm-bridge.ps1
```

产物：`talkback-app/build/outputs/apk/f8prodm1/debug/talkback-app-f8prodm1-debug.apk`  
`applicationId=com.talkback.appprod`（与生产同包名，五机可统一安装）。

WebRTC 制品（锁定至本地 Maven，正式 M1 就绪后只换坐标与 SHA 记录）：

`local-maven/io/getstream/stream-webrtc-android/1.3.10-talkback-f8-reverse-m1/`

## 冷启默认（无需 `setprop`）

| 能力 | f8prod | f8prodm1 候选 |
|------|--------|----------------|
| step3 lease 反向参考 | 否（无 lease JNI） | 是 |
| POST 优先送编（150 ms PRE 回退） | 否 | 是 |
| 请求硬件 AEC（ADM） | 是 | **否**（软件 EC 路径） |
| `capture_observe` 全量 APM 窗 | 否 | 否 |
| `D2_TX_PATH_SECOND` 路径计数 | 否 | **是**（区分 POST 持续 vs PRE 维持） |

仍可用 `debug.talkback.*` 在冷启前覆盖（例如紧急 `use_hw_aec=1`）。

启动日志：`phase=ECHO_AEC_CANDIDATE_CONFIG`、`phase=AEC_ADM_CONFIG`。

## 共享 ADM 影响范围（评审必阅）

进程内 **单个** [WebRtcSharedFactory] `JavaAudioDeviceModule`，在首次创建 `PeerConnectionFactory` 时固定 `setUseHardwareAcousticEchoCanceler(...)`。

候选包请求 **关硬件 AEC** 时，凡经该 ADM 的采集均受影响，包括但不限于：

- Profile01 组播会议上行（咕咕声修复路径）
- 1:1 / mesh [RealWebRtcAudioEngine] 语音
- 共用同一 factory 的视频相关 peer 连接（音频 ADM 仍共享）

**通常不走该 ADM 的**：纯本地 PTT / 非 WebRTC 采集链（若实现未挂 ADM）。

五机 P1 验收通过前，**不要把该默认推广到 f8prod 生产 flavor**。

## P1 验收（听感结案）

五台安装同一候选 APK，**不设 prop**，正常开会：

- 包内 `libjingle_peerconnection_so.so` SHA 与 BUILD-RECORD 一致
- `verify-f8prodm1-apm-bridge.ps1` 通过（DEX 桥接非空）
- 日志：`REVERSE_INJECT_STATUS jniAccepted>0`；`D2_TX_PATH_SECOND` 以 `postForward` 为主
- 主观：话后咕咕可接受；双讲 / 重入另测

## 与场测脚本

`gate2a-m04-field-*.ps1` 仍面向 **手工 prop + 冷启** 的 A/B；候选包日常验收 **不必**跑 start 脚本设 prop。