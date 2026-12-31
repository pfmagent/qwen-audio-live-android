package com.example.qwenaudiolive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Presets
import com.example.qwenaudiolive.core.protocol.PromptMode
import com.example.qwenaudiolive.core.protocol.Prompts
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.session.LivePhase
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.core.session.Speaker
import com.example.qwenaudiolive.core.tools.DeviceInfo
import com.example.qwenaudiolive.core.tools.ToolContext
import com.example.qwenaudiolive.core.transport.WebRtcMedia
import com.example.qwenaudiolive.data.Pricing
import com.example.qwenaudiolive.data.UsagePeriod
import com.example.qwenaudiolive.data.UsageRecord
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.ui.diag.LogScreen
import com.example.qwenaudiolive.ui.theme.QwenTheme
import com.example.qwenaudiolive.ui.usage.UsageScreen
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class AppFlowTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

    @Before fun resetController() {
        val graph = QwenLiveApp.graph
        if (graph.live.state.value.active) {
            graph.live.disconnect()
            composeRule.waitUntil(9_000) { !graph.live.state.value.active }
        }
        composeRule.waitForIdle()
        graph.live.resetToIdle()
        composeRule.waitForIdle()
    }

    private fun waitText(text: String, substring: Boolean = false, timeoutMs: Long = 12_000) {
        composeRule.waitUntil(timeoutMs) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun demoConversationRunsEndToEndInChineseUi() {
        val graph = QwenLiveApp.graph
        run {
            graph.settings.update {
                AppConfig(
                    transport = TransportKind.DEMO,
                    delegation = DelegationMode.NONE,
                    promptMode = PromptMode.CUSTOM,
                    instructions = Prompts.NONE_TUTOR,
                    voice = Voices.DEFAULT,
                )
            }
        }
        composeRule.activityRule.scenario.recreate()
        waitText("开始对话")
        composeRule.onNodeWithText("开始对话").performClick()
        waitText("通话中")
        // Quick prompt chip sends a text message through session.item.create.
        waitText("你好")
        composeRule.onNodeWithText("你好").performClick()
        waitText("你好！这里是 Qwen Audio Live 离线演示", substring = true)
        // The outgoing message is visible as a user bubble too.
        composeRule.onNodeWithText("已发送文字消息").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("结束会话").performClick()
        waitText("会话已结束")
        assertTrue(composeRule.onAllNodesWithText("最终用量已确认").fetchSemanticsNodes().isNotEmpty())
        // Offline demo must never be written into the usage ledger.
        assertTrue(graph.usage.snapshot().none { it.transport == TransportKind.DEMO })
    }

    @Test fun clientDelegationPromptProducesTaskCard() {
        val graph = QwenLiveApp.graph
        run {
            graph.settings.update {
                Presets.all.first { it.key == "client" }.apply(AppConfig(transport = TransportKind.DEMO))
            }
        }
        composeRule.activityRule.scenario.recreate()
        waitText("开始对话")
        composeRule.onNodeWithText("开始对话").performClick()
        waitText("通话中")
        waitText("帮我查一下黑色折叠伞的库存")
        composeRule.onNodeWithText("帮我查一下黑色折叠伞的库存").performClick()
        waitText("Client 委派任务")
        waitText("已完成", timeoutMs = 12_000)
        waitText("黑色还有 12 件", substring = true)
        composeRule.onNodeWithContentDescription("结束会话").performClick()
        waitText("会话已结束")
    }

    @Test fun responsesPresetRunsBackendToolAndCompletesTask() {
        val graph = QwenLiveApp.graph
        graph.settings.update {
            Presets.all.first { it.key == "responses" }.apply(AppConfig(transport = TransportKind.DEMO))
        }
        composeRule.activityRule.scenario.recreate()
        waitText("开始对话")
        composeRule.onNodeWithText("开始对话").performClick()
        waitText("通话中")
        waitText("算一下 128×37 再打九折")
        composeRule.onNodeWithText("算一下 128×37 再打九折").performClick()
        waitText("Responses 自动委派")
        waitText("后台函数 · calculate")
        waitText("已完成", timeoutMs = 12_000)
        waitText("4262.4", substring = true)
        composeRule.onNodeWithContentDescription("结束会话").performClick()
        waitText("会话已结束")
    }

    @Test fun demoMultiTurnBubblesStaySeparateAndMuteWorks() {
        val graph = QwenLiveApp.graph
        graph.settings.update {
            Presets.all.first { it.key == "responses" }.apply(AppConfig(transport = TransportKind.DEMO))
        }
        composeRule.activityRule.scenario.recreate()
        waitText("开始对话")
        composeRule.onNodeWithText("开始对话").performClick()
        waitText("通话中")
        waitText("算一下 128×37 再打九折")
        composeRule.onNodeWithText("算一下 128×37 再打九折").performClick()
        waitText("后台函数 · calculate")
        waitText("已完成", timeoutMs = 12_000)
        waitText("你好，介绍一下你自己")
        composeRule.onNodeWithText("你好，介绍一下你自己").performScrollTo().performClick()
        // Transcript items may be scrolled out of the LazyColumn viewport, so assert on the session state:
        // two user turns + two assistant turns must stay four separate, correctly ordered segments.
        composeRule.waitUntil(8_000) { graph.live.state.value.segments.size == 4 }
        val segs = graph.live.state.value.segments
        assertEquals(Speaker.USER, segs[0].speaker)
        assertEquals(Speaker.ASSISTANT, segs[1].speaker)
        assertTrue(segs[1].text.contains("4262.4"))
        assertEquals(Speaker.USER, segs[2].speaker)
        assertTrue(segs[2].text.contains("介绍一下"))
        assertEquals(Speaker.ASSISTANT, segs[3].speaker)
        assertTrue(segs[3].text.contains("离线演示"))
        // Offline demo now supports simulated mute/unmute receipts.
        composeRule.onNodeWithContentDescription("静音").performClick()
        composeRule.waitUntil(6_000) { graph.live.state.value.muted }
        composeRule.onNodeWithContentDescription("恢复麦克风").performClick()
        composeRule.waitUntil(6_000) { !graph.live.state.value.muted }
        composeRule.onNodeWithContentDescription("结束会话").performClick()
        waitText("会话已结束")
    }
}

@RunWith(AndroidJUnit4::class)
class ScreenRenderTest {
    @get:Rule val composeRule = createComposeRule()

    private fun record(id: String, endedAt: Long, active: Double, paused: Double, transport: TransportKind = TransportKind.WEBSOCKET): UsageRecord {
        val cfg = AppConfig(transport = transport)
        val snap = Pricing.snapshot(cfg, Region.BEIJING)
        val cost = Pricing.sessionCost(active, paused, snap)
        return UsageRecord(
            id = id, trace = "t_$id", conn = "c_$id", sid = "s_$id", startedAt = endedAt - 20_000, endedAt = endedAt,
            region = Region.BEIJING, transport = transport, modelVariant = "beta", voice = "zhixia",
            delegation = DelegationMode.NONE, backendModel = null, closeReason = "close_requested",
            activeSeconds = active, pausedSeconds = paused, totalSeconds = active + paused,
            backendInputTokens = 100, backendOutputTokens = 50, backendTotalTokens = 150, backendResponses = 1,
            activeRate = snap.activeRatePerSec, pausedRate = snap.pausedRatePerSec,
            backendInputRate = 0.0, backendOutputRate = 0.0, backendRated = false,
            sessionCost = cost, backendCost = 0.0, totalCost = cost, confirmed = true,
        )
    }

    @Test fun usageScreenShowsTotalsBarsBreakdownsAndDetail() {
        val graph = QwenLiveApp.graph
        run {
            graph.usage.clearAll()
            val now = System.currentTimeMillis()
            graph.usage.add(record("a", now - 60_000, 12.0, 3.0))
            graph.usage.add(record("b", now - 86_400_000, 8.0, 1.0, TransportKind.WEBRTC))
        }
        composeRule.setContent {
            QwenTheme(dark = false) {
                UsageScreen(graph, LiveUiState(phase = LivePhase.IDLE), onOpenLive = {})
            }
        }
        composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("估算费用", substring = true).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("用量").assertIsDisplayed()
        fun scrollTo(text: String) {
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
            composeRule.waitForIdle()
        }
        scrollTo("按传输")
        composeRule.onNodeWithText("按传输").assertIsDisplayed()
        scrollTo("北京 4-live 免费额度本机参考")
        composeRule.onNodeWithText("北京 4-live 免费额度本机参考").assertIsDisplayed()
        scrollTo("会话记录")
        composeRule.onNodeWithText("2 条 · 点击查看明细").assertIsDisplayed()
        scrollTo("WebSocket · 关闭委派 · beta · 知夏（zhixia）")
        assertTrue(composeRule.onAllNodesWithText("用量明细").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("WebSocket · 关闭委派 · beta · 知夏（zhixia）").performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("用量明细").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("时长与费用").assertIsDisplayed()
        composeRule.onNodeWithText("复制 JSON").performScrollTo().assertIsDisplayed()
    }

    @Test fun logScreenShowsChineseSummaryAndExpandsRawJson() {
        val graph = QwenLiveApp.graph
        Diag.info("test", "test.demo", "这是一条中文诊断日志（测试）", trace = "abcd1234", conn = "conn_t", data = com.example.qwenaudiolive.support.JsonValue.of("key" to "value"))
        composeRule.setContent {
            QwenTheme(dark = false) {
                LogScreen(graph, initialTrace = "abcd1234", onClose = {})
            }
        }
        composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("这是一条中文诊断日志（测试）").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("日志与诊断").assertIsDisplayed()
        composeRule.onNodeWithText("trace=abcd1234").assertIsDisplayed()
        composeRule.onNodeWithText("这是一条中文诊断日志（测试）").performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("复制此条（脱敏）").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("复制此条（脱敏）").assertIsDisplayed()
        Diag.clear()
    }

    @Test fun logScreenHandlesSameEventDuplicatesWithUniqueSeqKeys() {
        val graph = QwenLiveApp.graph
        Diag.info("test", "test.dup", "重复键测试日志", trace = "dup12345")
        Diag.info("test", "test.dup", "重复键测试日志", trace = "dup12345")
        composeRule.setContent {
            QwenTheme(dark = false) {
                LogScreen(graph, initialTrace = "dup12345", onClose = {})
            }
        }
        composeRule.waitUntil(8_000) {
            composeRule.onAllNodesWithText("重复键测试日志").fetchSemanticsNodes().size >= 2
        }
        composeRule.onAllNodesWithText("重复键测试日志")[0].performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("复制此条（脱敏）").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("复制此条（脱敏）").assertIsDisplayed()
        Diag.clear()
    }
}

@RunWith(AndroidJUnit4::class)
class TransportInstrumentationTest {
    @Test fun webRtcOfferContainsRequiredMlLinesAndIceCandidates() = runBlocking {
        Platform.init(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val media = WebRtcMedia(trace = "tr_rtc", conn = "c_rtc", emitRaw = { _, _ -> }, onStats = {}, onNote = {})
        try {
            val extra = withTimeout(25_000) {
                media.prepare(AppConfig(transport = TransportKind.WEBRTC))
            }
            assertEquals("rtc", extra!!["type"]?.string)
            val sdp = extra["sdp"]?.string.orEmpty()
            assertTrue("Offer must carry audio", sdp.contains("m=audio"))
            assertTrue("Offer must carry recvonly video", sdp.contains("m=video"))
            assertTrue("Offer must carry application DataChannel", sdp.contains("m=application"))
            assertTrue("Offer must include ICE candidates", Regex("^a=candidate:", RegexOption.MULTILINE).containsMatchIn(sdp))
            assertTrue("Offer should be CRLF normalized", sdp.contains("\r\n"))
            assertFalse("Offer must not embed API key", sdp.contains("Bearer"))
        } finally {
            media.close()
        }
    }

    @Test fun aoqIsGatedOffOnX86Emulator() {
        Platform.init(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        assumeFalse("This assertion is for the x86_64 emulator", Platform.hasArmAbi)
        val v = com.example.qwenaudiolive.core.protocol.SessionUpdateBuilder.validate(
            AppConfig(transport = TransportKind.AOQ), hasApiKey = true, aoqSupported = Platform.hasArmAbi,
            abiLabel = Platform.abis.joinToString("/"),
        )
        assertTrue(v.errors.any { it.contains("AOQ") })
        assertTrue(Platform.abis.first() == "x86_64")
    }
}
