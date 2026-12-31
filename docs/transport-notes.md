# 传输实现与联调笔记

本文记录三种传输在本示例中的实际做法、与文档/教程的差异、以及尚未在真实服务上验证的项。协议字段的最终依据是官方 Qwen-Audio-Live 文档；`AGENTS.md` 第 5 节给出实现不变量。

## 1. 共同控制面

所有真实传输都先建立**控制 WebSocket**：

```
wss://{cn-beijing|ap-southeast-1}.maas.qianwenaiapi.com/api-ws/v1/live?model=qwen-audio-4-live
Authorization: Bearer <API_KEY>
```

实现：`core/transport/ControlSocket.kt`（OkHttp WebSocket；ping 15s；readTimeout 0；字节/消息计数；`onFailure` 暴露 HTTP code）。

- 连接 → `session.created` → 发送首次 `session.update` → `session.updated` → 才启动音频。
- 客户端事件统一经控制 WS 发送（包括 WebRTC/AOQ；AOQ 文档说明控制 WS 保持用于配置/任务）。
- 服务端事件可能来自控制 WS、WebRTC DataChannel、AOQ 数据轨；`LiveController` 按 `event_id` 全局去重。
- `session.closed` 对 WebRTC/AOQ **只信控制 WS**；媒体通道上的 closed 被忽略并记 debug。
- 关闭顺序：停止上行 → 控制 WS `session.close` → 等待 `session.closed`（≤8s）读取最终 `usage` → 再释放媒体；`session.close` 被拒（`error.event_id` 匹配）时用同一 ID 重试一次。

## 2. WebSocket（默认，推荐基线）

- 音频走同一条控制 WS：
  - 上行：`AudioRecord`（16 kHz、单声道、16-bit PCMLE、`VOICE_COMMUNICATION`；尝试平台 AEC/NS）→ 20ms / 320 samples / 640 B → Base64 → `session.input_audio.append`，节奏 32 B/ms。
  - 无麦克风/未授权：`WsAudio` 回退为 20ms 零帧合成静音时钟（仅文字），仍推进服务端媒体时间线。
  - 静音回执后停止 append，但继续 `AudioRecord.read` 排空缓冲；恢复回执后重新发送。待机期间继续发送（静音会阻断唤醒）。
  - 下行：`session.output_audio.delta` Base64 解码 → 24 kHz / 单声道 / 16-bit → `AudioTrack(MODE_STREAM, USAGE_VOICE_COMMUNICATION, CONTENT_TYPE_SPEECH)`；小队列、按到达顺序播放。
  - `session.output_audio.interrupted`：立即清空队列、`pause/flush/play`，更新播放状态；不按字幕/用户插话推测打断。
  - 播放状态由 `writtenFrames` 与 `playbackHeadPosition` 估计；队列 20 秒上限防内存膨胀。
- 已实现：`WsAudio.kt`、`CallAudioFocus.kt`。
- 已验证（2026-12-31 真实服务，详见 `docs/live-verification.md`）：
  - 单测：配置/编解码；`ControlSocket` 对 MockWebServer 的真实 WS 握手/收发/401/坏 JSON；Demo 流程（不经过 WsAudio）。
  - 真联调（北京 `qwen-audio-4-live` beta）：建连/首配/`session.updated`；真实语音（debug PCM 回放）→ 输入/输出字幕与 24k 音频实际播放；服务端全零占位音频过滤（RMS < 0.003 不入队、不计首包）；静音/恢复 0.03s 回执并停/启 `append`；待机 10s → `paused` → 语音 ~1.6s `resumed`；Client 委派（thinking×3 + commentary 播报）；Responses 自动委派 + `calculate` 后台函数（未发 `response.create`）；实验室独立后台任务（`response.item.create` + `response.create` → 后台自动调用 `calculate` → 单张“独立后台任务”卡片完成；修复前拆成两张卡/永久进行中）；`session.close` → 最终 usage、后台 Token、本地账本与费用。
  - 会话中切换音色：真实服务拒绝 voice-only `session.update`（`invalid_value, param=session.voice`），App 改为保存为下次连接音色；重新连接后 `session.updated` 回显新音色（实测 `yunshu`）。
- 未验证/限制：真实麦克风与真实设备上的 AEC/回声（模拟器 `-no-audio` 用 debug PCM 回放与合成静音帧）；`session.output_audio.interrupted` 真实触发；`-no-audio` 模拟器上 `AudioRecord` 初始化失败后回退静音帧是预期行为，日志有 `audio.mic_fallback` / `audio.silence_clock`。

## 3. WebRTC

实现：`core/transport/WebRtcMedia.kt`；共享 `WebRtcEnv`（`stream-webrtc-android:1.3.10`、`JavaAudioDeviceModule`、`EglBase` + 默认视频编解码工厂以在 SDP 中带 video 段、单线程 teardown）。

流程：
1. 建 `PeerConnection`：`UNIFIED_PLAN` + `MAXBUNDLE` + `GATHER_ONCE`；ICE 服务器来自配置（默认空；可填 `stun:stun.miwifi.com:3478`、`stun:stun.cloudflare.com:3478` 等）。
2. `addTransceiver(audioTrack, SEND_RECV)`；`addTransceiver(VIDEO, RECV_ONLY)`（不采集摄像头）；`createDataChannel("oai-events", ordered)`。Offer **必须**同时有 `m=audio`、`m=video`、`m=application`。
3. `createOffer` → `setLocalDescription` → **等待 `onIceGatheringChange(COMPLETE)`**（≤15s，另用 `gatherDone` 防早完成竞争）→ 检查 SDP 含 `a=candidate:` → CRLF 规范化 → 返回 `{type:"rtc", sdp}`。
4. 控制 WS `session.update` 携带 `transport:{type:"rtc", sdp}`；只从控制 WS 的 `session.updated.session.transport.sdp` 取 Answer；`type` 若非 rtc 或 sdp 为空则报错；Answer 做 CRLF 规范化后 `setRemoteDescription(ANSWER)`。
5. 麦克风轨道初始 `enabled=false`；`answerApplied && connectionState==CONNECTED && 任一 DataChannel OPEN` 时才 `enabled=true` 并 `onReady`；60s 媒体超时（文档浏览器示例为 200s，本示例为更快反馈改为 60s）。
6. 事件：绑定本地 `oai-events` 与服务器发起的任意 DataChannel；`onMessage` 复制字节→解析 JSON→交给控制器去重。`session.closed` 不取自 DataChannel。
7. 远端音频：`onTrack/onAddTrack` 持有 `AudioTrack`；由 WebRTC ADM 自动播放（未自建队列）。
8. 关闭/释放：`WebRtcEnv.teardown` 单线程执行 `track.disable → channel.close → pc.close/dispose → track/source.dispose`，避免主线程 ANR。
9. 日志：`rtc.*`；候选只记录类型计数（host/srflx/relay），不记 IP；Offer/Answer 原文在日志中脱敏为 SDP 摘要。

已验证（2026-12-31，详见 `docs/live-verification.md`）：
- 仪器测试 `TransportInstrumentationTest.webRtcOfferContainsRequiredMlLinesAndIceCandidates` 在 x86_64 模拟器上真实初始化 WebRTC、生成 Offer，断言 audio/video/application 与 ICE candidate 存在（通过）。
- 真实服务（北京，x86_64 模拟器，默认无 STUN）：Offer（host candidates=4）→ 控制 WS 发送 → `session.updated.session.transport.sdp` 返回 Answer → 仅从控制 WS 应用 Answer → `PeerConnection CONNECTED`；本地 `oai-events` 与服务器发起的 `txt` DataChannel 均 OPEN 并完成绑定；收到远端音频轨道；关闭后正常释放并收到最终 usage。修复后二次联调（新音色 yunshu 首配）于 17:26 通过，就绪 1788 ms，关闭 16.0s 落账 ¥0.0480。
- 修复记录：实测服务器会额外打开 `txt` DataChannel，已改为绑定任意 DataChannel（与 `oai-events` 一样去重）；`session.closed` 仍只信控制 WS。修复后 `prepare` 在 ICE gathering 15 秒未完成时直接抛错（不再发送不完整 Offer）；`close()` 会唤醒挂起的 gathering 等待；就绪后 PeerConnection FAILED/CLOSED 或 DISCONNECTED 超过 10 秒会调用错误回调结束会话；仅支持 `stun:` 服务器（校验拒绝 `turn:`，TURN 认证未实现）。

**未验证/风险**：
- **RTP 上的真实语音内容未验证**：模拟器以 `-no-audio` 启动，没有可用采集设备；信令、ICE、连接、DataChannel、远端音轨与关闭均已验证，但未通过 RTP 发送语音并确认识别/播报。需真实手机或带音频模拟器补测。
- ICE 连通性在运营商 NAT 下可能需 STUN（文档示例仅 host candidates）；STUN 可在“配置 → 高级”填写。
- 远端音频由 ADM 播放；`output_audio.interrupted` 在 RTC 路径仅记日志，由远端停止 RTP 控制。
- 未实现 `getStats` 汇总（仅记录连接状态与远端音轨）；用量明细的“网络字节”在 RTC 下只含控制 WebSocket，页面已注明口径。
- WebRTC 需要麦克风权限；无权限时无法使用（WebSocket 可回退静音帧，RTC/AOQ 不行）。

## 4. AOQ

实现：`core/transport/AoqMedia.kt` + 纯映射 `core/transport/AoqMapping.kt`；依赖 `com.alibaba.aoq:aoq-client-sdk:1.4.2` + `aoq-plugin-opus:1.4.2`（Maven Central）。

流程（按 Live 文档，**不是** Realtime AOQ 教程的顺序）：
1. 控制 WS 建连；`session.update` 的 `session.transport = {type:"aoq", aoq:{ws_audio}}`。
2. 控制 WS 的 `session.updated.session.transport.aoq` 给出临时凭证。`AoqMapping` 解析/校验：
   - `sid` → `AoqConnectConfig.sid`
   - `aoqTokenForClient` → `token`
   - `clientRelayCertFingerprint` → `certFingerprint`
   - `clientRelayEndpoints[]` → `AoqRelayEndpoint(routeIndex=route_index 或列表索引, endpoint, port, tcpPort=0)`
   - `extraInfo.workspaceIdHash` → `workspaceIdHash`
   - `publishTracks=[Audio, Data]`、`subscribeTracks=[Audio, Data]`（`trackMode` 默认 Segment）
3. `Platform.hasArmAbi`（主 ABI 为 arm 才可用；x86_64 模拟器禁用）；生成 `AoqCreateConfig(workDir=filesDir)` → `AoqClientEngine.createEngine`。
4. 编码：默认 Opus 16 kHz 上行 / 24 kHz 下行、单声道、32 kbps（来自 Realtime Android 教程；Live 文档未规定）；高级设置可切 48 kHz 或 PCM 排查。`setAudioEncoderConfig`/`setAudioDecoderConfig`。
5. `startAudioCapture(channel=1,isVoipMode=true)`、`startAudioPlayer(channel=1,isVoipMode=true,isDefaultSpeaker=true)`、`enableSendMediaStream(Audio,false)`；`connect`。
6. `onConnectionStatusChange(Connected)` → `enableSendMediaStream(Audio,true)` → `onReady`（控制器进入 LIVE）。
7. 事件主走控制 WS；同时订阅 Data 轨，`onDataMsg` 复制字节→UTF-8→JSON（支持按行批量）→交给控制器按 `event_id` 去重。`ws_audio=true` 时控制 WS 上的 `session.output_audio.delta` 只做诊断计数/提示，不重复播放（AOQ SDK 播放媒体轨）。
8. 静音回执：`enableSendMediaStream(Audio,false)` + `muteAudioCapture(true)`；恢复反之。打断：`interruptAudioPlayer(Audio, 80)`。`onStats`→界面 `AudioStats`（码率/丢包/RTT/字节）。`onError/onWarning/onRoute/onInterrupted/onFocus` 接入日志与状态。
9. 关闭：控制 WS `session.close` → `session.closed`（读取 usage）→ teardown 线程 `stopAudioCapture/stopAudioPlayer/disconnect/AoqClientEngine.destroy()`。

安全：凭证只在 `AoqCredentials` 与 `AoqConnectConfig` 内存中存在；`AoqMapping.registerSecrets` 注册 token/sid/指纹/workspace hash 到 `Redactor`；日志 `aoq.credentials` 仅记录布尔/数量；`Redactor` 会整块替换 `session.transport.aoq`；`ws.safeUrl` 等不记录凭证。`AoqMappingTest` 覆盖解析/缺字段/脱敏。

已验证：
- 编译与 APK 打包通过（含 arm 原生库；debug 全 ABI）。
- 仪器测试 `aoqIsGatedOffOnX86Emulator` 验证 x86_64 上 `Platform.hasArmAbi=false` 且配置校验给出错误提示。
- `AoqMappingTest` 覆盖文档示例字段、缺失字段与脱敏。

**风险与待验证（明确未完成）**：
- 无 arm64 真机可用，**AOQ 从未在真实服务上运行过**。
- Live 文档未说明 AOQ 编解码/采样率；16k/24k Opus 来自 Realtime 教程，可能与 Live 网关不一致；48 kHz/PCM 可切换排查。
- 事件究竟只在控制 WS、只在 AOQ Data 轨、或双路都到，未验证；本实现两路都订阅并去重，理论上兼容。
- `ws_audio=true` 下行副本的字段/采样率未验证；当前只诊断不播放。
- `publishTracks/subscribeTracks` 是否必须含 Data、trackMode 是否 Segment、`enableSendMediaStream(Data)` 是否需要，均未验证；当前按教程配置 Audio+Data 且不主动发送 Data。
- `onStats`/错误码（121 录音权限、125 播放占用、128 听筒需 VoIP）映射来自 SDK 文档；未真机触发验证。
- 建议在 arm64 真机上按 `docs/feature-coverage.md` 的 AOQ 行逐项验证后更新本文件与 README。

### Live AOQ 与 Realtime AOQ 教程的关键差异（避免误用）

| 项目 | Qwen-Audio-Live（本实现） | Realtime AOQ 教程（不能照搬） |
| --- | --- | --- |
| 凭证来源 | 控制 WS `session.update` → `session.updated.session.transport.aoq` | AppServer HTTP `POST /api/v1/webrtc/realtime` |
| `session.update` 通道 | 控制 WS，连接 AOQ 之前 | 连接 AOQ 后经 Data track 发送 |
| 事件名/字段 | `session.*` / `response.event` / `session.usage.updated` | `response.audio_transcript.delta` / `conversation.item...` / `response.done` |
| 开启上行发送 | AOQ `Connected` 后（`session.updated` 已在之前收到） | 收到 Data track 的 `session.updated` 后 |
| 有效期 | 收到 `session.updated` 后 5 分钟内连接 | 无 5 分钟窗口说明 |
| `ws_audio` | Live 独有诊断开关 | 不存在 |
| 采样率 | Live 未规定；默认沿用教程 16k/24k | 示例固定 16k/24k Opus |

## 5. 音色克隆（HTTP，非传输）

- `POST https://{region}.maas.qianwenaiapi.com/api/v1/services/audio/tts/customization`
- Body：`model=voice-enrollment`，`input.action=create_voice|query_voice|delete_voice`；`target_model=qwen-audio-4-live`；`prefix` 字母数字 1–10；`audio` 公网 URL 或 `data:audio/wav;base64,...`；可选 `language_hints`（单元素）、`max_prompt_audio_length`（3–30）、`enable_preprocess`、`enable_volume_normalization`（`"true"`/`"false"`）。
- 录音：`VoiceWavRecorder` 16 kHz 单声道 PCM16→WAV（建议 10–20s、最长 60s、≥5s 清晰人声、≤10MB）；文件：SAF + 时长/大小/类型校验；URL：HTTPS。
- 创建后 `poll` 每秒 `query_voice`，最多 30 次；`DEPLOYING` 继续，`OK`/`UNDEPLOYED` 结束；30 次后仍处理中则保存 `voice_id`，可在音色页继续查询。
- 本地保存 `voices.json`（`VoiceRecord`）：Live 无 list/update API；同地域/同业务空间使用；删除调用 `delete_voice` 成功后移除本地。
- 已验证：`VoiceCloneApiTest` 使用 MockWebServer 验证请求字段、data URI、轮询、校验、错误映射（401/400）、WAV、仓库；UI 手测渲染；**真实服务（北京）**：官方示例 URL + prefix `mylive` → `create_voice` 成功 → `query_voice` 立即返回 `OK` → 本地记录 → `session.update{voice:<voice_id>}` 被 `session.updated` 回显 → `delete_voice` 成功并移除本地记录、当前音色回退 `zhixia`。
- 文档要求音频 ≥16 kHz、WAV 16 位/MP3/M4A；本实现录音固定 16 kHz，文件校验只做宽松 MIME/大小/时长，服务端仍可能拒绝不合格样本。
