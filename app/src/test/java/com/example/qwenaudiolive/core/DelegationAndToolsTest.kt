package com.example.qwenaudiolive.core

import com.example.qwenaudiolive.core.delegation.DemoClientTaskRunner
import com.example.qwenaudiolive.core.delegation.TaskState
import com.example.qwenaudiolive.core.session.ToolCallStatus
import com.example.qwenaudiolive.core.session.ToolCallView
import com.example.qwenaudiolive.core.session.ToolRouter
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.core.tools.DeviceInfo
import com.example.qwenaudiolive.core.tools.ToolContext
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class DelegationAndToolsTest {
    private fun created(id: String, summary: String, text: String = summary) = JsonValue.of(
        "type" to "session.delegation.created", "event_id" to "e_$id", "offset_ms" to 100, "delegation_id" to id,
        "summary" to summary,
        "context" to JsonValue.of("summary" to "", "messages" to listOf(JsonValue.of("seq" to 1, "item_id" to "i1", "role" to "user", "content" to text)), "incomplete" to false, "truncated" to false),
    )

    private fun update(op: String, target: String, summary: String) = JsonValue.of(
        "type" to "session.delegation.update", "event_id" to "e_$op", "offset_ms" to 500,
        "delegation_id" to op, "target_delegation_id" to target, "summary" to summary,
        "supplements" to listOf(JsonValue.of("summary" to summary)),
    )

    @Test fun createdRunsProgressAndReturnsResultUnderCreatedId() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下黑色折叠伞的库存"))
        advanceTimeBy(400)
        assertEquals(3, sent.count { it["type"]?.string == "session.thinking.append" })
        val result = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("task_1", result["delegation_id"]?.string)
        assertTrue(result["content"]?.string!!.contains("12"))
        assertNull(result["error"])
        assertEquals(TaskState.COMPLETED, runner.snapshot().single().state)
    }

    @Test fun updateGetsItsOwnProgressAndResultIds() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下折叠伞的库存"))
        advanceTimeBy(120)
        assertEquals(1, sent.count { it["type"]?.string == "session.thinking.append" })
        runner.onEvent(update("update_2", "task_1", "只看蓝色款"))
        advanceTimeBy(5_000)
        val replies = sent.filter { it["type"]?.string == "session.thinking.append" || it["type"]?.string == "session.commentary.append" }
        val afterUpdate = replies.dropWhile { it["delegation_id"]?.string == "task_1" && it["type"]?.string == "session.thinking.append" }.filter { it["delegation_id"]?.string == "update_2" }
        assertTrue("update progress must use update_2", afterUpdate.any { it["type"]?.string == "session.thinking.append" })
        val result = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("update_2", result["delegation_id"]?.string)
        assertTrue(result["content"]?.string!!.contains("蓝色"))
        assertTrue(result["content"]?.string!!.contains("4"))
        // The superseded task_1 pass must not complete after update_2 took over.
        assertTrue(sent.none { it["type"]?.string == "session.commentary.append" && it["delegation_id"]?.string == "task_1" })
    }

    @Test fun getReportsProgressUnderQueryIdWithoutStoppingTask() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下折叠伞的库存"))
        advanceTimeBy(50)
        runner.onEvent(JsonValue.of("type" to "session.delegation.get", "event_id" to "e_get", "delegation_id" to "get_4", "target_delegation_ids" to listOf("task_1")))
        val reply = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("get_4", reply["delegation_id"]?.string)
        assertTrue(reply["content"]?.string!!.contains("任务进度"))
        assertTrue(reply["content"]?.string!!.contains("进行中"))
        advanceTimeBy(5_000)
        assertEquals(TaskState.COMPLETED, runner.snapshot().single().state)
    }

    @Test fun cancelRunningTaskRepliesWithoutErrorAndStopsProgress() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下折叠伞的库存"))
        advanceTimeBy(50)
        runner.onEvent(JsonValue.of("type" to "session.delegation.cancel", "event_id" to "e_cancel", "delegation_id" to "cancel_3", "target_delegation_id" to "task_1"))
        advanceTimeBy(5_000)
        val reply = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("cancel_3", reply["delegation_id"]?.string)
        assertNull("all targets stopped: error must be omitted", reply["error"])
        assertTrue(reply["content"]?.string!!.contains("已停止"))
        assertEquals(TaskState.CANCELLED, runner.snapshot().single().state)
        assertTrue(sent.none { it["type"]?.string == "session.commentary.append" && it["delegation_id"]?.string == "task_1" })
    }

    @Test fun cancelCompletedTaskMustCarryRejectedError() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下黑色折叠伞的库存"))
        advanceTimeBy(5_000)
        runner.onEvent(JsonValue.of("type" to "session.delegation.cancel", "event_id" to "e_cancel", "delegation_id" to "cancel_4", "target_delegation_id" to "task_1"))
        val reply = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("cancel_4", reply["delegation_id"]?.string)
        assertEquals("rejected", reply["error"]?.get("outcome")?.string)
        assertTrue(reply["content"]?.string!!.contains("无法取消"))
    }

    @Test fun cancellingAnUpdateOperationResolvesThroughTheOperationGraph() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下折叠伞的库存"))
        advanceTimeBy(120)
        runner.onEvent(update("update_2", "task_1", "只看蓝色款"))
        advanceTimeBy(60)
        runner.onEvent(JsonValue.of("type" to "session.delegation.cancel", "event_id" to "e_c", "delegation_id" to "cancel_5", "target_delegation_id" to "update_2"))
        advanceTimeBy(5_000)
        val reply = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("cancel_5", reply["delegation_id"]?.string)
        assertNull(reply["error"])
        assertEquals(TaskState.CANCELLED, runner.snapshot().single().state)
    }

    @Test fun unknownTargetsProduceUnknownErrors() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(update("update_9", "nope", "改条件"))
        assertEquals("unknown", sent.last()["error"]?.get("outcome")?.string)
        runner.onEvent(JsonValue.of("type" to "session.delegation.cancel", "event_id" to "e_c", "delegation_id" to "cancel_9", "target_delegation_id" to "nope"))
        assertEquals("unknown", sent.last()["error"]?.get("outcome")?.string)
        runner.onEvent(JsonValue.of("type" to "session.delegation.get", "event_id" to "e_g", "delegation_id" to "get_9", "target_delegation_ids" to listOf("nope")))
        assertEquals("unknown", sent.last()["error"]?.get("outcome")?.string)
    }

    @Test fun missingItemAsksInstructionThenUpdateResumesUnderUpdateId() = runTest {
        val sent = ArrayList<JsonValue>()
        val states = ArrayList<TaskState>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, { s -> states.add(s.last().state) }, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下库存"))
        advanceTimeBy(1)
        val ask = sent.last { it["type"]?.string == "session.instruction.append" }
        assertEquals("task_1", ask["delegation_id"]?.string)
        assertTrue(ask["content"]?.string!!.contains("请询问用户"))
        assertEquals(TaskState.WAITING_INPUT, runner.snapshot().single().state)
        runner.onEvent(update("update_2", "task_1", "黑色折叠伞"))
        advanceTimeBy(5_000)
        val result = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("update_2", result["delegation_id"]?.string)
        assertTrue(result["content"]?.string!!.contains("12"))
        assertTrue(states.contains(TaskState.WAITING_INPUT))
        assertEquals(TaskState.COMPLETED, runner.snapshot().single().state)
    }

    @Test fun duplicateOperationIdsAreIgnored() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        val ev = created("task_1", "帮我查一下折叠伞的库存")
        runner.onEvent(ev)
        runner.onEvent(ev)
        advanceTimeBy(5_000)
        assertEquals(1, runner.snapshot().size)
        assertEquals(1, sent.count { it["type"]?.string == "session.commentary.append" })
    }

    // MARK: - ToolRouter

    private fun ctx() = ToolContext(DeviceInfo("Acme", "Phone X", "16", 36), Instant.parse("2026-12-31T04:00:00Z"), ZoneId.of("Asia/Shanghai"))

    @Test fun frontFunctionExecutesOnceAndReturnsViaSessionItemCreate() = runTest {
        val sent = ArrayList<JsonValue>()
        val calls = ArrayList<ToolCallView>()
        val router = ToolRouter(
            parentScope = backgroundScope, send = { sent.add(it) }, onCall = { calls.add(it) },
            toolContext = { ctx() }, workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val event = JsonValue.of(
            "type" to "session.event", "event_id" to "e1",
            "event" to JsonValue.of(
                "type" to "response.output_item.done",
                "item" to JsonValue.of("type" to "function_call", "name" to DemoTools.LOOKUP_STOCK, "call_id" to "call_1", "arguments" to "{\"item\":\"雨伞\",\"color\":\"黑色\"}", "status" to "completed"),
                "response_id" to "resp_1",
            ),
        )
        router.onSessionEvent(event)
        router.onSessionEvent(event) // duplicate call_id
        assertEquals(1, sent.size)
        assertEquals("session.item.create", sent[0]["type"]?.string)
        assertEquals("function_call_output", sent[0]["item"]?.get("type")?.string)
        assertEquals("call_1", sent[0]["item"]?.get("call_id")?.string)
        val out = JsonValue.parse(sent[0]["item"]?.get("output")?.string ?: "{}")!!
        assertEquals(7, out["stock"]?.int)
        assertEquals(ToolCallStatus.SENT, calls.last().status)
        assertTrue(sent.none { it["type"]?.string == "response.create" })
        router.close()
    }

    @Test fun unknownFrontFunctionStillReturnsStructuredError() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, {}, { ctx() }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        router.onSessionEvent(JsonValue.of("type" to "session.event", "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to "danger", "call_id" to "c1", "arguments" to "{}"))))
        assertEquals(1, sent.size)
        val out = JsonValue.parse(sent[0]["item"]?.get("output")?.string ?: "{}")!!
        assertEquals("unknown_tool", out["code"]?.string)
        router.close()
    }

    @Test fun requestUserInputIsNeverExecutedOrAnswered() = runTest {
        val sent = ArrayList<JsonValue>()
        val calls = ArrayList<ToolCallView>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, { calls.add(it) }, { ctx() }, allowedBackendTools = { setOf(DemoTools.CALCULATE) }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        val ev = JsonValue.of(
            "type" to "response.event", "delegation_id" to "auto_1",
            "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to "request_user_input", "call_id" to "ask_1", "arguments" to "{\"question\":\"几件？\"}"), "response_id" to "resp_1"),
        )
        router.onResponseEvent(ev, proactiveActive = false)
        router.onResponseEvent(JsonValue.of("type" to "response.event", "delegation_id" to "auto_1", "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_1"))), proactiveActive = false)
        assertTrue(sent.isEmpty())
        assertEquals(ToolCallStatus.IGNORED, calls.single().status)
        router.close()
    }

    @Test fun autoDelegatedBackendFunctionReturnsOutputWithoutResponseCreate() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, {}, { ctx() }, allowedBackendTools = { setOf(DemoTools.LOOKUP_STOCK) }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        router.onResponseEvent(JsonValue.of(
            "type" to "response.event", "delegation_id" to "auto_1",
            "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to DemoTools.LOOKUP_STOCK, "call_id" to "call_b1", "arguments" to "{\"item\":\"折叠伞\"}"), "response_id" to "resp_b1"),
        ))
        router.onResponseEvent(JsonValue.of(
            "type" to "response.event", "delegation_id" to "auto_1",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_b1")),
        ))
        assertEquals(1, sent.size)
        assertEquals("response.item.create", sent[0]["type"]?.string)
        assertEquals("call_b1", sent[0]["item"]?.get("call_id")?.string)
        assertTrue(sent.none { it["type"]?.string == "response.create" })
        router.close()
    }

    @Test fun proactiveBackendFunctionSendsOneContinuationAfterOutputsAndCompletion() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, {}, { ctx() }, allowedBackendTools = { setOf(DemoTools.CALCULATE) }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        router.onResponseEvent(JsonValue.of(
            "type" to "response.event",
            "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to DemoTools.CALCULATE, "call_id" to "call_p1", "arguments" to "{\"expression\":\"1+2\"}"), "response_id" to "resp_p1"),
        ), proactiveActive = true)
        assertTrue("completion not seen yet: no continuation", sent.none { it["type"]?.string == "response.create" })
        router.onResponseEvent(JsonValue.of(
            "type" to "response.event",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_p1")),
        ), proactiveActive = true)
        assertEquals(2, sent.size)
        assertEquals("response.item.create", sent[0]["type"]?.string)
        assertEquals("response.create", sent[1]["type"]?.string)
        // A duplicate completed event must not send a second continuation.
        router.onResponseEvent(JsonValue.of("type" to "response.event", "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_p1"))), proactiveActive = true)
        assertEquals(1, sent.count { it["type"]?.string == "response.create" })
        router.close()
    }

    @Test fun updateUsesNewestConditionInsteadOfOldContext() = runTest {
        val sent = ArrayList<JsonValue>()
        val runner = DemoClientTaskRunner(backgroundScope, { sent.add(it) }, {}, stepDelayMs = 100)
        runner.onEvent(created("task_1", "帮我查一下黑色折叠伞的库存"))
        advanceTimeBy(50)
        runner.onEvent(update("update_2", "task_1", "把黑色改成蓝色"))
        advanceTimeBy(5_000)
        val blue = sent.last { it["type"]?.string == "session.commentary.append" }
        assertTrue(blue["content"]?.string!!.contains("蓝色"))
        assertTrue(blue["content"]?.string!!.contains("4"))
        assertEquals("蓝色", runner.snapshot().single().color)

        // Old context still mentions 折叠伞/黑色; the new summary asks for 水杯 and must win.
        val withOldContext = update("update_3", "task_1", "把折叠伞改成水杯").let { ev ->
            ev.merging(JsonValue.of("context" to JsonValue.of("messages" to listOf(JsonValue.of("content" to "之前查的是黑色折叠伞")))))
        }
        runner.onEvent(withOldContext)
        advanceTimeBy(5_000)
        val cup = sent.last { it["type"]?.string == "session.commentary.append" }
        assertEquals("水杯", runner.snapshot().single().item)
        assertTrue(cup["content"]?.string!!.contains("水杯"))
        assertTrue(!cup["content"]?.string!!.contains("折叠伞"))
    }

    @Test fun undeclaredFrontToolIsNotExecuted() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(
            backgroundScope, { sent.add(it) }, {}, { ctx() },
            allowedFrontTools = { setOf(DemoTools.GET_CURRENT_TIME) },
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        router.onSessionEvent(JsonValue.of(
            "type" to "session.event",
            "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of(
                "type" to "function_call", "name" to DemoTools.LOOKUP_STOCK, "call_id" to "call_x",
                "arguments" to "{\"item\":\"折叠伞\",\"color\":\"黑色\"}", "status" to "completed",
            )),
        ))
        assertEquals(1, sent.size)
        val out = JsonValue.parse(sent[0]["item"]?.get("output")?.string ?: "{}")!!
        assertEquals("unknown_tool", out["code"]?.string)
        assertNull("undeclared tool must not return stock data", out["stock"])
        router.close()
    }

    @Test fun proactiveTextRoundWithoutCallsDoesNotContinue() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, {}, { ctx() }, allowedBackendTools = { setOf(DemoTools.CALCULATE) }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        router.onResponseEvent(JsonValue.of(
            "type" to "response.event",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_t1", "usage" to JsonValue.of("input_tokens" to 20, "output_tokens" to 14, "total_tokens" to 34))),
        ), proactiveActive = true)
        assertTrue("a plain text round must not trigger response.create", sent.none { it["type"]?.string == "response.create" })
        router.close()
    }

    @Test fun failedBackendResponseDoesNotContinue() = runTest {
        val sent = ArrayList<JsonValue>()
        val router = ToolRouter(backgroundScope, { sent.add(it) }, {}, { ctx() }, allowedBackendTools = { setOf(DemoTools.CALCULATE) }, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        router.onResponseEvent(JsonValue.of("type" to "response.event", "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to DemoTools.CALCULATE, "call_id" to "call_p2", "arguments" to "{\"expression\":\"1+2\"}"), "response_id" to "resp_p2")), proactiveActive = true)
        router.onResponseEvent(JsonValue.of("type" to "response.event", "event" to JsonValue.of("type" to "response.failed", "response" to JsonValue.of("id" to "resp_p2", "error" to JsonValue.of("message" to "boom")))), proactiveActive = true)
        router.onResponseEvent(JsonValue.of("type" to "response.event", "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_p2"))), proactiveActive = true)
        assertTrue(sent.none { it["type"]?.string == "response.create" })
        router.close()
    }
}
