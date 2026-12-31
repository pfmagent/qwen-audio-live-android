# AGENTS.md — Qwen Audio Live Android 示例

本文件是本仓库的**唯一操作手册与不变量清单**，面向后续的 AI 编码代理与人类开发者。改协议、日志、传输或测试前先读完本文件；改动后同步更新本文件与 `docs/`。

## 1. 项目是什么

- 独立原生 Android 示例应用：`com.example.qwenaudiolive`，中文界面 + 中文日志；不是千问官方客户端。
- 目标：完整演示 `qwen-audio-4-live` 的能力 —— 全双工语音/字幕、待机、历史、文字、静音、前台函数、Client/Responses 委派、后台函数、独立后台任务、音色克隆、三种传输（WebSocket / WebRTC / AOQ）、实时与历史用量统计与费用估算。
- 技术栈与实现范式全面对齐 `C:\Users\pfm\code\alma\android-native`：Kotlin 2.2 + Jetpack Compose（BOM 2025.07）+ 协程 + 自绘 Magpie 设计 tokens + 单 Activity + 应用级 `AppGraph`/`LiveController` + 手写 `JsonValue` + SharedPreferences/AndroidKeyStore + 应用文件；**无 Hilt / Room / ViewModel / React / WebView / Capacitor**。
- 不复刻 Alma 的配对、聊天、agents、推送、自更新、本地 ASR 等无关模块；不引入 Material 默认紫色风格。
- 明确不做：`qwen-audio-3.1-live`、旧 `/api-ws/v1/realtime`、本地 KWS/NUI 唤醒、图片/视频输入、生产代理/临时 Key 签发、多会话并发、TTS/音色设计。详见 `README.md`。

## 2. 快速命令（Windows PowerShell 或 Git Bash）

在仓库根目录执行：

```powershell
.\gradlew.bat :app:testDebugUnitTest          # JVM 单测（协议/状态/用量/委派/工具/日志/HTTP/WS）
.\gradlew.bat :app:assembleDebug              # debug APK
.\gradlew.bat :app:lintDebug                  # Android Lint
.\gradlew.bat :app:assembleRelease            # R8 + 资源压缩 + arm ABI 过滤
.\gradlew.bat :app:connectedDebugAndroidTest  # 模拟器/真机 UI + WebRTC Offer + AOQ 门控
```

```powershell
# 模拟器（AVD: Alma_API_36，x86_64）。-no-audio 可用于纯文字 WebSocket 冒烟（会自动回退静音帧）
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell pm grant com.example.qwenaudiolive android.permission.RECORD_AUDIO
adb shell am start -n com.example.qwenaudiolive/.MainActivity
adb logcat -d | grep -E "QwenLive\."        # Git Bash；logcat -s 不支持通配符
adb logcat -d | Select-String "QwenLive\."   # PowerShell
adb shell run-as com.example.qwenaudiolive cat files/diagnostics/events.jsonl
```

- 真机/模拟器 AOQ：仅 `arm64-v8a` / `armeabi-v7a` 主 ABI 可用；x86_64 模拟器会被 `Platform.hasArmAbi` 门控禁用，这是预期行为。
- 发布包只保留 arm ABI；debug 包保留全部 ABI 供模拟器运行 WS/WebRTC。
- 首次构建会从 Maven Central 下载 AOQ SDK、stream-webrtc 等；国内网络异常时按本机 Clash 规则处理，不要给 Gradle 设 `HTTP_PROXY`。

## 3. 真实服务联调与密钥规则（强制）

- **API Key 只能由用户在本机输入**（应用“设置 → 会话配置”或“离线演示”无需 Key）。不得写入源码、`gradle.properties`、README、测试夹具、日志、截图或 git。
- 代码里任何日志/事件/导出都必须经过 `support/Redactor.kt`；`Redactor.registerKey(key)` 在 Key 加载/修改时调用。禁止在 `Diag.info` 等调用点手拼 token。
- 若需要自动化真实联调：先获得用户明确同意，再把用户提供的本机 Key 文件读入进程环境或临时文件并注入调试构建；命令中不要 `echo` Key，测试后删除临时文件，并检查 `events.jsonl`/截图无明文。
- 单次真实会话保持短时（数十秒），结束立即 `session.close`；费用按刊例价估算。不要并发多个测试会话（4-live 默认 20 并发，60 RPM）。
- 不要把真实 Key 传给外部服务或粘贴到在线工具；本地模拟优先（`DemoServer`、MockWebServer、假传输）。
- `qwen-audio-4-live` 的北京 / 新加坡 Key 与地域必须匹配；401/403 先怀疑地域不匹配。
- **无麦克风模拟器的真实语音验证（debug-only）**：把 16 kHz 单声道 PCM16LE 原始文件推到 `files/debug-uplink.pcm`（`adb shell "run-as com.example.qwenaudiolive sh -c 'base64 -d > files/debug-uplink.pcm'" < file.b64`，二进制经 base64 避免截断）。Debug 构建的 `WsAudio` 会以 20ms 帧回放该文件后再发静音帧；Release 不读取。验证后删除该文件，并 `adb shell pm clear` 清除 Key/用量/日志。`adb shell input text "$KEY"` 直接输入 116 字符 Key 会丢字符（实测只写入 92 字符）；分块（每 12–16 字符 + 间隔）并用 `config.key_changed` 的 `chars` 校验，或让用户手动输入。

## 4. 代码地图与数据流

```
app/src/main/java/com/example/qwenaudiolive/
  QwenLiveApp.kt          Application：CrashLog → Platform → Diag → AppGraph → 前后台观察
  AppGraph.kt             手写对象图：SettingsStore / UsageRepository / VoiceRepository / VoiceCloneApi / LiveController
  MainActivity.kt         单 Activity；外观主题 + edge-to-edge + AppRoot
  core/protocol/          SessionConfig.kt（AppConfig/预设/历史校验/首包/voice-only）、Outbound.kt（11 客户端事件）、AudioCodec
  core/session/           LiveController.kt（核心状态机/传输/事件路由/关闭/账本）
                          LiveState.kt、TranscriptStore.kt、UsageAccumulator.kt、ErrorMapper.kt、ToolRouter.kt
  core/audio/             WsAudio.kt（16k 采集+静音时钟+24k AudioTrack）、AudioFocus.kt、WavWriter.kt、VoiceWavRecorder.kt
  core/transport/         ControlSocket.kt（OkHttp WS）、WebRtcMedia.kt、AoqMedia.kt、DemoServer.kt、MediaTransport.kt
  core/delegation/        DemoClientTaskRunner.kt（Client 模式操作图 + 本地库存演示任务）
  core/tools/             DemoTools.kt（lookup_stock / get_device_info / get_current_time / calculate + 安全四则运算）
  data/                   SettingsStore/AppConfigCodec、UsageRepository（sessions.jsonl + draft.json）、UsageStats、Pricing、VoiceCloneApi、VoiceRepository
  support/                Platform/Defaults/Keychain、JsonValue/JsonReader、Log/LogStore/Redactor/Diagnostics、SharedState、ByteCount
  service/                LiveCallService.kt（前台通话服务 + 静音/结束通知动作）
  ui/                     theme/ 组件与主题；live/ ConfigSheet+LiveScreen+LabSheet；usage/；voices/；settings/；diag/
  res/                    Android 资源；字体来自 Alma（Inter / JetBrains Mono，OFL）
```

- 状态唯一来源：`LiveController.state: StateFlow<LiveUiState>`。UI 不持有会话状态；旋转/切 Tab 不丢会话（Activity 声明了 configChanges，状态在 `AppGraph`）。
- 所有协议状态变更在 `mainDispatcher`（默认 `Dispatchers.Main.immediate`）上串行发生；socket/WebRTC/AOQ/工具回调通过 `post {}` 进入主线程。音频帧直接走 socket/播放器，不切主线程。
- 纯逻辑（配置、编解码、历史校验、字幕合并、用量、计费、委派、工具、脱敏、诊断包）与 Android 解耦，JVM 可测。
- “单一事实来源”：`core/protocol/SessionConfig.kt`（首包与预设）、`core/protocol/Outbound.kt`（客户端事件）、`core/session/LiveController.kt`（时序/生命周期）、`core/session/ToolRouter.kt`（函数调用）、`data/Pricing.kt`（单价）。

## 5. 协议不变量（改代码前必读）

1. **只支持 `qwen-audio-4-live`**。URL：`wss://{cn-beijing|ap-southeast-1}.maas.qianwenaiapi.com/api-ws/v1/live?model=qwen-audio-4-live`；`Authorization: Bearer`。`session.model` 显式发送 `beta`（或高级选项 `alpha`）；`delegation.type` 必填。
2. **首次 `session.update` 才可带 `input`、`idle_timeout_s`、`wake_policy`**；成功后任何后续 update 都不能带。重连是全新首次配置。`session.updated` 对 RTC/AOQ 可能是部分字段，必须合并。
3. **全部 11 个客户端事件**：`session.update`、`session.input_audio.append`、`mute`、`unmute`、`session.item.create`、`thinking.append`、`instruction.append`、`commentary.append`、`response.item.create`、`response.create`、`session.close`。每个带唯一 `event_id`（≤128）；回执用 `client_event_id` 关联；回执仅表示受理。
4. **历史**：≤128 条、序列化 UTF-8 ≤1 MiB、内容非空；user=`input_text`、assistant=`output_text`。历史不触发回复/工具、不回显。
5. **提示词三态**：省略 / 自定义 / `""` 清空。Client/Responses 自定义前台提示词会替换内置人设 + 委派规则；`none` 模式省略则不加载默认人设。后台提示词同理。
6. **待机**：`idle_timeout_s`(5–60) + `wake_policy` 必须同时给；以 `session.updated` 同时返回两项为启用；服务端可能自动启用（要显示实际值）；不可变。待机期间继续上行音频；静音会阻断唤醒。
7. **静音**：发 `session.input_audio.mute/unmute` → 等 `muted/unmuted` 回执后才更新 UI；WS 确认静音后停止 `append`（继续排空 AudioRecord），RTC 禁用本地音轨，AOQ 关闭音频发送并静音采集；错误则回滚；5 秒无回执自动回滚并记 `audio.mute_timeout`；离线演示同样走回执模拟（`micState=ACTIVE`，可体验静音）。
8. **音色切换**：真实服务实测拒绝会话中修改 `session.voice`（`invalid_value`，要求新开会话）。只有离线演示在 LIVE/PAUSED 时发送 voice-only `session.update` 即时切换；真实传输进行中（含 CONNECTING/CONFIGURING/NEGOTIATING/CLOSING）只把新音色写入设置供下次连接使用，不发送事件、不修改当前 `state.voice`/账本音色。首配完成前绝不发送 voice-only update。
9. **Client 委派**：仅 Client 模式回包。按**本次操作**的 `delegation_id` 回：`created` 启动任务；`update` 把 `target_delegation_id` 指向原操作、回包用 update 自己的 ID；`get` 用 `target_delegation_ids`（空=全部），回包用 get 的 ID；`cancel` 只回 cancel 自己的 ID，全部确认停止才省略 `error`，否则必须带 `{"outcome":"rejected"|"unknown"|"partial"}` + 说明。中间进度用 `thinking.append`，追问用 `instruction.append`（回执名 `instructions.appended`），最终结果用 `commentary.append`。回执不是播报证明。update 的条件解析只看最新 summary/supplements（按最后出现位置取商品/颜色），不得被旧 context 覆盖；DemoServer 中含“帮我查/查一下”的新查询必须新建任务而不是 update。
10. **Responses 委派**：`session.delegation.created` 仅展示，不由 App 回包；`response.event` 内层 `response.completed` 只是一轮，4-live 任务完成看 `task.updated` + `task_status=completed`。自定义函数：`output_item.done` 的 `function_call` → 按 `call_id` 去重 → `response.item.create` 回 `function_call_output`；**自动委派后不发 `response.create`**。`request_user_input` 由平台提供，**绝不声明/执行/回传**；未声明工具返回结构化错误 output，不执行。真实服务 `response.completed.response.output` 常为 `[]`，函数调用只在先前的 `output_item.done` 中到达——判断一轮是否有调用必须合并 `output_item.done` 记录（`sawCallForTask`）。
11. **独立后台任务**：实验室发 `response.item.create` + `response.create`；同一时间只允许一个；无 `session.delegation.created`；`response.completed` 结束该任务；此路径不叠加业务工具（规避文档与 Android 教程冲突）。真实服务会：① 在 `response.event` 外层 `delegation_id` 回显我方 `response.create` 的 `event_id`；② 自动继续后续轮次（并在这些轮中调用已声明的后台函数）；③ 用独立的服务端 `task_*` 发送 `task.updated`（可能在首条 response.event 之前）。App 用 `localResponseCreateIds` 区分本地任务与自动委派，把 `task.updated` 的未知 `delegation_id` 绑定到当前独立任务卡片，所有轮次共用同一张“独立后台任务”卡。函数结果收齐 + 本轮 completed 且本轮确有可执行调用时，`ToolRouter` 才补发一次 `response.create`；纯文本轮 / 仅 `request_user_input` 绝不续推。
12. **前台函数**：`session.event` → `response.output_item.done` 且 `item.type=function_call` → 按 `call_id` 去重 → `session.item.create` 回 `function_call_output`；**不补 `response.create`**。所有模式可用；只执行本会话 `config.frontTools` 声明的工具（未声明返回 `unknown_tool`，与后台工具白名单一致）。
13. **用量**：`session.usage.updated` 是累计快照，**替换不累加**；最终值只来自 `session.closed.usage`；关闭后的快照忽略。后台 Token 仅取 `response.event` 内层 `response.usage`，按 `response.id` 去重后跨轮求和，不并入会话秒数。未收到 `session.closed` 时用最后快照落账并标未确认；`draft.json` 崩溃恢复也标未确认（保留草稿原 `endedAt`，不改为重启时间）。JSON null/空对象/非数值的 `usage` 不算有效用量：不覆盖快照、不当作已确认 0 秒。
14. **关闭**：停止上行 → 发 `session.close`（必带 event_id）→ 最多等 8s `session.closed` 读取最终 usage；若 `error.event_id == close 的 event_id` 用同一 ID 重试一次；超时/断链 → 未确认落账。关闭后不再发事件。凡已发送首包（`updateSent`）或已 configured 的会话（含 NEGOTIATING、`failSession` 媒体失败）都必须走 `session.close` 8s 流程；仅未发首包的 CONNECTING 才可本地强制关闭。致命 `error`（含 `invalid_session_configuration`）立即进入 CLOSING 并停止上行/文本输入，等 `session.closed` 或 8s 超时。
15. **服务端事件**：按 `event_id` 去重（WS + DataChannel / AOQ 数据轨双路）；`session.closed` 对真实传输只信控制 WebSocket；`output_audio.delta` 的 `event_id` 可缺省。未知事件忽略并记录。`error.event_id` 是客户端请求 ID；`error.param` 如 `session.voice`。`session.resumed` 仅在 PAUSED 状态生效。
16. **音频**：WS 上行 16 kHz / 16-bit / mono PCM16LE，20ms=640B，32 B/ms 实时节奏；下行 24 kHz / mono PCM16LE，arrival order；`session.output_audio.interrupted`（仅 Python SDK 提到）防御性清空本地播放缓冲。无麦克风/未授权时 WS 用 20ms 零帧时钟；静音确认后停发（`stopUplink` 导致的 `AudioRecord.read() < 0` 是正常关闭，不得记为麦克风故障）。不要从业外字幕推断播放状态。
17. **字幕**：输入/输出共享 `start_ms` 时间线、可能迟到/重叠；按 `start_ms` 排序，同段按到达顺序拼接；无官方 segment ID，使用 `TranscriptStore` 的区间包含 + 1.2s 间隔策略；单测在 `TranscriptAndUsageTest`。离线演示的 `start_ms` 必须随真实时间推进且相邻回复间隔 >1.2s；用户本地气泡要在 Demo 回复之前入列，避免同步回复造成的乱序。
18. **WebRTC**：Offer 必须同时含 `m=audio(sendrecv)`、`m=video(recvonly)`、`m=application`（`oai-events` DataChannel）；必须等 ICE gathering COMPLETE 且 SDP 含 `a=candidate:` 再发；15 秒未完成直接失败，不得发送不完整 Offer；Answer 只从控制 WS 的 `session.updated.session.transport.sdp` 取；SetRemote 后等 `connected` + DataChannel OPEN 才启用音轨；关闭/释放一律走 `WebRtcEnv.teardown` 单线程；`close()` 唤醒挂起的 gathering 等待。即就绪后 FAILED/CLOSED 或 DISCONNECTED 超过 10 秒也要调用 `errorCallback` 触发优雅关闭。仅支持 `stun:` 服务器（TURN 认证未实现，校验拒绝 `turn:`）。绑定服务端发起的任意 DataChannel。
19. **AOQ**：控制 WS 先发 `session.update{transport:{type:"aoq",aoq:{ws_audio}}}`；从控制 WS 的 `session.updated.session.transport.aoq` 取临时凭证（5 分钟内连接；**绝不落日志/持久化**，`Redactor` 会整块脱敏，Relay endpoint 也注册到 `Redactor`）；映射到 `AoqConnectConfig`；`publishTracks=[Audio,Data]`、`subscribeTracks=[Audio,Data]`；`enableSendMediaStream(Audio,false)→connect→Connected 后 true`；事件仍以控制 WS 为主并订阅 Data track 按 `event_id` 去重；`ws_audio` 的 WS 音频副本只诊断不重复播放；关闭顺序：`session.close` → `session.closed` → 停采集/播放 → `disconnect` → `destroy`。仅 arm 主 ABI。`close()` 与 `startEngine` 之间用 `closed` 复核，关闭后不得继续创建引擎/开麦。
20. **Demo**：`DemoServer` 是本地脚本，不发真实请求、不写用量账本；用于无 Key 浏览全部 UI 状态。UI 必须明确标注“离线演示 / 模拟事件”；用量页演示卡显示“不计费/模拟”。首页“离线演示”快捷入口使用 `connectDemo()` 一次性会话，不覆盖已保存的真实传输配置。

## 6. 日志契约（AI 可分析）

- 输出三路：logcat tag `QwenLive.<cat>`、内存环（1000 条）、JSONL 文件 `files/diagnostics/events.jsonl`（7 天、≤16MB、保留 ≤8MB、启动 gap 标记）。`CrashLog` 首个安装，未捕获异常写 `files/diagnostics/last-crash.txt`，下次启动 `crash.previous` 带入一次但**保留文件**供诊断包导出（`CrashLog.clear()`/清空日志时删除，新崩溃覆盖）。
- **一行一 JSON**：`ts`(ISO UTC)、`t`(单调 ms)、`seq`(进程内单调唯一序号，日志页 LazyColumn/展开状态用它作 key)、`level`、`cat`、`event`(稳定英文编码)、`msg`(**中文**，写入前即脱敏)、`trace`(8 位诊断编号)、`conn`、`sid`、`dur_ms`、可选 IDs（`event_id`/`client_event_id`/`delegation_id`/`target_delegation_id`/`call_id`/`response_id`/`request_event_id`）、`data`、`err`。
- 具体事件编码表见 `docs/logging.md`；新增失败路径必须：写合适 `event` + 中文 `msg` + 关联 ID/`err`，补 `Diagnostics.hints`（如可排查），并加单测。
- 每个连接尝试生成 `trace`，**在 `connect()` 任何预检之前**生成并把 `trace`/`conn` 写入 state 与 `connect.preflight_failed` 日志；错误横幅/失败卡片显示“诊断编号”，日志页支持 `trace` 精确过滤。不要复用旧 trace。
- 协议日志：`proto.tx`/`proto.rx` 每个非音频事件一行，`data.raw` 为脱敏+截断 JSON（≤4000 字符）；音频帧不逐帧写，`audio.*.stats` 聚合。转录/工具文本按 `记录对话文本` 开关截断或仅记长度/哈希；**关闭时任意嵌套深度**的 `instructions/delta/summary/content/text/arguments/output/excerpt/preview` 都只留长度与哈希（`summarizeText` 带 `_summary:true` 标记，`redactValue` 再次脱敏时不嵌套，保持幂等）。日志 `msg` 不得直接拼接用户对话原文（委派/文本日志的原文放 `data` 并经 `Redactor.summarizeText`）。
- 脱敏（写入前统一 `Redactor`）：`Authorization`/Bearer/Key、AOQ 整块凭证（含 Relay endpoint 也注册为 secret）、`sdp` 全文（仅长度/段/candidate 类型计数）、音频 base64、`data:` URI；任何调用点不得绕过。`Diag.write` 对 `msg`/`data`/`err` 统一脱敏，`Diagnostics` 导出前再次脱敏（纵深防御，`_summary` 结构幂等）。`Redactor.registerKey` 只替换上一个 Key，不清空其他已注册凭证（如 AOQ 临时 token）。
- 诊断包（日志页/设置导出）：`summary.md`（中文环境、配置快照无密钥、最近用量、trace、最近 5 条 error 及前后各 20 条、`Diagnostics.hints` 自动建议、AI 分析指引）、`events.jsonl`、`config.json`、`usage.json`、`last-crash.txt`（如有）、`README.txt`。FileProvider authority `${applicationId}.files`。
- 故障速查：401/403→Key/地域；`invalid_session_configuration`→看 `error.param`；无回复→`session.updated` + `audio.start`/`rtc.ready`/`aoq.ready` + `proto.rx`；委派→`delegation.*` + `append.receipt` + `delegation_id` 链；WebRTC 无 Answer→Offer m-lines/candidate；AOQ→`aoq.*`、5 分钟窗口、采样率；用量→`usage.snapshot`/`usage.final`/`usage.unconfirmed`。
- 取日志：应用内“日志与诊断”导出诊断包；debug 构建 `adb logcat -d | grep -E "QwenLive\."`（PowerShell 用 `Select-String "QwenLive\."`；`logcat -s` 不支持通配符）、`adb shell run-as com.example.qwenaudiolive cat files/diagnostics/events.jsonl`。不要把日志交给外部服务；由用户决定是否分享。

## 7. 测试规则

- 纯逻辑（协议、历史、字幕、用量、计费、委派、工具、脱敏、诊断包、音色 API、ControlSocket）必须有 JVM 单测；不依赖真实网络/时钟/Key。当前测试（共 74 项）：
  - `core/SessionConfigTest`：配置/首包/历史/预设（不改待机/后台模型、不改后台单价口径）/11 事件/endpoint（端口范围、STUN-only）/校验。
  - `core/TranscriptAndUsageTest`：字幕合并、用量替换/最终/未确认、JSON null/空 usage 忽略、后台 Token 去重、计算器（含大数不溢出）、工具。
  - `core/DelegationAndToolsTest`：Client 操作图（update/get/cancel/追问/重复/最新条件优先）、ToolRouter（前台/后台/request_user_input/自动 vs 主动/失败/未声明前台工具拒绝/纯文本主动轮不续推）。
  - `data/PricingAndUsageTest`：单价（含新加坡 flash 国际价与 modelRates）/费用/聚合/柱状图/账本与草案恢复（保留 endedAt）。
  - `data/VoiceCloneApiTest`：MockWebServer 的 create/query/delete/poll/校验/错误、WAV、仓库。
  - `support/LoggingAndDiagnosticsTest`：脱敏（嵌套提示词/委派/后台回复、registerKey 保留 AOQ token、幂等）、JSONL（seq 往返）、轮转、诊断包与摘要、提示。
  - `core/transport/ControlSocketTest`：MockWebServer WebSocket 握手/401/坏消息/计数。
  - `core/transport/AoqMappingTest`：AOQ 凭证字段/Relay 映射/缺字段/脱敏。
  - `data.*` 共 74 项，修改后必须全绿。
- 仪器测试（`app/src/androidTest`，共 9 项）：Demo 全流程（对话、Client、Responses 后端工具、**多轮字幕独立分段 + 模拟静音**）、用量页、日志页（含**同事件重复行唯一 seq key 展开**）、**真实 WebRTC Offer**（必须含 audio/video/application/candidate）、AOQ x86 门控。
- 加功能时：先写/改单测或仪器测试；运行 `:app:testDebugUnitTest` 与 `:app:connectedDebugAndroidTest`；改动协议/日志同步 `docs/feature-coverage.md`、`docs/logging.md`。
- 真实服务测试不属于默认 CI；需用户授权 Key，限制时长，遵循第 3 节。AOQ 真机测试需 arm64 设备。

## 8. UI 与文案规范

- **所有用户可见文案、错误说明、日志 `msg`、导出摘要必须是中文**（协议事件名、错误码、字段名保留英文）；新增文案集中写在 Composable/常量里，避免零散英文。
- 使用 `design/Theme.kt` + `design/Type.kt` + `ui/theme/Components.kt`；Magpie 石墨色系、浅/深双主题、Inter/Mono 字体、细线卡片、自绘组件；不要 Material 默认紫色/水波纹。
- 所有 Tab/Sheet 页可用系统返回关闭；`BackHandler` 处理全屏日志页；弹层关闭时保存未保存的 Key。
- 关键交互需 `contentDescription`（如“结束会话”“会话配置”“实验室”“日志与诊断”）供 Compose 测试与无障碍；保持测试可定位。
- 配置修改：连接中仅音色热切换（最小 `session.update`），其他修改提示重连生效；API Key 支持 Keystore 加密或仅本次使用。
- 离线演示必须与真实会话视觉上可区分（“离线演示 · 模拟事件”胶囊/状态），且不计费、不入账本。

## 9. 已知坑（Alma 教训 + 本实现实测/文档差异）

- **session.update 刷新**：文档仅保证 voice 等最小更新；生产实测曾拒绝仅更新 instructions 的刷新。App 将除音色外的配置变更都留到重连；不要在已连接时重发完整首包（含 history/standby 会被整次拒绝）。
- **音频时间线**：纯文字/无麦克风时若不持续上行音频，服务端推理可能不推进；WS 用合成静音帧时钟，静音确认后按 qwen-audio-agent 实测停发（服务端接管静音时间线）。待机时必须继续上行真实音频，静音会阻断唤醒。
- **静音回执**：只在收到 `muted/unmuted` 后切 UI；服务端在待机中可能延迟回执。无匹配的迟到回执不要翻转 UI。
- **Client 委派 ID**：最容易错的是用 `target_delegation_id` 回包；必须用当前 operation 的 `delegation_id`；cancel 失败必须带 `error`，否则服务端会当成成功。`commentary` 作中间状态曾触发 `CONFLICT`；进度只用 `thinking`，追问用 `instruction`。
- **Responses 完成信号**：`response.completed` ≠ 任务完成；4-live 看 `task.updated(task_status=completed)`。`request_user_input` 在 `response.event` 中出现时只能展示，不能执行/回传。
- **打乱/迟到字幕**：不要按到达顺序直接渲染或在用户插话时清缓冲；`output_audio.interrupted` 才清播放队列；播放状态以播放器为准。
- **登录态/文本补充**：真实 4-live 在只有静音帧、没有语音输入时不会因 `session.item.create` 文本单独触发一轮回复（主机探针与 App 均复现）；文字是“通话中补充”，首次语音前 App 隐藏快捷提示词，离线演示才可独立触发。不要把“发文字无回复”误判为发送失败；看 `proto.tx session.item.create` 与是否已有语音轮次。
- **占位音频**：真实服务从 `session.updated` 后即持续下发 RMS=0 的 `session.output_audio.delta`；不能据此点亮“播报中”或计首包延迟。`WsAudio` 过滤 RMS<0.003 的块；首段非静音音频或首段助手字幕才计入首回复延迟。
- **未文档化事件/通道**：真实服务会发 `response.event` 内层 `execution.updated`、`response.completed.response.output=[]`（函数调用仅在先前的 `output_item.done`），以及额外的 `txt` WebRTC DataChannel。忽略未知内层事件、绑定任意 DataChannel、`ToolRouter` 按 `output_item.done` 执行；不要假设函数调用一定出现在 `response.completed.response.output` 里。
- **WebRTC**：`setLocalDescription` 的 onSuccess 早于 ICE 完成，必须等 `COMPLETE`；缺 video/application 会拿不到 Answer；`close/dispose` 在主线程可 ANR（Alma postmortem）；回调在 WebRTC 线程；DataChannel 名可能不只 `oai-events`（实测会开 `txt`），绑定所有。真实服务已实测：Offer 含 host candidates → Answer → CONNECTED → 双 DataChannel → 远端音轨；但 `-no-audio` 模拟器未验证 RTP 语音内容。
- **AOQ**：x86_64 模拟器不能加载 arm 原生库（`Platform.hasArmAbi` 按主 ABI 判断，不看 native bridge 列表）；凭证不进日志；Live flow 与 Realtime 教程在凭据来源/session.update 通道/事件名/开启发送时机/采样率/轨道配置上多处不同，只按 Live 文档；采样率默认 16k/24k Opus 来自 Realtime Android 教程，可在高级设置切 48k/PCM 排查；成功/失败状态与事件路由仍需 arm 真机验证。
- **日志**：`Redactor` 在落盘/展示/导出前统一处理；不要因“方便调试”临时打印原始 payload/Key/AOQ token；音频 base64 永不入日志。诊断包可能含截断对话文本，导出前提醒用户。
- **测试**：`runTest` 中若把长期运行的 `SupervisorJob` 挂在 `TestScope` 上会导致测试结束挂起；使用 `backgroundScope`，且 runner/router 的 `close()` 必须 `scope.cancel()`。
- **Alma 移植**：`Design`/`JsonValue`/`Log` 等从 Alma 移植时保留其线程与 ANR 经验，但不要顺带带回 cleartext/权限/配对逻辑；`allowBackup=false`、`usesCleartextTraffic=false` 必须保持。
- **AOQ/WebRTC 媒体统计**：当前 AOQ 使用 `onStats`（码率/丢包/RTT），WebRTC 仅记录连接状态与远端音轨（未做 `getStats` 汇总）；若要补 WebRTC 统计，放 `WebRtcMedia` 并更新 `docs/feature-coverage.md` 与用量明细说明。
- **真实服务不允许会话中切换音色**：对 `session.update{session:{voice}}` 会返回 `invalid_value`：`'session.voice' cannot be changed ... during a session. Please start a new session.` 因此真实传输进行中只能把选择保存到下次连接（`voice.next_connection`），离线演示才即时切换；不要恢复“已连接时热切真实服务音色”的文案或逻辑。
- **实验室内独立后台任务（真实服务 2026-12-31 实测）**：发 `response.item.create` + `response.create` 后，服务端先以 `delegation_id=task_<server>` 发 `task.updated(running)`（此时尚无 response 事件），随后所有 response 事件外层 `delegation_id` 等于我方 `response.create` 的 `event_id`（`bcreate_*`）；后台模型会**自动调用已声明的后台函数**（`output_item.done` 里 `function_call`，`response.completed.output=[]`），客户端用 `response.item.create` 回 `function_call_output` 后服务端**自动续推**（无需也不应再发 `response.create`）；最后以 `task.updated(completed, task_<server>)` 结束。App 必须把 `task_*` 绑定到当前独立任务，并把多轮归到同一张“独立后台任务”卡片；判断一轮是否有工具调用要合并 `output_item.done` 与 `response.completed.output`。
- **状态/生命周期竞态**：所有 socket 与媒体回调绑定连接 `generation`；重连/关闭时 `prepareJob` 被取消且 `WebRtcMedia.close()` 唤醒 gathering 等待。`failSession`/`disconnect` 在已发首包或 configured 时必须走 `session.close` + 8s 超时，不能直接 `socket.close()`。致命 `error` 立即切到 CLOSING，避免文字输入/结束按钮在等待关闭期间仍可操作。
- **离线演示字幕**：`DemoServer.speak` 的 `start_ms` 必须推进真实时间（`max(lastEnd+1300, elapsedMs)`），用户本地气泡在 Demo 同步回复前入列；否则两轮回复会被 `TranscriptStore` 合并/乱序（仅离线演示，真实服务由服务端时间线决定）。
- **日志细节**：`logcat -s QwenLive.*` 不会匹配任何 tag（`-s` 不支持通配符），用 `adb logcat -d | grep -E "QwenLive\."`；`LogEntry` 必须带唯一 `seq` 作为 LazyColumn key；`CrashLog` 文件保留到清空日志/下次崩溃；`Redactor` 的 `_summary` 标记用于保证二次脱敏幂等。
- **设置与提示**：`快速开始` 预设不得改动待机/历史，`库存 Client` 不得清空后台模型；设置页后台单价显示用 `Pricing.modelRates`（与当前委派模式无关），实际计费仍只在 Responses 模式生效；`.imePadding()` 必须加在 Live/Log/Settings 与 Clone 输入页，键盘弹出时隐藏底部导航。

## 10. 文档与提交

- 改协议/日志/范围/传输/验证状态时同步更新：`AGENTS.md`、`README.md`、`docs/feature-coverage.md`、`docs/logging.md`、`docs/transport-notes.md` 与测试。
- `docs/feature-coverage.md` 是逐项验收表；不要把“已实现/仅单测/仅模拟器/真机未验证”混为一谈，按实际状态填写。
- 提交信息用中文（保留 Conventional Commits 的英文 type/scope），例如 `feat(protocol): 支持 session.output_audio.interrupted 清缓冲`；**不要加 `Co-Authored-By:` 尾注**。
- 不提交：API Key、`local.properties`、`captures/`、日志/诊断包、构建产物、临时 Key 文件。

## 11. 当前验证基线（更新于 2026-12-31，第二轮全量测试与修复后）

- JVM 单测 **74 项**通过；仪器测试 **9 项**通过（Demo 对话/Client/Responses/多轮字幕分段+模拟静音、用量页、日志页与重复键展开、WebRTC Offer 生成、AOQ x86 门控）。
- **真实服务已验证**（北京 `qwen-audio-4-live` beta，详见 `docs/live-verification.md`）：
  - WebSocket：实时语音/字幕/24k 音频、静音 0.03s 回执与停止上行/恢复、关闭与最终 usage；Client 委派（thinking×3 + commentary 播报）；Responses 自动委派 + `calculate`（两轮 2794/152/2946 tokens）；待机 10s → `paused` → 语音 `resumed`；实验室 `session.commentary.append`；登录式 WebRTC 重测（Offer/Answer/ICE/CONNECTED/`oai-events`+`txt`/远端音轨/关闭 16.0s）；**实验室独立后台任务**：真实 `response.item.create` + `response.create` → 后台自动调用 `calculate` → 两轮 2398/2435/2439 tokens（3 次）→ 单张“独立后台任务”卡片已完成（此前拆成两张卡/永久进行中的缺陷已修复并复测）；**会话中切换系统音色被拒**（`invalid_value`）→ 保存为下次连接，重新连接后 `session.updated` 回显新音色 `yunshu`。
  - 音色复刻：URL create → query OK → 新连接使用克隆 `voice_id` → delete。
- 已注入并清除用户 Key：从未打印/入库/落日志；真实联调后执行 `pm clear`（见第 3 节），调试 PCM 已删除。
- 仍未验证：AOQ 真机（需 arm64）、WebRTC RTP 语音内容（模拟器 `-no-audio`）、`request_user_input` 真实触发、非空初始历史、alpha / 仅文字 modalities / 新加坡地域、TURN（未支持）。
