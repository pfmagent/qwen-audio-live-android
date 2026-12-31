package com.example.qwenaudiolive.core

import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.AudioCodec
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Endpoints
import com.example.qwenaudiolive.core.protocol.EventIds
import com.example.qwenaudiolive.core.protocol.HistoryMessage
import com.example.qwenaudiolive.core.protocol.HistoryValidator
import com.example.qwenaudiolive.core.protocol.Outbound
import com.example.qwenaudiolive.core.protocol.Presets
import com.example.qwenaudiolive.core.protocol.Prompts
import com.example.qwenaudiolive.core.protocol.PromptMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.SessionUpdateBuilder
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.support.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionConfigTest {
    private val base = AppConfig(
        region = Region.BEIJING,
        transport = TransportKind.WEBSOCKET,
        delegation = DelegationMode.CLIENT,
        promptMode = PromptMode.CUSTOM,
        instructions = Prompts.CLIENT_STOCK,
        frontTools = setOf(DemoTools.LOOKUP_STOCK),
        standbyEnabled = true,
        idleTimeoutS = 10,
        vadThreshold = 0.5,
        history = listOf(HistoryMessage("user", "之前问过库存"), HistoryMessage("assistant", "黑色折叠伞有 12 件")),
    )

    @Test fun firstUpdateCarriesEveryInitialField() {
        val event = SessionUpdateBuilder.firstUpdate(base)
        assertEquals("session.update", event["type"]?.string)
        val s = event["session"]!!
        assertEquals("beta", s["model"]?.string)
        assertEquals(listOf("text", "audio"), s["modalities"]?.array?.map { it.string })
        assertEquals("zhixia", s["voice"]?.string)
        assertEquals("client", s["delegation"]?.get("type")?.string)
        assertEquals(10, s["idle_timeout_s"]?.int)
        assertEquals("speech", s["wake_policy"]?.get("type")?.string)
        assertEquals(0.5, s["wake_policy"]?.get("vad_threshold")?.double!!, 0.0001)
        assertEquals(2, s["input"]?.array?.size)
        assertEquals("input_text", s["input"]?.array?.get(0)?.get("content")?.array?.get(0)?.get("type")?.string)
        assertEquals("output_text", s["input"]?.array?.get(1)?.get("content")?.array?.get(0)?.get("type")?.string)
        assertEquals("lookup_stock", s["tools"]?.array?.get(0)?.get("name")?.string)
        assertEquals(false, s["tools"]?.array?.get(0)?.get("parameters")?.get("additionalProperties")?.bool)
        assertNull("WebSocket omits transport", s["transport"])
    }

    @Test fun defaultPromptsAreOmittedAndClearSendsEmptyString() {
        val omitted = SessionUpdateBuilder.firstUpdate(AppConfig(delegation = DelegationMode.CLIENT, promptMode = PromptMode.DEFAULT))
        assertNull(omitted["session"]?.get("instructions"))
        val cleared = SessionUpdateBuilder.firstUpdate(AppConfig(delegation = DelegationMode.CLIENT, promptMode = PromptMode.CLEAR, instructions = "ignored"))
        assertEquals("", cleared["session"]?.get("instructions")?.string)
        val custom = SessionUpdateBuilder.firstUpdate(AppConfig(delegation = DelegationMode.NONE, promptMode = PromptMode.CUSTOM, instructions = "你好"))
        assertEquals("你好", custom["session"]?.get("instructions")?.string)
    }

    @Test fun responsesDelegationDeclaresBackendModelPromptAndToolsOnly() {
        val cfg = AppConfig(
            delegation = DelegationMode.RESPONSES,
            backendModel = "qwen4-max",
            backendPromptMode = PromptMode.DEFAULT,
            backendTools = setOf(DemoTools.CALCULATE, DemoTools.LOOKUP_STOCK),
            promptMode = PromptMode.CUSTOM,
            instructions = Prompts.RESPONSES_FRONT,
        )
        val d = SessionUpdateBuilder.firstUpdate(cfg)["session"]!!["delegation"]!!
        assertEquals("responses", d["type"]?.string)
        assertEquals("qwen4-max", d["responses"]?.get("model")?.string)
        assertNull(d["responses"]?.get("instructions"))
        val toolNames = d["responses"]?.get("tools")?.array?.map { it["name"]?.string }.orEmpty()
        assertEquals(listOf("calculate", "lookup_stock"), toolNames)
        assertFalse("request_user_input must never be declared", toolNames.contains("request_user_input"))
    }

    @Test fun responsesBackendPromptCanBeCustomOrCleared() {
        val custom = AppConfig(delegation = DelegationMode.RESPONSES, backendModel = "qwen4-max", backendPromptMode = PromptMode.CUSTOM, backendInstructions = "只算数")
        assertEquals("只算数", SessionUpdateBuilder.firstUpdate(custom)["session"]!!["delegation"]!!["responses"]?.get("instructions")?.string)
        val clear = custom.copy(backendPromptMode = PromptMode.CLEAR, backendInstructions = "ignored")
        assertEquals("", SessionUpdateBuilder.firstUpdate(clear)["session"]!!["delegation"]!!["responses"]?.get("instructions")?.string)
    }

    @Test fun voiceOnlyUpdateContainsOnlyVoice() {
        val event = SessionUpdateBuilder.voiceUpdate("yunshu")
        assertEquals("session.update", event["type"]?.string)
        assertEquals(setOf("voice"), event["session"]?.obj?.keys)
        assertEquals("yunshu", event["session"]?.get("voice")?.string)
    }

    @Test fun transportExtraIsMergedIntoSession() {
        val extra = JsonValue.of("type" to "aoq", "aoq" to JsonValue.of("ws_audio" to true))
        val s = SessionUpdateBuilder.firstUpdate(base.copy(transport = TransportKind.AOQ), extra)["session"]!!
        assertEquals("aoq", s["transport"]?.get("type")?.string)
        assertEquals(true, s["transport"]?.get("aoq")?.get("ws_audio")?.bool)
    }

    @Test fun historyValidatesCountWhitespaceRoleAndOneMiB() {
        assertTrue(HistoryValidator.validate(List(128) { HistoryMessage("user", "hi") }).isEmpty())
        assertTrue(HistoryValidator.validate(List(129) { HistoryMessage("user", "hi") }).isNotEmpty())
        assertTrue(HistoryValidator.validate(listOf(HistoryMessage("user", "   "))).isNotEmpty())
        assertTrue(HistoryValidator.validate(listOf(HistoryMessage("system", "hi"))).isNotEmpty())
        val huge = "字".repeat(400_000) // ~1.2 MiB UTF-8
        assertTrue(HistoryValidator.validate(listOf(HistoryMessage("user", huge))).any { it.contains("1 MiB") })
        val built = HistoryValidator.build(listOf(HistoryMessage("assistant", "ok")))
        assertEquals("output_text", built.array!![0]["content"]!!.array!![0]["type"]?.string)
    }

    @Test fun endpointsDefaultAndOverride() {
        assertEquals("wss://cn-beijing.maas.qianwenaiapi.com/api-ws/v1/live?model=qwen-audio-4-live", Endpoints.liveWsUrl(AppConfig()))
        assertEquals("wss://ap-southeast-1.maas.qianwenaiapi.com/api-ws/v1/live?model=qwen-audio-4-live", Endpoints.liveWsUrl(AppConfig(region = Region.SINGAPORE)))
        val custom = AppConfig(endpointOverride = "wss://proxy.example/live?foo=bar&model=old")
        assertEquals("wss://proxy.example/live?foo=bar&model=qwen-audio-4-live", Endpoints.liveWsUrl(custom))
        assertNotNull(Endpoints.validateOverride("ws://insecure.example/live"))
        assertNotNull(Endpoints.validateOverride("wss://user:pass@example.com/live"))
        assertNull(Endpoints.validateOverride("wss://proxy.example/live"))
        assertEquals("https://cn-beijing.maas.qianwenaiapi.com/api/v1/services/audio/tts/customization", Endpoints.voiceCloneUrl(Region.BEIJING))
    }

    @Test fun validationCatchesMissingKeyBadAoqAndModelSettings() {
        val noKey = SessionUpdateBuilder.validate(AppConfig(), hasApiKey = false, aoqSupported = true)
        assertTrue(noKey.errors.any { it.contains("API Key") })
        val demo = SessionUpdateBuilder.validate(AppConfig(transport = TransportKind.DEMO), hasApiKey = false, aoqSupported = false)
        assertTrue(demo.ok)
        val aoq = SessionUpdateBuilder.validate(AppConfig(transport = TransportKind.AOQ), hasApiKey = true, aoqSupported = false, abiLabel = "x86_64")
        assertTrue(aoq.errors.any { it.contains("AOQ") })
        val badBackend = SessionUpdateBuilder.validate(AppConfig(delegation = DelegationMode.RESPONSES, backendModel = ""), hasApiKey = true, aoqSupported = true)
        assertTrue(badBackend.errors.any { it.contains("后台模型") })
        val badIdle = SessionUpdateBuilder.validate(AppConfig(standbyEnabled = true, idleTimeoutS = 4), hasApiKey = true, aoqSupported = true)
        assertTrue(badIdle.errors.any { it.contains("待机超时") })
        val alpha = SessionUpdateBuilder.validate(AppConfig(modelVariant = "alpha", voice = "yunshu"), hasApiKey = true, aoqSupported = true)
        assertTrue(alpha.warnings.any { it.contains("alpha") })
        assertTrue(Voices.allowedOnAlpha("zhixia"))
        assertFalse(Voices.allowedOnAlpha("yunshu"))
    }

    @Test fun presetsConfigureExpectedModesAndTools() {
        val client = Presets.all.first { it.key == "client" }.apply(AppConfig())
        assertEquals(DelegationMode.CLIENT, client.delegation)
        assertTrue(client.instructions.contains("Delegation Policy"))
        assertTrue(client.frontTools.contains(DemoTools.GET_CURRENT_TIME))
        val resp = Presets.all.first { it.key == "responses" }.apply(AppConfig())
        assertEquals(DelegationMode.RESPONSES, resp.delegation)
        assertEquals("qwen4-max", resp.backendModel)
        assertTrue(resp.backendTools.contains(DemoTools.CALCULATE))
        val tool = Presets.all.first { it.key == "tools" }.apply(AppConfig())
        assertEquals(DelegationMode.NONE, tool.delegation)
        assertTrue(tool.frontTools.contains(DemoTools.CALCULATE))
    }

    @Test fun allElevenClientEventsHaveUniqueIdsAndExpectedShapes() {
        val events = listOf(
            Outbound.sessionUpdate(base),
            Outbound.voiceUpdate("yunshu"),
            Outbound.inputAudioAppend("AAAA"),
            Outbound.inputMute(),
            Outbound.inputUnmute(),
            Outbound.itemCreateText("查询库存"),
            Outbound.itemCreateFunctionOutput("call_1", JsonValue.of("stock" to 7)),
            Outbound.thinkingAppend("task_1", "正在查询"),
            Outbound.instructionAppend("task_1", "请询问商品名", startMs = 100, endMs = 200),
            Outbound.commentaryAppend("task_1", "有 7 把"),
            Outbound.commentaryAppend("task_1", "无法取消", error = JsonValue.of("outcome" to "rejected")),
            Outbound.commentaryAppend(null, "用户文本"),
            Outbound.responseItemCreateText("算一下"),
            Outbound.responseItemCreateFunctionOutput("call_2", JsonValue.of("result" to 42)),
            Outbound.responseCreate(),
            Outbound.sessionClose(),
        )
        val types = events.map { it["type"]?.string }.toSet()
        assertEquals(
            setOf(
                "session.update", "session.input_audio.append", "session.input_audio.mute", "session.input_audio.unmute",
                "session.item.create", "session.thinking.append", "session.instruction.append", "session.commentary.append",
                "response.item.create", "response.create", "session.close",
            ),
            types,
        )
        val ids = events.map { it["event_id"]?.string }
        assertTrue(ids.all { it != null && it.isNotEmpty() && it.length <= 128 })
        assertEquals(ids.size, ids.toSet().size)
        val fnOut = Outbound.itemCreateFunctionOutput("call_1", JsonValue.of("stock" to 7))
        assertEquals("function_call_output", fnOut["item"]?.get("type")?.string)
        assertEquals("{\"stock\":7}", fnOut["item"]?.get("output")?.string)
        val text = Outbound.itemCreateText("hi")
        assertEquals("input_text", text["item"]?.get("content")?.array?.get(0)?.get("type")?.string)
        val userCom = Outbound.commentaryAppend(null, "hello")
        assertNull(userCom["delegation_id"])
        val cancel = Outbound.commentaryAppend("cancel_4", "无法取消", error = JsonValue.of("outcome" to "rejected"))
        assertEquals("rejected", cancel["error"]?.get("outcome")?.string)
        assertEquals("session.close", Outbound.sessionClose()["type"]?.string)
        assertEquals("fixed_close_id", Outbound.sessionClose("fixed_close_id")["event_id"]?.string)
    }

    @Test fun appendTimingMustBeAPair() {
        try {
            Outbound.thinkingAppend("t", "x", startMs = 10, endMs = null)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        try {
            Outbound.thinkingAppend("t", "x", startMs = 20, endMs = 10)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        val ok = Outbound.thinkingAppend("t", "x", startMs = 10, endMs = 20)
        assertEquals(10, ok["start_ms"]?.int)
        assertEquals(20, ok["end_ms"]?.int)
    }

    @Test fun audioFormatConstantsMatchDocumentation() {
        assertEquals(16_000, AudioCodec.INPUT_RATE)
        assertEquals(24_000, AudioCodec.OUTPUT_RATE)
        assertEquals(20, AudioCodec.FRAME_MS)
        assertEquals(640, AudioCodec.INPUT_FRAME_BYTES)
        assertEquals(32, AudioCodec.BYTES_PER_MS_INPUT)
        assertTrue(EventIds.new("x").startsWith("x_"))
        assertTrue(EventIds.audio("abcdef123456", 7).length <= 128)
    }

    @Test fun invalidEndpointPortAndTurnServersAreRejected() {
        // URI accepts out-of-range ports; validation must reject them before OkHttp throws.
        assertNotNull(Endpoints.validateOverride("wss://proxy.example:99999/live"))
        assertNull(Endpoints.validateOverride("wss://proxy.example:8443/live"))
        var threw = false
        try {
            Endpoints.liveWsUrl(AppConfig(endpointOverride = "wss://proxy.example:99999/live"))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("liveWsUrl must reject port > 65535", threw)

        val turn = SessionUpdateBuilder.validate(AppConfig(stunServers = listOf("turn:turn.example:3478")), hasApiKey = true, aoqSupported = true)
        assertTrue(turn.errors.any { it.contains("ICE") })
        val stun = SessionUpdateBuilder.validate(AppConfig(stunServers = listOf("stun:stun.miwifi.com:3478")), hasApiKey = true, aoqSupported = true)
        assertTrue(stun.errors.none { it.contains("ICE") })
    }

    @Test fun presetsDoNotTouchStandbyOrBackendModel() {
        val base = AppConfig(standbyEnabled = true, idleTimeoutS = 12, vadThreshold = 0.6, backendModel = "qwen4-max")
        val quick = Presets.all.first { it.key == "quick" }.apply(base)
        assertTrue("快速开始 must keep standby settings", quick.standbyEnabled)
        assertEquals(12, quick.idleTimeoutS)
        val client = Presets.all.first { it.key == "client" }.apply(base)
        assertEquals("库存 Client must keep the backend model", "qwen4-max", client.backendModel)
        // Switching back to Responses after the client preset still passes validation.
        val back = client.copy(delegation = DelegationMode.RESPONSES)
        assertTrue(SessionUpdateBuilder.validate(back, hasApiKey = true, aoqSupported = true).ok)
    }
}
