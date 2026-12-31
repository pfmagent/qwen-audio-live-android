# 日志与诊断契约（AI 可分析）

本应用的日志为**中文摘要 + 稳定英文事件编码 + 一行一 JSON**，用于人工阅读与 AI 自动分析定位问题。所有落盘、界面展示、复制与导出前都会经过 `support/Redactor.kt`。

## 1. 输出位置

| 位置 | 说明 |
| --- | --- |
| logcat | `adb logcat -d \| grep -E "QwenLive\."`（PowerShell 用 `Select-String "QwenLive\."`；`logcat -s` 不支持通配符），tag 为 `QwenLive.<cat>`，内容为中文 `msg` |
| 内存环 | 最近 1000 条，日志页每 2 秒刷新 |
| JSONL | `files/diagnostics/events.jsonl`，保留 7 天；≤16MB 触发裁剪到约 8MB；启动写入 `app.relaunch` gap 标记 |
| 崩溃 | `files/diagnostics/last-crash.txt`（未捕获异常）；下次启动以 `crash.previous` 带入一次但保留文件供导出，清空日志或新崩溃时删除/覆盖 |
| 诊断包 | `cache/share/qwen-live-diag-<yyyyMMdd-HHmmss>.zip`，经 FileProvider 分享 |

Debug 构建可在电脑上直接取日志：

```powershell
adb logcat -d | Select-String "QwenLive\."   # PowerShell
adb logcat -d | grep -E "QwenLive\."         # Git Bash
adb shell run-as com.example.qwenaudiolive cat files/diagnostics/events.jsonl
```

Release 构建使用应用内“日志与诊断 → 导出诊断包”。

## 2. JSONL 字段

```json
{"ts":"2026-12-31T07:12:03.412Z","t":1832451,"seq":142,"level":"info","cat":"session","event":"session.updated","msg":"会话配置已生效：voice=zhixia，待机=关闭","trace":"a1b2c3d4","conn":"9f3c...","sid":"sess_demo","dur_ms":265,"event_id":"evt_x","data":{"delegation":"none","model":"beta"},"err":null}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `ts` | string | ISO-8601 UTC 时间 |
| `t` | number | 进程内单调毫秒（`SystemClock.elapsedRealtime` 或 `nanoTime`） |
| `seq` | number | 进程内单调唯一序号；日志页 LazyColumn 与展开状态以 `毫秒时间-seq` 为唯一 key，避免同毫秒重复事件冲突 |
| `level` | string | `debug` / `info` / `warn` / `error`；默认只写 INFO+，设置开启 DEBUG 后含调试事件 |
| `cat` | string | `app` `config` `session` `proto` `ws` `rtc` `aoq` `audio` `delegation` `tool` `usage` `voice` `demo` `service` `media` `test` |
| `event` | string | 稳定英文事件编码（见第 5 节）；分析脚本应依赖它，而不是中文 `msg` |
| `msg` | string | **中文**可读摘要；已脱敏并截断 |
| `trace` | string? | 每次连接尝试的 8 位诊断编号；贯穿该次连接所有日志；错误横幅/失败卡片显示 |
| `conn` | string? | 本地连接 ID |
| `sid` | string? | 服务端业务 `session.id`（不是 AOQ 的 `sid`；后者永不记录） |
| `dur_ms` | number? | 耗时（如配置延迟、工具执行、回执耗时） |
| `event_id` | string? | 请求/服务端事件 ID |
| `client_event_id` | string? | 请求回执关联 ID |
| `delegation_id` | string? | 当前（或新建）委派操作 ID |
| `target_delegation_id` | string? | update/get/cancel 指向的目标操作 ID |
| `call_id` | string? | 函数调用 ID |
| `response_id` | string? | Responses 内层 response ID |
| `request_event_id` | string? | 服务端 `error.event_id`（出错的客户端请求 ID）或回执关联 |
| `data` | object? | 脱敏后的结构化细节（`proto.*` 的 `data.raw` 为原始事件脱敏截断） |
| `err` | object? | `{type, code, param, message, request_event_id, stack?}` |

## 3. 协议级日志

- 每个非音频协议事件写一行：
  - 发送：`cat=proto`, `event=proto.tx`, `msg="发送协议事件 <type>"`, `data={type, raw}`；
  - 接收：`cat=proto`, `event=proto.rx`, `msg="收到协议事件 <type>"`, `data={type, raw}`；
  - `duplicate` 事件不重复入日志；双路重复只写一条 debug `proto.duplicate`（默认不可见）。
- `data.raw` 经过 `Redactor.redactEvent`：AOQ 凭证整块替换为 `{"_redacted":"AOQ 临时凭证已脱敏"}`；`sdp` 变为 `{_redacted:"sdp",chars,lines,sections,candidates}`；音频 base64 变为 `{omitted:"base64 音频",base64_chars,pcm_bytes}`；文本按开关截断；超 4000 字符变为 `{_truncated:true,type,chars,preview}`。
- 音频帧不逐帧记日志；`WsAudio`/`AoqMedia` 聚合为 `audio.stats`、`aoq.stats`（DEBUG）与界面 `AudioStats`。

## 4. 诊断编号（trace）

- 每次点“连接”在**任何预检之前**由 `Diag.newTrace()` 生成 8 位十六进制编号，写入 `LiveUiState.trace` 与 `connect.preflight_failed` 日志；预检失败（缺 Key、非法 WSS/端口、AOQ 不支持等）也能按该 trace 过滤到日志。
- 界面错误横幅、失败卡片、状态栏胶囊显示“诊断编号 xxxxxxxx”；点击进入日志页并按 trace 过滤。
- 分析问题时：**先按 trace 过滤 `events.jsonl`，再按时间顺序阅读**。

## 5. 主要事件编码

### 生命周期与连接

`app.start` `app.foreground` `app.background` `app.relaunch` `graph.ready` `crash.previous`
`config.load_failed` `config.preset` `config.reset` `config.key_changed` `config.key_store_failed` `config.key_store_clear_failed` `config.warnings`
`connect.start` `connect.busy` `connect.preflight_failed` `connect.failed_preflight` `connect.failed` `connect.prepare_failed`
`ws.connect` `ws.connect_failed` `ws.open` `ws.closing` `ws.closed` `ws.closed_unexpected` `ws.failure` `ws.send_no_socket` `ws.send_failed` `ws.bad_json` `ws.bad_binary`
`session.created` `session.updated` `session.updated.timeout` `session.updated.partial` `session.ready` `session.paused` `session.resumed` `session.resumed_ignored` `session.closed` `session.failed` `server.error` `event.handle_failed`
`close.start` `close.timeout` `close.force` `close.retry` `close.ignored_media_path`

### 音频、WebRTC、AOQ

`audio.start` `audio.stop` `audio.silence_clock` `audio.mic_fallback` `audio.mute_request` `audio.mute_ack` `audio.mute_stale_ack` `audio.mute_mismatch` `audio.mute_timeout` `audio.interrupted` `audio.queue_full` `audio.player_init_failed` `audio.stats` `audio.focus_lost` `audio.focus_regained` `audio.focus_failed` `session.audio.interrupted`
`voice.switch_request` `voice.switch_ok` `voice.switch_mismatch` `voice.switch_timeout` `voice.next_connection`
`rtc.prepare` `rtc.ice_gathering` `rtc.ice_timeout` `rtc.offer` `rtc.answer` `rtc.answer_applied` `rtc.answer_failed` `rtc.media_timeout` `rtc.connection` `rtc.failed` `rtc.dc_bind` `rtc.dc_state` `rtc.dc_remote` `rtc.dc_bad_message` `rtc.remote_track` `rtc.ready` `rtc.mute_ack` `rtc.interrupted` `rtc.uplink_stopped` `rtc.close`
`aoq.credentials` `aoq.connect` `aoq.start_failed` `aoq.connect_timeout` `aoq.connection` `aoq.ready` `aoq.failed_status` `aoq.error` `aoq.warning` `aoq.stats` `aoq.route` `aoq.audio_interrupted` `aoq.focus` `aoq.data_bad_json` `aoq.mute_ack` `aoq.mute_failed` `aoq.interrupted` `aoq.uplink_stopped` `aoq.close`
`media.error`

### 字幕、文字、委派、工具、后台任务

`transcript.delta`(debug) `text.sent` `text.send_failed` `text.commentary_sent` `text.commentary_send_failed` `append.receipt`
`delegation.received` `delegation.created` `delegation.duplicate` `delegation.update` `delegation.update.unknown` `delegation.get` `delegation.ask_user` `delegation.progress` `delegation.result` `delegation.cancelled` `delegation.cancel_reply` `delegation.failed` `delegation.send_failed`
`delegation.responses_created` `delegation.responses_event` `delegation.ignored_none`
`tool.front.received` `tool.front.result` `tool.backend.received` `tool.backend.result` `tool.backend.platform` `tool.backend.continue`
`backend.proactive_start` `backend.proactive_timeout` `backend.task_created` `backend.task_completed` `backend.response_completed` `backend.failed` `backend.incomplete` `backend.unknown_event`

### 用量、音色、Demo、服务

`usage.snapshot` `usage.final` `usage.unconfirmed` `usage.none` `usage.persist_failed`
`voice.record_start` `voice.record_too_short` `voice.record_stop` `voice.record_save_failed` `voice.record_cancel`
`voice.create_voice.request|ok|failed|transport` `voice.query_voice.*` `voice.delete_voice.*` `voice.refresh_done` `voice.deleted`
`demo.ready` `demo.paused` `demo.resumed` `demo.closed`
`service.start` `service.start_failed` `service.stop` `service.stop_action` `service.mute_action` `service.destroy` `service.stale_start` `service.observe_failed`

## 6. 脱敏规则（写入前统一执行）

- 敏感 Key：`authorization` `api_key` `apikey` `api-key` `x-api-key` `access_token` `refresh_token` `token` `password` `secret` `aoqTokenForClient` `clientRelayCertFingerprint` `clientRelayEndpoints` `workspaceIdHash` `certFingerprint`。
- 已注册密钥（`Redactor.registerKey` / `addSecret`）在任意文本中替换为 `«已脱敏»`；`registerKey` 只替换上一个 Key 与其 `Bearer` 形式，不清除其他已注册凭证（如 AOQ 临时 token/Relay 地址）；`Bearer <token>`、`sk-…`、`data:audio/...;base64,...` 同替换。
- AOQ：`transport.aoq`/`aoq` 整块替换为 `{_redacted:"AOQ 临时凭证已脱敏"}`；`sid`、Relay 地址、指纹、workspace hash、token 都不落盘（解析后同时注册为文本替换 secret）。
- WebRTC：`sdp` 仅保留长度、行数、m-line 段名、candidate 类型计数（host/srflx/relay/prflx），不保留 IP/密码。
- 音频：`audio` 与 `session.output_audio.delta.delta` 仅保留 base64 长度与 PCM 字节估算；`session.input_audio.append` 不逐帧记。
- 文本：`记录对话文本` 默认开启（仅本地）：字幕/工具参数/输出/提示词/委派摘要在**任意嵌套深度**都按 200/500/1000 字符截断并带 `_summary:true` 标记；关闭后改为 `{_summary:true, chars, sha256_8, text:"<未记录文本>"}`。无论开关，Key 与凭证永不出现。`Diag.write` 写入前对 `msg` 也做 `Redactor.redactText`，日志 `msg` 不得拼接用户对话原文（原文只放 `data` 并由 `summarizeText` 处理）。
- 诊断包导出前再次对全部条目执行 `Redactor.redactValue`（纵深防御）；`_summary` 对象只重新脱敏其 `text`，不会叠加嵌套。

## 7. 诊断包内容

`qwen-live-diag-<yyyyMMdd-HHmmss>.zip`：

| 文件 | 内容 |
| --- | --- |
| `summary.md` | 中文摘要：环境/ABI/AOQ 可用性/记录文本开关；配置快照（无密钥）；最近一条用量；trace 列表；最近 5 条 ERROR 及前后各 20 条事件；按 `Diagnostics.hints` 自动生成的排查建议；给 AI 的分析步骤 |
| `events.jsonl` | 所选时间范围的全部脱敏结构化日志（按时间升序） |
| `config.json` | 当前配置摘要（不含 API Key、不含 AOQ 凭证） |
| `usage.json` | 最近一条用量记录（数值与费用；不含对话文本） |
| `last-crash.txt` | 上次未捕获异常报告（如有，路径已脱敏） |
| `README.txt` | 字段说明、安全说明、常见排查、文件清单 |

支持范围：最近 1 小时 / 6 小时 / 24 小时 / 全部 / 自定义起止时间（日期+时间选择器）。

## 8. 常见故障 → 先看哪些事件

| 现象 | 先看 |
| --- | --- |
| 401/403 或连接失败 | `ws.failure`、`connect.failed`；核对 Key 与地域是否一致 |
| `session.update` 被拒 | 同 trace 的 `proto.tx session.update` 与 `proto.rx error`；看 `err.param`（常见 `session.voice`）；首次配置是否误带历史/待机 |
| `session.updated` 超时 | `session.updated.timeout`、`ws.*`、`proto.rx` 是否先来了 `error` |
| 有字幕无声音 | `audio.start` / `audio.player_init_failed` / `media.error`；WS 看 `session.output_audio.delta` 是否到达；WebRTC 看 `rtc.remote_track`；AOQ 看 `aoq.connection`/`aoq.ready` |
| 说话没回复 | `audio.silence_clock`（是否静音帧）、`audio.mute_ack`、`session.paused`、`session.updated`；WS 是否真在上行（`audio.stats`） |
| Client 任务不播报/回传被拒 | `delegation.created/update/get/cancel`、`delegation.result`、`append.receipt`、`server.error`（CONFLICT / stale）；核对本次操作 `delegation_id` |
| 会话中切换音色被拒 | 真实服务返回 `server.error`（`invalid_value`, `param=session.voice`，要求新开会话）；App 正常路径不再发送，而是记录 `voice.next_connection` 并在下次连接生效 |
| 独立后台任务卡片“进行中”不结束或出现两张卡 | 看同 trace 的 `backend.proactive_start`、`backend.response_completed`（`auto` 应为 false、`calls` 是否识别到工具）、`backend.task_completed`、`proto.rx response.event` 的 `delegation_id`（可能先收到服务端 `task_*`，之后回显我方 `bcreate_*`） |
| Responses 任务不完成 | `delegation.responses_created`、`tool.backend.*`、`backend.response_completed`；确认 `task.updated completed` 是否到达；`request_user_input` 只能由平台处理 |
| WebRTC 无 Answer / 连不上 | `rtc.offer`（audio/video/application/candidate 是否 true）、`rtc.answer_failed`、`rtc.ice_gathering`、`rtc.connection`、`rtc.media_timeout`；考虑配 STUN |
| AOQ 启动/连接失败 | `aoq.credentials`、`aoq.connect`、`aoq.start_failed`、`aoq.connection`、`aoq.error`；确认主 ABI 为 arm、5 分钟窗口、采样率设置 |
| 会话结束但没有最终用量 | `close.start`、`close.timeout`、`session.closed`（`had_usage`）、`usage.unconfirmed`；说明未收到 `session.closed.usage` |
| 费用看起来不对 | `usage.snapshot`（累计值，不是增量）、`usage.final`、`data.active_seconds/paused_seconds`；后台 Token 看 `response.event` 的 `response.usage`，按 `response.id` 去重 |
| 待机不唤醒 | `session.paused`、`audio.mute_ack`（是否静音）、`audio.start`（是否停止上行）、`audio.stats` |

## 9. 新增日志/事件时

1. 在合适的 `cat` 下用稳定的 `domain.action` 命名 `event`；`msg` 写中文并带关键上下文（不要拼接 Key/凭证）。
2. 带上 `trace`/`conn`/`sid` 与关联 ID（`event_id`、`delegation_id`、`call_id`、`response_id` 等）；耗时可量则填 `dur_ms`。
3. 结构化细节放 `data`，错误放 `err`；不要放原始音频或整段 SDP。
4. 在 `Diagnostics.hints` 添加可操作的排查建议（如适用），并更新本文件与 `AGENTS.md`。
5. 补单测：脱敏后不出现敏感值、JSONL 可解析、诊断包包含预期内容。
