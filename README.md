# Qwen Audio Live — 原生 Android 全功能示例

面向 **Qwen-Audio-4-Live**（千问实时语音，`qwen-audio-4-live`）的独立原生 Android 示例应用：全双工语音与字幕、三种委派模式、前后台函数、待机/唤醒、初始历史、音色复刻、WebSocket / WebRTC / AOQ 三种传输，以及完整的本地用量统计与 AI 可分析诊断日志。

> 非千问官方客户端。技术栈与工程范式全面参考 [Alma](https://github.com/yetone/alma) 的 `android-native` 实现（Kotlin 2.2 + Jetpack Compose + 自绘 Magpie 设计 + 应用级状态 + OkHttp/WebRTC + 手写 JSON + Keystore），不使用 React/WebView/Capacitor。协议以 [Qwen-Audio-Live 官方文档](https://platform.qianwenai.com/docs/developer-guides/speech/qwen-audio-live) 为准（整理日期 2026-12-31）。

## 功能一览

- **对话**：中文界面；全双工 16 kHz PCM 上行 / 24 kHz PCM 下行；实时用户/助手字幕按 `start_ms` 排序并合并迟到片段；语音波形/电平；文字消息；快捷演示提示词；麦克风静音（等待服务端回执后生效，5 秒无回执自动回滚；离线演示同样支持模拟静音）；服务端待机与恢复；回复打断清缓冲；错误横幅含错误码与**诊断编号（trace）**。
- **会话配置**：北京 / 新加坡；`qwen-audio-4-live`（`beta`，高级可选 `alpha`）；输出模态（语音+字幕 / 仅文字）；12 个系统音色 + 克隆音色；提示词三态（服务默认/自定义/清空）；`none` / `client` / `responses` 三种委派；前台/后台工具选择与 JSON Schema 预览；待机 5–60 秒与阈值；初始历史 ≤128 条 / ≤1 MiB；四个一键预设（快速开始 / 前台工具 / 库存 Client / 计算器 Responses）；高级 WSS/STUN/AOQ 采样率与 `ws_audio`。
- **委派与工具**：
  - Client 模式：完整操作图（`created/update/get/cancel`，每个操作自己的 `delegation_id`、更新链、取消错误语义、追问与补充），内置本地库存演示任务（进度、改条件、查询、取消）。
  - Responses 模式：`qwen4-max` 后台模型 + `calculate` / `lookup_stock` 后台函数；`request_user_input` 仅展示不执行；`task.updated completed` 完成信号；自动委派函数不补 `response.create`。
  - 独立后台任务：`response.item.create` + `response.create`（实验室）；同一时间仅一个独立任务；真实服务会回显 `response.create` 的 `event_id` 作为 `delegation_id` 并自动续推，同时以服务端 `task_*` 发出 `task.updated`——客户端把所有轮次与 `task.updated` 归并到同一张“独立后台任务”卡片；服务端未自动续推时，工具结果收齐后仅补发一次 `response.create`。
  - 前台函数：`lookup_stock` / `get_device_info` / `get_current_time` / `calculate`（安全四则运算），仅执行本会话声明的工具，`session.event` → `session.item.create`。
- **传输**：WebSocket（默认、完整验证路径）、WebRTC（audio sendrecv + recvonly video + `oai-events` DataChannel，等待 ICE gathering，控制 WS 交换 SDP；仅支持 `stun:` 服务器，TURN 认证暂未支持；媒体就绪后 FAILED/断链超过 10 秒会自动结束并落账）、AOQ（控制 WS 取临时凭证 → AOQ SDK，自适 16k/24k 或 48k/PCM 排查）；**离线演示**无需 Key 浏览全部 UI（不计费、不入账本，首页快捷入口不覆盖已保存的真实传输配置）。AOQ 需 arm 真机。
- **音色复刻**：录音（16 kHz WAV，建议 10–20s、最长 60s）、选择 WAV/MP3/M4A（≤10MB）、或粘贴 HTTPS URL；`create_voice` → 每秒 `query_voice` 最多 30 次 → `OK/DEPLOYING/UNDEPLOYED`；本地保存 voice_id；使用/继续查询/删除；同地域使用提示。**真实服务实测不允许在会话中修改 `session.voice`**（`invalid_value`）：真实会话进行中切换音色会保存为“下次连接”使用的音色并保持当前会话音色不变；离线演示可即时切换。
- **用量统计**：实时快照（活跃/待机/总时长、会话费用、后台 Token 与费用、上下文比例、首包/配置延迟、连接质量）；关闭后以 `session.closed.usage` 最终值落账（未收到则标记未确认）；本地账本 + 草稿崩溃恢复；今日/7 天/30 天/全部；费用/时长/Token 柱状图；按传输/委派模式/音色拆分；会话明细；北京 36,000 秒免费额度本机参考；后台单价预设与自定义。
- **日志与 AI 诊断**：中文摘要 + 稳定英文编码 + 一行一 JSON；`trace` 贯穿；协议 TX/RX 全记录（音频聚合）；统一脱敏（Key/Bearer/AOQ 凭证/SDP/音频 base64）；文本记录开关；7 天/16MB 轮转；崩溃带入；内存日志页（过滤/展开/复制/自定义时间范围）；一键导出诊断包（`summary.md` + `events.jsonl` + 配置/用量/崩溃 + AI 阅读指引）。
- **工程与测试**：74 JVM 单测、9 项 Compose/WebRTC 仪器测试、MockWebServer 的 WebSocket 与音色 API 测试、Demo 全流程测试（含多轮字幕与模拟静音）、离线演示、`AGENTS.md` 操作手册。

## 截图

| 首页 | Client 委派（Demo） | 用量 | 音色 |
| --- | --- | --- | --- |
| ![首页](docs/screenshots/landing.png) | ![Client 委派](docs/screenshots/client-task.png) | ![用量](docs/screenshots/usage.png) | ![音色](docs/screenshots/voices.png) |

> 首页 / Client 委派 / 音色截图为离线演示模式（模拟事件，无真实语音）；用量截图为本地示例账本（非真实账单）。真实连接与云端字幕/语音需填写 API Key。

## 快速开始

环境：JDK 17+（本机也支持 JDK 21）、Android SDK Platform 36 / Build-Tools 36、Android 8.0+（minSdk 28）设备或模拟器；AOQ 需 `arm64-v8a`/`armeabi-v7a` 真机，其他传输可在 x86_64 模拟器运行。

```powershell
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell pm grant com.example.qwenaudiolive android.permission.RECORD_AUDIO
adb shell am start -n com.example.qwenaudiolive/.MainActivity
```

1. 首页点“配置”→ 选择地域/传输 → 在 API Key 填写与地域匹配的 Key → “保存 Key”（默认用 AndroidKeyStore AES-GCM 加密；可关闭“加密保存到本机”仅本次使用）。
2. 点“开始对话”；对麦克风权限选择允许（WebSocket 在拒绝时自动进入仅文字 + 静音帧模式）。
3. 没有 Key 时：配置里选“离线演示”，或直接点首页“离线演示”（一次性演示，不覆盖已保存的真实传输配置）；可体验基础对话、Client 委派、Responses 后台计算、待机测试、模拟静音与音色切换等（模拟事件、无真实语音、不计入账本）。
4. 语音克隆：底部“音色”→“克隆新音色”；可选录音、文件或 URL（默认填入官方示例 URL）；完成后在“我的克隆音色”点“使用”。
5. 用量：底部“用量”；只有真实传输的会话会记账；离线演示不计入。
6. 日志：顶栏虫形图标或“设置 → 查看日志”；错误横幅中的“诊断编号”可直接跳到按 trace 过滤的日志页。

### API Key 安全说明

- 本示例为便于本地联调，允许用户自行输入 Key；生产应用**不应**把长期 Key 打进 APK，应通过服务端代理或临时凭证访问。
- Key 默认由 AndroidKeyStore AES-256-GCM 加密保存在本机 SharedPreferences（`allowBackup=false`）；`usesCleartextTraffic=false`，仅允许 `wss://` 与 `https://`。
- Key、`Authorization`、AOQ 临时凭证（sid/token/指纹/Relay 地址/workspace hash）、SDP 全文、音频 base64 永不写入日志/诊断包；`记录对话文本` 默认开启（仅本地、截断），可在设置关闭。
- 真实联调请使用短会话并在结束时立即“结束”；费用按刊例价估算。

## 用量与计费口径

- **qwen-audio-4-live 会话时长**（人民币/秒，2026-12-31 文档）：
  - 北京：活跃 ¥0.003，待机 ¥0.0015；免费额度 36,000 秒（90 天，以平台为准）。
  - 新加坡：活跃 ¥0.004740，待机 ¥0.002370；无新用户免费额度。
  - `seconds = active_seconds + paused_seconds`；待机从 `session.paused` 计到 `session.resumed` 或关闭。静音/不发音频不等于待机。
- **后台 Responses 模型 Token**（单独计费，不计入会话秒数）：
  - `qwen4-max`：北京输入 ¥10 / 输出 ¥30；新加坡输入 ¥10.938 / 输出 ¥32.813（每百万 Token）。
  - `qwen3.8-flash`：北京输入 ¥0.8 / 输出 ¥2.7；新加坡（国际口径）输入 ¥1.094 / 输出 ¥3.427（每百万 Token）。
  - 其他模型需要在“设置 → 计费与单价”自定义单价，否则只统计 Token、费用按 0。
- 所有费用都是**本地刊例价估算**，不含免费额度、缓存折扣、Batch 折扣、汇率或最终账单四舍五入；以千问控制台账单为准。北京 36,000 秒免费额度卡片仅为按本机记录估算，不能用于对账。

## 日志与诊断（给后续 AI 分析）

- 日志契约、字段、全部事件编码、脱敏规则、诊断包内容与故障速查表：[docs/logging.md](docs/logging.md)。
- 给 AI 编码代理的操作手册与协议不变量：[AGENTS.md](AGENTS.md)（`CLAUDE.md` 指向它）。
- 取日志：应用内“日志与诊断”导出 zip；debug 构建：

```powershell
adb logcat -d | Select-String "QwenLive\."        # PowerShell（logcat -s 不支持通配符）
adb logcat -d | grep -E "QwenLive\."              # Git Bash
adb shell run-as com.example.qwenaudiolive cat files/diagnostics/events.jsonl
```

`summary.md` 会带环境、脱敏配置、最近用量、trace、最近错误前后各 20 条事件和自动排查建议；`events.jsonl` 可直接交给 AI 按 `trace`/`event` 过滤。用户主动导出前请留意其中可能包含截断的对话文本。

## 架构

```
QwenLiveApp → CrashLog → Platform → Diag → AppGraph
AppGraph → SettingsStore / UsageRepository / VoiceRepository / VoiceCloneApi / LiveController
LiveController (StateFlow<LiveUiState>) → LiveScreen / UsageScreen / VoicesScreen / SettingsScreen / LogScreen
                 ├─ ControlSocket (OkHttp WS)
                 ├─ WsAudio (16k AudioRecord → 静音时钟 → 24k AudioTrack) / WebRtcMedia / AoqMedia / DemoServer
                 ├─ TranscriptStore / UsageAccumulator / DemoClientTaskRunner / ToolRouter
                 └─ UsageRepository (sessions.jsonl + draft.json) / Diag (JSONL + Diagnostics)
```

- 单 Activity + 应用级 `AppGraph`（无 Hilt/Room/ViewModel）；状态与会话不绑在 Composable，切 Tab/旋转不丢会话；Compose 自绘主题与组件。
- 纯逻辑与 Android 解耦：`core/protocol`、`core/session`（reducer/累加器/路由）、`data/Pricing|UsageStats`、`support/Redactor|Diagnostics` 均可在 JVM 单测。
- 更多实现细节与传输取舍：[docs/transport-notes.md](docs/transport-notes.md)；逐项功能/事件覆盖：[docs/feature-coverage.md](docs/feature-coverage.md)。
- 与 Alma 的对齐：同版本 Gradle/AGP/Kotlin/Compose；移植 `JsonValue`/`Keychain`/`Defaults`/`Theme`/`IosFont`/`SharedState`；沿用 Alma 的日志/崩溃/导出与自绘柱状图思路；借鉴 `MicTap`、`VoicePlayback` 音频焦点、`BrowserRTC`/`RtcLink` 的 WebRTC 生命周期、`ThreadSocket`/`DoubaoASR` 的 OkHttp 生命周期。不复制 Alma 的配对/聊天/agents/推送/自更新/本地 ASR。

## 测试与验证

```powershell
.\gradlew.bat :app:testDebugUnitTest          # JVM 单测
.\gradlew.bat :app:lintDebug                  # Lint
.\gradlew.bat :app:assembleRelease            # Release（R8/资源压缩）
.\gradlew.bat :app:connectedDebugAndroidTest  # 需运行模拟器（如 Alma_API_36）
```

已执行的验证（2026-12-31，含缺陷修复后的全量回归）：
- **JVM 单测 74 项全部通过**：协议/首包/历史/预设/11 客户端事件、字幕合并、用量与费用、Client 操作图、ToolRouter（前台/后台/`request_user_input`/主动续推/未声明工具拒绝/纯文本轮不续推）、音色克隆 API（MockWebServer）、ControlSocket（MockWebServer WebSocket）、AOQ 凭证映射、脱敏（嵌套提示词/委派摘要/后台回复在关闭文本记录后均不落明文、幂等重脱敏）、JSONL/轮转/诊断包。
- **仪器测试 9 项全部通过**：离线演示全流程（基础对话、Client 委派、Responses 自动委派+`calculate`、多轮字幕独立分段与模拟静音）、用量页、日志页（含同毫秒重复事件唯一键展开）、真实 WebRTC Offer（audio/video/application/ICE candidate）、AOQ x86 门控。
- **真实服务已联调验证**（详见 [docs/live-verification.md](docs/live-verification.md)）：北京 `qwen-audio-4-live`（`beta`）WebSocket 实时语音/字幕/音频/静音/恢复/关闭与最终用量；**Client 委派**真实任务与结果播报；**Responses 自动委派 + `calculate` 后台工具**及后台 Token 用量；**服务端待机 → 语音唤醒 → 活跃/待机分项计费**；**实验室独立后台任务**（`response.item.create` + `response.create` → 后台自动调用 `calculate` → 单张“独立后台任务”卡片完成，两轮 Token 按 `response.id` 去重）；**会话中切换系统音色被服务端拒绝**（`invalid_value, param=session.voice`）→ 已改为保存为下次连接音色并在下次连接生效；**WebRTC**（重测）Offer/Answer/ICE/PeerConnection CONNECTED/DataChannel `oai-events`+`txt`/远端音轨/关闭；音色复刻 URL create → query OK → 新连接 `session.voice` 使用 → delete。
- **仍待真机/补充验证**：AOQ（无 arm64 设备，仅编译/AAR 映射/ABI 门控单测）；WebRTC 通过 RTP 发送真实语音并验证识别/播报（模拟器 `-no-audio`，仅验证到媒体连接与音轨）；`request_user_input` 的真实触发；非空历史消息；alpha / 仅文字 modalities / 新加坡地域；TURN（暂未支持）。详见 `docs/live-verification.md` 与 `docs/feature-coverage.md`。

## 已知限制

- 仅 `qwen-audio-4-live`；不支持 `qwen-audio-3.1-live`/旧 `/realtime`。
- 无本地唤醒词/NUI（服务端待机已覆盖语音唤醒）；无图片/视频输入或图像生成；无多会话并发、TTS、音色设计。
- WebRTC 未做 `getStats` 汇总，移动网络 NAT 严格时可能需 STUN（仅支持 `stun:`，TURN 认证暂未支持）；文档默认仅 host candidates；ICE gathering 15 秒未完成会终止协商并中文报错。已真实验证信令/ICE/连接/双 DataChannel/远端音轨/关闭，但 RTP 上的真实语音内容尚未验证；媒体就绪后 FAILED 或断链超过 10 秒会自动结束会话并落账。
- 真实服务会在就绪后持续下发全零占位音频，且文字消息在无语音时是“补充”而非独立触发（离线演示除外）；App 已按实测过滤占位音频并调整文案。
- AOQ 未真机验证（见上）；默认采样率 16k/24k 来自 Realtime 教程，可在高级设置切 48k/PCM；`ws_audio=true` 仅诊断不播放。
- 音色克隆上传的音频由服务端审核；UI 只做基础大小/时长/类型校验；文件格式异常（如非 16-bit WAV）可能被服务端拒绝。
- 文本记录开关默认开启（仅本地）；如需更严格隐私请在设置关闭，并在分享诊断包前检查内容。
- `alpha` 模型仅实验入口；12 音色/待机等能力以 `beta` 文档为准。
- 计费与免费额度为 2026-12-31 文档整理，平台可能随时调整。

## 参考与许可

- 官方文档：[Qwen-Audio-Live](https://platform.qianwenai.com/docs/developer-guides/speech/qwen-audio-live) · [客户端事件](https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/client-events) · [服务端事件](https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/server-events) · [WebSocket](https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/websocket-access) · [WebRTC](https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/webrtc-access) · [AOQ](https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/aoq-access) · [音色复刻](https://platform.qianwenai.com/docs/developer-guides/speech/voice-cloning) · [计费](https://platform.qianwenai.com/docs/developer-guides/getting-started/model-prices)
- 实现参考：[Alma android-native](https://github.com/yetone/alma)、[qwen-audio-agent](https://github.com/QwenAudio/qwen-audio-agent)（协议边界实测经验）；AOQ Android SDK `com.alibaba.aoq:aoq-client-sdk:1.4.2`；WebRTC `io.getstream:stream-webrtc-android:1.3.10`。
- 字体：Inter、JetBrains Mono（OFL），从 Alma 的 `android-native/app/src/main/res/font` 复用；见各自字体许可。
- 本项目为示例代码，不附带任何 Key 或官方背书；使用云端服务请遵守千问平台条款与计费规则。
