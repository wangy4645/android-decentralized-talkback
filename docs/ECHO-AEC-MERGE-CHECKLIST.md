# 咕咕声 / AEC 合流改造清单

> 场测收尾：2026-12-04，`field-logs/m5-test-20261204-092120/` 已停采并拉全量；M04 `PROP_RESTORED.txt` 已恢复日常 `setprop`（**下次冷启 App 才生效**）。

## 根因（已钉死，信号级）

| Arm | `use_hw_aec` | APM 强窗平均衰减 (IN−OUT) | 听感 |
|-----|--------------|---------------------------|------|
| A | 1 | ≈ −3.15 dB（近似直通+AGC） | 有咕咕 |
| B | 0 | ≈ +18.5 dB（峰值 40+ dB） | 明显改善/无咕咕 |

机制：组播 `AudioTrack` 不在 HW AEC 参考域；`use_hw_aec=1` 时 WebRTC 软件 EC 通常不工作；缺反向参考 + POST 送编时上行带出喇叭回声。

数据来源：`field-logs/m1-accept-a-m04-gate2a-20261203-172224` vs `173306` 的 `D2_APM_CAPTURE` 配对分析（各 199 窗）。

---

## P0 — 制品与合流（不再做单机听感 AB）

- [x] **团队候选包应用层**（`f8prodm1`）：`ECHO_AEC_TEAM_CANDIDATE` 默认 POST mux + 关 HW AEC + lite `D2_TX_PATH_SECOND`；`capture_observe` 仅诊断。见 `docs/ECHO-AEC-CANDIDATE-FLAVOR.md`。
- [ ] **M1 hybrid AAR（含 M01 v7a）**：`docs/M1-ARMEABI-V7A-BUILD.md` — WSL `06`+`07`，`publish-m1-dual-abi-to-local-maven.ps1`；arm64 SHA 不变，v7a 记入 `M1-DUAL-ABI-PUBLISH.txt`。
- [ ] **M1 hybrid AAR（arm64 已有）**：`M1-NATIVE-MERGE-BRIEF.md`；门禁 reverse-lease + `OnApmOutput`，禁 F8_NATIVE/pnsrd。
- [ ] **Native 可观测**：应用 audio options 后打一条 `apmEchoCancellerEnabled`（`GetConfig().echo_canceller.enabled`），与 `AEC_ADM_CONFIG` 同 PID。
- [ ] **去实验脚手架**：P1 后 `step3iso`/`f8prod` 双轨收敛；`f8prod` 仍默认旧行为直至五机验收决策。
- [ ] **Desk/CI**：`assemble-echo-candidate.ps1` + `verify-f8prodm1-apm-bridge.ps1`；lease desk 门禁；离线 Gradle 规则不变。

## P1 — 结案验收（唯一值得再做的场测）

- [ ] 五台 **同一 APK**，**无手工 setprop**。
- [ ] 客观：每台 `POST_APM` 30s PASS；强信号窗 `APM_IN−APM_OUT` 常态 >15 dB；`REVERSE jniAccepted>0`。
- [ ] 主观：轮流发言，话后无咕咕；记录大音量外放/双讲残留（若有）。

## P2 — 独立 issue（勿与 AEC 混 PR）

- [ ] 切流 `terminal`/退会重入后 M04 卡在 `ANCHOR_ACTIVE`、反向不注入（`REPLACEMENT_CUTOVER_RC1`）。
- [ ] M04 `force-stop` 后 UI 无法回原会（`NO_ACCEPTED_GROUP_SESSION` / late peer reinvite）。

## 归档索引

| 目录 | 内容 |
|------|------|
| `m5-test-20261204-092120` | 五机 round1 + clean B；`ROUND1_RESULT.txt`、`CLEAN_B_QUIET_CHECK.txt`、`PROP_RESTORED.txt` |
| `m1-accept-a-m04-gate2a-20261203-173306` | Arm B + `ARM_B_HEARING_EVIDENCE.txt` |
| `m1-accept-a-m04-gate2a-20261203-172224` | Arm A + SEND_PATH PASS |