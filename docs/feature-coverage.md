# 功能与协议覆盖矩阵

状态图例：**单测** = JVM 单测；**仪器** = 模拟器仪器测试；**手测** = 模拟器离线演示/本地手动验证；**真联调** = 真实云端服务验证（2026-12-31 两轮：WebSocket/Client/Responses/待机/音色复刻/WebRTC/独立后台任务；详见 `docs/live-verification.md`；AOQ 与部分项明确标注未真机验证）。

## 1. 会话与配置

| 文档能力 | UI 入口 | 实现 | 验证 |
| --- | --- | --- | --- |
| 北京 / 新加坡、`wss://…/api-ws/v1/live?model=qwen-audio-4-live`、Bearer | 会话配置 → 地域、API Key；高级自定义 WSS | `core/protocol/SessionConfig.kt` `Region`/`Endpoints`；`data/SettingsStore.kt`；`support/Platform.kt` Keychain | 单测；**北京真联调通过**（401/Key 地域匹配实测）；新加坡待测 |
| `session.model=beta`（默认）/`alpha`；`delegation.type` 必填；`turn_detection` 省略 | 会话配置 → 模型与音色、委派模式 | `SessionUpdateBuilder.firstUpdate` | 单测；**真联调通过**（`beta`、默认语音+字幕）；`alpha` 待测 |
| `modalities` 语音+字幕 / 仅文字 | 会话配置 → 输出模态 | `AppConfig.outputModalities` | 单测；默认语音+字幕**真联调通过**；仅文字待测 |
| 12 个系统音色（beta）、alpha 提醒 | 音色页 / 配置 → 音色 | `Voices`、`SessionUpdateBuilder`、`LiveController.switchVoice` | 单测；真实会话使用 `zhixia`、`yunshu` 通过；Demo 即时切换晚风通过；真实会话切换保存为“下次连接”通过；alpha 待测 |
| 克隆音色 `voice_id` 可用 | 音色页 → 克隆音色 → 使用 | `VoiceRepository`、`LiveController.switchVoice` | 单测（仓库）；**真联调通过**：URL 克隆 OK → `session.updated` 回显 voice_id → 删除 |
| `instructions` 三态（省略/自定义/`""`）与委派策略提醒 | 配置 → 提示词、预设 | `PromptMode`、`Prompts`、`Presets`、`ConfigSheet` | 单测；Demo 手测 |
| 后台模型/提示词/工具；`request_user_input` 禁声明 | 配置 → Responses 区块 | `SessionUpdateBuilder.delegationObject`、`DemoTools.backendSchemas` | 单测（不含 request_user_input）；**真联调通过**（qwen4-max + calculate） |
| 初始历史 ≤128 条 / ≤1 MiB / 非空 / 内容类型；仅首次；不触发回复 | 配置 → 初始历史（增删/切换角色/从字幕载入） | `HistoryValidator`、`SessionUpdateBuilder`、`ConfigSheet` | 单测；非空历史真联调待做 |
| 待机 `idle_timeout_s` 5–60 + `wake_policy`；仅首次；服务端自动启用；待机继续上行 | 配置 → 待机；主屏“待机中”横幅/标记 | `SessionUpdateBuilder`、`LiveController.onSessionUpdated/onPaused/onResumed` | 单测字段；Demo 手测；**真联调通过**：10s 后 `paused`、语音 ~1.6s `resumed`，活跃 32.4s/待机 3.7s 分项计费 |
| 音色切换（仅 `{voice}`，以 `session.updated` 确认） | 配置/音色页 → 使用 | `Outbound.voiceUpdate`、`LiveController.switchVoice` | **真联调实测**：真实服务拒绝会话中修改 `session.voice`（`invalid_value`，要求新开会话）；App 修复为真实会话进行中只保存为下次连接（`voice.next_connection`，不改当前会话音色/账本），重连后 `session.updated` 回显新音色 `yunshu` 通过；离线演示即时切换（Demo 仪器/手测）；首配前不发 voice-only update |
| 静音/恢复：仅回执后切 UI；确认后停上行；错误回滚；5 秒超时回滚 | 主屏静音按钮、通知栏动作 | `LiveController.toggleMute/onMuteAck/onServerError`；`WsAudio.onMuteAck`；`WebRtcMedia`/`AoqMedia`/`DemoServer` | 单测（Outbound）；**真联调通过**：`mute` → 0.03s `muted`，UI 切“已静音”；恢复同理；离线演示模拟静音通过（仪器/手测） |
| 关闭：`session.close` → 8s `session.closed` → 最终 usage；close 重试；超时未确认；已发首包/媒体失败（含 NEGOTIATING）也走优雅关闭 | 主屏结束按钮、通知栏结束 | `LiveController.disconnect/beginGracefulClose/failSession/onClosed/finalizeSession` | 单测（用量未确认/草案）；Demo 手测；**WebSocket/WebRTC 真联调通过**：最终秒数/费用/后台 Token 落账；修复媒体失败/NEGOTIATING 直接强关缺陷 |

## 2. 客户端事件（11/11）

| 事件 | 触发入口 | 实现 | 验证 |
| --- | --- | --- | --- |
| `session.update`（首次 + voice-only） | 连接；音色切换（仅离线演示即时切换） | `Outbound.sessionUpdate` / `voiceUpdate` | 单测；首次**真联调通过**；voice-only 仅离线演示发送并通过 Demo 验证；真实服务拒绝会话中 voice-only（已改为下次连接生效） |
| `session.input_audio.append` | WS 音频上行/静音帧 | `WsAudio` → `Outbound.inputAudioAppend` | 单测；**真联调通过**（真实语音经 debug PCM 回放识别；静音帧推进时间线） |
| `session.input_audio.mute` | 静音按钮 | `LiveController.toggleMute` | 单测；**真联调通过**（0.03s 收到回执并停发） |
| `session.input_audio.unmute` | 静音按钮恢复 | 同上 | 单测；**真联调通过** |
| `session.item.create`（用户文字） | 输入框、快捷提示词（真实服务首轮后） | `LiveController.sendText` → `Outbound.itemCreateText` | Demo 手测/仪器；**真联调**：静音无语音时文本作为补充不单独触发回复（已写入文案与文档） |
| `session.thinking.append` | Client 演示任务进度 | `DemoClientTaskRunner` → `Outbound.thinkingAppend` | 单测；Demo 手测/仪器；**真联调通过**（3 次进度 + 回执） |
| `session.instruction.append` | Client 演示任务缺商品追问 | `DemoClientTaskRunner` → `Outbound.instructionAppend` | 单测 |
| `session.commentary.append`（结果/用户文本） | Client 任务结果/取消/进度；实验室手动文本 | `DemoClientTaskRunner`、`LiveController.sendCommentaryText`、`LabSheet` | 单测；Demo 手测；**真联调通过**（Client 结果回传 + commentary.appended；前台播报库存结果；实验室手动发送并收到 `commentary.appended`；发送失败不提示已发送） |
| `session.item.create`（前台函数 output） | 前台函数结果 | `ToolRouter.onSessionEvent` → `Outbound.itemCreateFunctionOutput` | 单测；Demo 提示词可手测 |
| `response.item.create`（后台 input / function output） | 实验室独立后台任务；后台函数结果 | `LiveController.startBackendTask`、`ToolRouter.onResponseEvent` | 单测；Demo 仪器；**真联调通过**（calculate function_call_output，后台自动续推） |
| `response.create`（独立后台任务 / 主动函数续推） | 实验室启动后台任务；主动任务函数结果收齐（仅服务端未自动续推时） | `LiveController.startBackendTask`、`ToolRouter.maybeContinue` | 单测（含纯文本轮不续推）；Demo 仪器；**真联调通过**（实验室独立后台任务 3 次：服务端自动调用 `calculate` 并自动续推，客户端仅发一次 `response.create`；纯文本 Demo 主动任务不再重复续推） |
| `session.update` 已有 | 同上 | — | — |
| `session.close` | 结束按钮 | `LiveController.disconnect` → `Outbound.sessionClose` | Demo 手测/仪器；**真联调通过**（WebSocket/WebRTC，最终 usage） |

> 注：文档概览曾写“14 个客户端事件”并混入 `session.delegation.update/get/cancel`；按客户端事件参考，它们是**服务端→客户端**事件（见第 3 节），本实现不主动发送。

## 3. 服务端事件

| 事件 | 处理 | 验证 |
| --- | --- | --- |
| `session.created` | 记录 `session.id`、用量会话号；不在此启动音频 | 单测/ Demo 手测 |
| `session.updated` | 首次：配置生效、待机实际值、延迟、启动媒体/音频；后续：音色确认/部分合并 | 单测；Demo 手测/仪器；**真联调通过**（含待机字段回显、克隆音色回显、WebRTC Answer） |
| `session.paused` / `session.resumed` | 待机状态、继续上行、恢复标记；延迟回执照常处理 | 代码路径；**真联调通过**：10s `paused` → 语音 ~1.6s `resumed` |
| `session.input_audio.muted` / `unmuted` | 校验 `client_event_id` 后切 UI 并停/启上行；无匹配/迟到忽略 | 代码路径；**真联调通过**（静音/恢复） |
| `session.input_transcript.delta` / `session.output_transcript.delta` | `start_ms` 排序、同段拼接、迟到归并、去重由 `event_id`；首包延迟 | 单测；Demo 手测/仪器；**真联调通过**（迟到输入字幕、逐字输出字幕、同段 start_ms=9724 合并） |
| `session.output_audio.delta` | WS 解码→24k AudioTrack；AOQ `ws_audio` 副本仅诊断；RTC 由媒体栈播放 | 单测；**真联调通过**（WS 实际播放；服务端全零占位块已过滤） |
| `session.output_audio.interrupted`（Python SDK 提及，事件表缺失） | WS 清播放队列；AOQ `interruptAudioPlayer`；RTC 记录；UI 标记 | 单测（Redactor/规则）；真联调待做 |
| `session.usage.updated` | 累计快照替换；上下文比例；草稿落盘 | 单测；Demo 手测/仪器；**真联调通过**（活跃/待机累计快照，待机继续上报） |
| `session.closed` | 最终 usage、关闭原因、错误映射、账本落账；只信控制 WS | 单测；Demo 手测/仪器；**真联调通过**（最终秒数/费用/后台 Token 落账） |
| `error` | 中文映射（含 `invalid_value`+`session.voice`）、`param`/`event_id`、静音/音色回滚、close 重试、致命错误立即 CLOSING + 8s 安全超时；连接前预检错误带新 trace | 单测（映射/脱敏）；真联调触发 401 与 `invalid_value`（回滚、中文横幅、trace）；修复后正常路径不再触发 voice 拒绝 |
| `session.delegation.created/update/get/cancel` | Client：操作图与回包；Responses：仅展示/服务端处理；`none`：忽略 | 单测（Client 全部路径）；Demo 手测/仪器；**真联调**：created（Client/Responses）通过，update/get/cancel 仅 Demo/单测 |
| `session.thinking.appended` / `instructions.appended` / `commentary.appended` | 回执仅表示受理；`client_event_id` 关联、`dur_ms`、标记 | 单测；Demo 手测；**真联调通过**（thinking/commentary 回执） |
| `session.event`（前台函数） | 校验 `output_item.done`+`function_call`；`call_id` 去重；执行并回 `session.item.create` | 单测；Demo 手测（前台工具需预设） |
| `response.event` | 内层全局：文本增量、`output_item.done`、`response.completed/failed/incomplete`、`task.updated`（含服务端 `task_*` 绑定到本地独立任务卡）、未知 `execution.updated` 忽略；后台 Token 按 `response.id` 去重；自动/主动函数处理；`output=[]` 时合并 `output_item.done` 判断工具调用 | 单测；Demo 仪器；**真联调通过**（calculate 自动续推、task.updated、两轮 2946 tokens；独立后台任务 3 次两轮 Token 去重、单卡完成） |
| 未知事件 | 记录 `proto.unknown` 与 debug，不崩溃 | 代码路径 |

## 4. 传输

| 传输 | 实现 | 验证状态 |
| --- | --- | --- |
| WebSocket | `ControlSocket` + `WsAudio`：20ms/640B 16k PCM 上行、静音时钟、占位零音频过滤、24k PCM 下行、静音确认停发、打断清队列、收尾释放、连接代次校验、连接创建异常不崩溃 | 单测；**真联调通过**：建连/首配/真实语音字幕与音频/静音/待机/Client/Responses/独立后台任务/关闭/落账；真实麦克风 AEC 与真实设备待测 |
| WebRTC | `WebRtcMedia`：audio sendrecv + video recvonly + `oai-events` DataChannel；等 ICE COMPLETE + candidate（15s 超时即失败）；SDP 经控制 WS；只从控制 WS 取 Answer；connected + DC open 才启用音轨；绑定服务器 `txt` 等任意 DataChannel；单线程 teardown；`close()` 唤醒 gathering 等待；就绪后 FAILED/CLOSED/DISCONNECTED>10s 触发结束；仅 `stun:`（TURN 未支持） | 仪器 Offer 测试通过；**真联调通过**（两轮）：Offer/Answer/ICE/connected/双 DataChannel/远端音轨/关闭/新音色 yunshu；RTP 语音内容与 `getStats` 未验证/未实现 |
| AOQ | `AoqMedia`：控制 WS 先配置 → `session.updated.transport.aoq` 凭证（脱敏，Relay endpoint 也注册 secret）→ 映射 `AoqConnectConfig`（Audio+Data 收发）→ Opus 16k/24k（可切 48k/PCM）→ Connected 后开启发送 → 数据轨事件去重 → `onStats`/路由/错误 → 关闭顺序；`close()`/`startEngine` 竞态复核 | 编译通过；ABI 门控仪器测试通过；**arm 真机与真实凭证/事件路由/采样率待联调** |
| 离线演示 | `DemoServer`：本地脚本模拟 session/委派/工具/待机/用量/静音；不落账；字幕时间线随真实时间推进；新查询不再误判为 update；首页快捷入口不覆盖真实传输配置 | 仪器 4 条 Demo 全流程（含多轮独立分段与模拟静音）+ 手测；用量页演示卡显示“不计费/模拟”，不计入账本 |

## 5. 委派、工具、用量、音色、日志

| 能力 | 实现 | 验证 |
| --- | --- | --- |
| Client 操作图：`created/update/get/cancel`、独立操作 ID、更新链、取消错误语义、追问与补充 | `DemoClientTaskRunner` | 单测覆盖全部路径；Demo 手测/仪器；**真实 created + 进度/结果播报通过**；update/get/cancel 真实路径待测 |
| Responses 自动委派 + 后台函数 + `request_user_input` 抑制 + 完成信号 | `ToolRouter`、`LiveController.onResponseEvent`、`DemoServer` | 单测；Demo 仪器；**真联调通过**（calculate、自动续推、task.updated、Token 去重）；`request_user_input` 真实触发待测 |
| 独立后台任务（`response.item.create` + `response.create`） | `LiveController.startBackendTask`、`ToolRouter` 主动续推、`DemoServer`、`LabSheet` | 单测（主动函数续推/纯文本不续推/未声明工具拒绝）；Demo 仪器；**真联调通过**（3 次：服务端自动调用 `calculate` 并续推，`task_*` 与 `bcreate_*` 归并到单张独立任务卡完成，两轮 Token 去重；同一时间仅一个任务） |
| 前台函数 4 个（库存/设备/时间/计算） + JSON Schema | `DemoTools`、`ToolRouter` | 单测；Demo 预设可手测 |
| 实时用量 / 最终用量 / 未确认 / 上下文比例 / 首包延迟 / 配置延迟 | `UsageAccumulator`、`LiveController` | 单测；Demo 手测/仪器；**真联调通过**（活跃/待机快照、最终 usage、后台 Token、费用、首包/配置延迟） |
| 历史账本、草稿恢复（保留原 endedAt）、周期筛选、柱状图、拆分、明细、费用估算（使用会话开始快照）、北京免费额度参考 | `Pricing`、`UsageStats`、`UsageRepository`、`UsageScreen` | 单测；仪器用量页通过；**真实会话落账 + 页面手测通过**（含后台 Token/费用与活跃/待机拆分，明细与手算一致）；草稿恢复/日期归桶仅单测 |
| 费用：北京/新加坡 4-live 活跃/待机；qwen4-max / qwen3.8-flash 后台预设（新加坡取国际口径）+ 自定义 | `Pricing`、`SettingsScreen` | 单测（含新加坡 flash 1.094/3.427、`modelRates` 与委派模式解耦）；页脚/设置中有免责声明；设置页自定义单价在本页即时反馈 |
| 音色复刻 create/query/delete、URL/字节 data URI、轮询、校验、本地记录、使用/删除（应用级 scope 防切页取消；切换来源停止录音；录音中不可提交） | `VoiceCloneApi`、`VoiceRepository`、`VoicesScreen`、`CloneSheet`、`VoiceWavRecorder`、`AppGraph.scope` | 单测（MockWebServer/校验/WAV/仓库）；**真联调通过**：URL create → query OK → 新连接使用 → delete；录音/文件上传、DEPLOYING 轮询与创建中关闭弹层的真实路径待验证 |
| 中文日志 JSONL（含 `seq` 唯一键）、trace、嵌套脱敏与 `_summary` 幂等、文本开关、轮转、崩溃带入并保留文件、诊断包、日志页、复制/导出 | `Log/LogStore/Redactor/CrashLog/Diagnostics`、`LogScreen`、`DiagnosticsExport` | 单测（74 项中相关用例）；仪器日志页 + 重复事件唯一键展开；手测日志筛选/展开/导出（zip 含 summary/events/config/README，分享面板弹出）；真实日志经检查无 Key/凭证/base64 |
| `AGENTS.md` / README / 本文档 / logging.md / transport-notes.md / live-verification.md | 仓库根与 `docs/` | 已编写；随实现与第二轮修复同步更新 |
| 测试基线 | **74 JVM 单测 + 9 仪器测试 + 两轮真联调** | 全通过（2026-12-31，缺陷修复后回归）；真联调范围与未验证项见 `docs/live-verification.md` |
