# Gate 2a — POST 送编字段短测判据（评审修订 2026-12-03）

## 问题陈述

**目标会议中，M04 能否持续以 POST 作为唯一转发输入，同时保持完整的编码输出？**

- 不等于：仅 `jniAccepted` 增长（Gate 1 / 参考边）。
- 不等于：两条日志都出现 `txPath=POST_APM`（见 telemetry 局限）。
- 不等于：决定长期开启 `debug.talkback.d2.post_apm_mux` 为生产默认。

## Telemetry 局限（判读时必须写进记录）

| 现象 | 含义 |
|------|------|
| `D2_S2_ENCODE_SECOND.txPath` | 取自进程级 `D2TxPathTelemetry.lastForwardedPath`，**非逐帧标签** |
| `D2_TX_PATH_SECOND.lastPath` | 同上；与同秒 `postForward`/`preForward` **不是独立证据** |
| `postForward`/`preForward` | **按 session 的 wall-second 桶**；应看连续多秒窗口，非单次单调 |
| `mux=0` + `capture_observe=1` | 观测路径可统一记 PRE，与 `resolveProductionMicFrameSource()` 在 `txProcessingEnabled` 时的实际源可不一致 |
| 401 条 `PRE_APM` | 与默认配置一致；**不是** 401 次独立 PCM 来源验证 |

## 150 ms mux  caveat

- `shouldPreferPostApm()` 只表示「最近 150 ms 内收到过合格 POST 块」。
- 候选块仅校验格式（48k/16/mono、`frames>0`），**不保证 20 ms 编码节拍的连续覆盖**。
- 可能出现 `postForward>0`、`preForward=0`、`lastPath=POST_APM`，但远端断续或零碎 POST。

## POST 缺席时的失败归因（首次 Gate 2a 不要求改包）

- `PostApmPcmDispatcher.setDeliveryEnabled` 经 `runCatching`，失败无日志。
- `APM_OUT` / `postFormatReject=0` 可能表示：delivery 未开、无 native 回调、或无采集处理；零输入时 reject 亦为 0。
- **不得**在无 `APM_OUT` 时直接推断 capture lease 问题。

## 实验入口（专用，不改通用 start 默认）

1. 冷启前：`debug.talkback.d2.post_apm_mux=1`，`debug.talkback.d2.capture_observe=1`。
2. 归档 `getprop` 原值；测后恢复并记录。
3. **冷启**（force-stop）以使 `TalkbackApp.onCreate` 读取 mux。
4. 划定窗口：**新 PID + 实际媒体 sessionId + 人工时间标记**。
5. APK：与 Gate 1 同构建时用 SHA-256 核准（非仅 versionName）。

## 发送端通过（SEND_PATH_PASS）

在**同一会话**内选取 **≥30 s 稳定窗**（避开入会/退会首尾 30 s），**逐秒**检查 `D2_TX_PATH_SECOND` 与 `D2_S2_ENCODE_SECOND`：

| 检查项 | 通过条件 |
|--------|----------|
| mux | `muxEnabled=true` 每秒成立 |
| 转发选路 | `postForward` 每秒 > 0；`preForward=0`；`postFormatReject=0` |
| 编码节拍 | `D2_S2_ENCODE_SECOND.frameCount` 接近本机构建基线（上轮 M04 约 **50 帧/秒**）；无持续下跌或长时间缺口 |
| 一致性（弱） | 同秒 `lastPath=POST_APM` 且 `txPath=POST_APM`；**不单独作为通过依据** |

辅助（非充分）：`APM_OUT_TAP_STATUS` 中 `nativeCallbacks`/`sinkDeliveries` 在窗内增长；`suppressedPre` 可与 POST 主导一致。

**失败分叉**

- POST 计数不稳或 `preForward>0` → 查 mux / POST 供帧 / 150 ms 回退。
- POST 看似正确但 `frameCount` 下跌 → 优先 POST 供帧与回退，而非 lease。
- 无 `APM_OUT`、post/pre 均为 0 → delivery / native 回调 / 采集处理（见上），不先归因为 lease。

## 听感入口（仅 SEND_PATH_PASS 之后）

1. **远端一台**确认：同一媒体 session 正在收/放 M04 真实帧（非仅 M04 自听）。
2. 条件分设：
   - **A**：M04 人员不说话（≠ 关上行）。
   - **B**：M04 单讲。
   - **C**：双讲。
3. 可选独立实验：**M04 关闭媒体上行** 与 A 分开记录。
4. 记录：谁说、谁听、重复音节/咕咕时间点。

## 与 Gate 2（已完成）的关系

- Gate 2 产品结论保留：**远端仍听得到咕咕；听感未通过**。
- Gate 2 日志：`2ee756fe-…`，`muxEnabled=false`，编码观测 PRE 主导。
- 软件 AEC 对远端听感的评价 **待 Gate 2a SEND_PATH_PASS 后的听感窗**。

## 产出物

- `RUN.txt`：prop 前后值、冷启 PID、sessionId、SHA-256。
- `SEND_PATH_START.txt`：人工标记后的首个完整 `epochSecond`（固定 30 秒窗，禁止事后挑段）。
- `SEND_PATH.txt`：逐秒 `OK` / `FAIL` / `MISSING_DATA`；`INSUFFICIENT_EVIDENCE` 当任一秒缺数据。
- `GATE2A_HEARING.txt`（可选）：仅 SEND_PATH_PASS 且远端确认收 M04 帧后填写。

## 脚本（不改通用 m1 start 默认）

| 脚本 | 用途 |
|------|------|
| `scripts/gate2a-m04-field-start-run.ps1` | `post_apm_mux=1` + `capture_observe=1`，归档 PROP，冷启，可选 `-SkipInstall` |
| `scripts/gate2a-m04-mark-send-path-start.ps1` | 写入 `SEND_PATH_START_epochSecond` |
| `scripts/gate2a-m04-field-stop-run.ps1` | 拉日志 + 生成 `SEND_PATH.txt` |
| `scripts/gate2a-score-send-path.ps1` | 可单独离线打分 |

**离线反例**：`field-logs/.../gate2-listen.../SEND_PATH_OFFLINE_ANTITEST.txt`（`muxEnabled=false` 应 `SEND_PATH_FAIL`）。

## 现场负责人确认（一句话）

> 请确认 M04 可以短暂离会并冷启的时间窗；本轮只验证发送路径，已装 APK 指纹匹配就跳过安装，重新进会稳定后标记起点，连续采满 30 个完整秒；只有 `SEND_PATH_PASS` 且远端确认收到 M04 真实音频帧，才继续听感测试。

## 现场收尾

- **听感段**：若 stop 已结束 logcat 采集，听感须**单独记录**会话 UUID、起止时间、判听人；不得与 SEND_PATH 窗混用同一 `LogDir` 结论。
- **属性恢复**：`debug.talkback.d2.post_apm_mux` / `capture_observe` 在**听感段结束后**再恢复（`-RestoreProps`）；若 `SEND_PATH` 未通过，stop 后即可恢复，不必等听感。