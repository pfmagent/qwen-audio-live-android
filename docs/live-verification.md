# 真实服务验证记录（2026-12-31）

环境：Windows 11，Android 模拟器 `Alma_API_36`（x86_64，Android 16 / API 36，`-no-audio` 启动），应用 `com.example.qwenaudiolive` debug 构建，Key 由用户提供并经本机注入（从未打印/写入仓库/日志；验证后已 `pm clear` 清除模拟器中的 Key、用量与日志）。服务端为北京 `cn-beijing.maas.qianwenaiapi.com`，模型 `qwen-audio-4-live`，`session.model=beta`。

> 模拟器没有可用麦克风，WebSocket 语音验证使用 **debug-only** 的 `files/debug-uplink.pcm` 回放钩子（16 kHz 单声道 PCM16LE，由 `WsAudio` 以 20 ms 帧实时发送），以验证真实语音识别/播报链路；Release 构建不读取该文件。临时文件与测试数据已删除。

## 已验证

| 场景 | 操作 | 结果与证据 |
| --- | --- | --- |
| WebSocket 建连与首配 | 真实 Key + 默认 none 会话 | HTTP 101；`session.created`；`session.updated` 接受 `model/voice/modalities/delegation/instructions`；就绪 1.2–1.8s；确认 24k 音频下行与 16k 上行 |
| 实时语音对话 | 回放中文语音样本（“通义语音实验室…”） | `session.input_transcript.delta` 迟到但完整显示（“通义语音实验室依托大规模预训练语言模型，深度融合文本理解和。”）；`session.output_transcript.delta` 流式字幕；`session.output_audio.delta` 实际播放（非零 RMS）；`session.usage.updated` 正常 |
| 静音 / 恢复 | 通话中点静音、恢复 | `session.input_audio.mute` → 0.03s 内 `muted`；UI 等待回执后切“已静音”，停止 `append`；恢复同理 |
| 结束与用量 | `session.close` | `session.closed(reason=close_requested)` 返回最终 `usage`；账本写入；预估费用与公式一致（例：62.5s → ¥0.1876） |
| **Client 委派** | “库存 Client” 预设 + 语音“帮我查一下黑色折叠伞的库存，查完告诉我。” | 真实 `session.delegation.created`（`delegation_id=call_1`，summary=查询黑色折叠伞的库存）；App 发送 3 次 `session.thinking.append` 并收到 `thinking.appended`；`commentary.append` 回传“折叠伞黑色还有 12 件”，收到 `commentary.appended`；前台播报“好，我来帮你查一下黑色折叠伞的库存。”“查到了，黑色折叠伞还有 12 件。”；任务卡“已完成” |
| **Responses 自动委派 + 后台工具** | “计算器 Responses” 预设 + 语音“算一下一百二十八乘以三十七，再打九折，一共多少钱？” | `session.delegation.created`；`response.event` → `function_call calculate`；App 发 `response.item.create`（`function_call_output`）；后台自动继续，**未发 `response.create`**；`task.updated completed`；后台文本“128 × 37 = 4736，打九折后一共是 4262.40 元（人民币）”；两轮 `response.usage` 900/38 + 1894/114 = **输入 2794 / 输出 152 / 总 2946**（按 `response.id` 去重求和）；会话 44.5s + 后台 Token，估算 ¥0.1659 与手算一致 |
| 服务端待机 / 唤醒 | `idle_timeout_s=10`、`wake_policy.speech`；先静音帧 12s，再回放语音 | `session.updated` 回传两项；~10s 后 `session.paused`；继续发送静音帧；语音开始后 ~1.6s `session.resumed`；`usage` 显示 `active_seconds=32.4 / paused_seconds=3.7 / seconds=36.1`，估算 ¥0.1028；UI 正确显示“待机中”横幅/“待机”图标并恢复 |
| **WebRTC 信令与媒体连接** | 选择 WebRTC，真实 Key | 生成 Offer（audio/video/application，ICE host=4）；`session.updated.session.transport.sdp` 返回 Answer；仅从控制 WS 应用 Answer；`PeerConnection CONNECTED`；本地 `oai-events` 与服务器发起的 `txt` DataChannel 均 OPEN 并绑定；收到远端音频轨道；就绪 ~1.6s；关闭后 PeerConnection/DataChannel 正常释放，最终 usage 确认 |
| **音色复刻** | 官方示例 URL，prefix `mylive`，北京 | `create_voice` 成功 → `query_voice` 立即返回 `OK`（voice_id `qwen-audio-4-live-mylive-…`）；本地记录并可选“使用”；`session.update{voice:<voice_id>}` 被接受且 `session.updated` 回显该 ID；`delete_voice` 成功并移除本地记录；使用该音色的会话会提示地域匹配 |
| 日志与脱敏 | 检查 `events.jsonl` 与 logcat | 无 API Key/AOQ 凭证/音频 base64 明文；`key_changed` 仅记录字符数；协议 `data.raw` 中 AOQ/SDP/文本均脱敏；错误带 `trace`；`session.closed` 最终用量单条记录 |

## 真实服务观察（已反映到实现/文档）

1. **静音占位音频**：`session.updated` 后服务端即持续下发 RMS=0 的 `session.output_audio.delta`（曾持续整个会话），不是助手在说话。`WsAudio` 将 RMS < 0.003 的块视为占位，不进入播放队列、不点亮“播报中”，也不计入首包延迟；首段非静音音频或首段助手字幕才计为首回复延迟。
2. **文字消息是“补充”**：在仅发送静音帧、没有语音输入时，`session.item.create` 文本不会单独触发一轮回复（主机探针与 App 均复现）。文档也描述为“通话中用文字补充信息”。App 文案改为“输入文字补充当前对话”；真实服务在首次语音前隐藏快捷提示词，离线演示仍可独立触发。收到 `input_transcript` 后（迟到）显示用户语音。
3. **字幕迟到/聚合**：输入字幕可在回复开始后才到达；输出字幕逐字到达且 `start_ms` 相同、`end_ms` 递增；`TranscriptStore` 的按区间合并工作正常；用户气泡最终完整。
4. **未文档化事件/通道**：真实服务会发送 `response.event` 内层 `execution.updated`（`stage=feedback.written`, `kind=thinking|commentary`）以及打开额外的 `txt` DataChannel。实现忽略未知内层事件、绑定任意 DataChannel；`response.completed` 的 `response.output` 为空时函数调用只通过先前的 `output_item.done` 到达，`ToolRouter` 已按 `call_id` 处理并让后台自动继续。
5. **后台 Token 与费用**：后台模型的 `response.completed` 各自带 `usage`，两轮分别 938 与 2008，累计 2946；`UsageAccumulator` 按 `response.id` 去重求和正确；`session.closed` 只给会话秒数，不含后台 Token。
6. **待机计时**：`usage.updated` 的 `active_seconds + paused_seconds = seconds`；待机中仍上报；`session.resumed` 后活跃时间继续；静音（手动 mute）不等于待机。
7. **克隆音色**：`query_voice` 可立即 OK；`session.updated` 回显 `voice_id` 确认服务端接受；删除后本地记录移除并把当前音色回退为 `zhixia`。

## 未验证 / 限制

- **AOQ**：无 arm64 真机；只完成编译、AAR API 核对、`AoqMapping` 单测、x86 门控仪器测试。真实凭证连接、采样率（16k/24k vs 48k）、事件路由（控制 WS vs AOQ Data 轨）、`ws_audio` 副本、关闭顺序均未真机验证。
- **WebRTC 实际语音**：模拟器以 `-no-audio` 启动，信令、ICE、PeerConnection、DataChannel、远端音轨与关闭已验证；但未通过 RTP 发送真实语音并验证识别/播报。真实手机/带音频模拟器待补测。
- **`request_user_input`**：未在真实服务触发；仅由单测验证不执行/不回传。
- **独立后台任务（主动 `response.create`）**：只在 Demo/单测验证，真实服务未触发。
- **历史消息**：真实服务未发送非空 `session.input`；仅单测验证字段与上限。
- **alpha 模型 / 仅文字 modalities / 新加坡地域**：未真实联调。
- 模拟器语音回放使用 debug 钩子，不是真实麦克风；真实设备上的 AEC/回声、省电/前台服务在后台的表现仍需真机确认。

## 复现方式（后续 AI/开发者）

1. 用 build 变体安装 debug APK；按 `AGENTS.md` 第 3 节在应用内输入 Key。
2. 无麦克风模拟器：将 16 kHz 单声道 PCM16LE 原始文件推到 `files/debug-uplink.pcm`（debug-only；参考 `WsAudio` 的 `debugPcm`）。可用示例 WAV 降采样得到；发送 8 秒语音后继续静音帧即可观察真实回复。**测试后删除该文件并 `pm clear` 应用数据。**
3. 全程用 `adb logcat -s QwenLive.*` 或导出诊断包观察；按 `trace` 过滤 `events.jsonl`。
4. 每次都尽快 `session.close`；本次验证总费用约 ¥1 量级（按刊例价估算）。
