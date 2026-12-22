package com.danielealbano.androidremotecontrolmcp.services.agent

import com.danielealbano.androidremotecontrolmcp.services.chat.ChatApiResult
import com.danielealbano.androidremotecontrolmcp.services.chat.ChatMessage
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** The phone as the agent sees it in these tests: scripted tool results and a record of every call. */
internal class FakePhone : AgentTools {
    var ready: String? = null
    var skillRun = "status: no_match"
    var screenText = screen("com.android.launcher", "n1" to "美团")
    var taskEnd = "No skill saved."
    var skillOpens = emptyList<String>()

    /** What the screen turns into once the model has read it (a page that finished loading). */
    var screenAfterFirstRead: String? = null

    /** Further pages of the screen, by cursor. */
    val pages = mutableMapOf<String, String>()
    val results = mutableMapOf<String, ToolReply>()
    val calls = mutableListOf<Pair<String, JsonObject>>()

    override fun notReady(): String? = ready

    override fun specs(): List<ToolSpec> = PhoneAgent.OFFERED.map { ToolSpec(it, "does $it") }

    override suspend fun call(
        tool: String,
        args: JsonObject,
    ): ToolReply {
        calls += tool to args
        return when (tool) {
            "skill_run" -> ToolReply(skillRun)
            "get_screen_state" -> readScreen(args)
            "task_end" -> ToolReply(taskEnd)
            else -> results[tool] ?: ToolReply("ok")
        }
    }

    override fun appName(packageName: String): String = if (packageName == "com.sankuai.meituan") "美团" else packageName

    override fun skills(): List<String> = listOf("点{{店名}}外卖")

    override fun skillApps(nameOrRequest: String): List<String> = skillOpens

    private fun readScreen(args: JsonObject): ToolReply {
        val cursor = (args["cursor"] as? JsonPrimitive)?.content
        val shown = if (cursor == null) screenText else pages[cursor]
        if (cursor == null) screenAfterFirstRead?.let { screenText = it }
        return ToolReply(shown ?: "note:invalid cursor")
    }

    fun called(tool: String): List<JsonObject> = calls.filter { it.first == tool }.map { it.second }

    companion object {
        private const val CLOCK = "s1\tTextView\t12:00\t-\t-\t0,0,10,10\ton"

        /** The app's window comes second, after the status bar's, as on a real phone. */
        fun screen(
            app: String,
            vararg nodes: Pair<String, String>,
            more: String = "",
        ): String =
            buildString {
                appendLine("note:flags")
                appendLine("screen:1080x2400 density:420 orientation:portrait")
                append(window("SYSTEM", "com.android.systemui", focused = false, listOf(CLOCK), "s1"))
                val rows = nodes.map { (id, text) -> "$id\tTextView\t$text\t-\t-\t0,0,10,10\ton,clk" }
                append(window("APPLICATION", app, focused = true, rows, nodes.joinToString("\n") { it.first }))
                append(more)
            }.trimEnd()

        fun window(
            type: String,
            app: String,
            focused: Boolean,
            rows: List<String>,
            tree: String,
        ): String =
            buildString {
                appendLine("--- window:1 type:$type pkg:$app title:Main page layer:1 focused:$focused ---")
                appendLine("node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags")
                rows.forEach(::appendLine)
                appendLine("hierarchy:")
                appendLine(tree)
            }
    }
}

internal class Recorder : AgentEvents {
    val steps = mutableListOf<AgentStep>()
    val waiting = mutableListOf<Boolean>()
    var archivedAs = ""
    val notes = ArrayDeque<String>()

    override fun step(step: AgentStep) {
        steps += step
    }

    override fun waitingForApproval(waiting: Boolean) {
        this.waiting += waiting
    }

    override fun archived(skillName: String) {
        archivedAs = skillName
    }

    val noted = mutableListOf<String>()

    override fun noted(text: String) {
        noted += text
    }

    val plans = mutableListOf<List<PlanItem>>()
    val trees = mutableListOf<List<TreeLine>>()

    override fun planned(plan: List<PlanItem>) {
        plans += plan
    }

    override fun mapped(tree: List<TreeLine>) {
        trees += tree
    }

    override fun takeNotes(): List<String> = notes.toList().also { notes.clear() }
}

@DisplayName("PhoneAgent")
class PhoneAgentTest {
    private val phone = FakePhone()
    private val events = Recorder()
    private val asked = mutableListOf<List<ChatMessage>>()
    private val replies = ArrayDeque<ChatApiResult>()
    private var allowApps = true
    private val gated = mutableListOf<String>()
    private val denied = mutableSetOf<String>()

    private fun says(vararg json: String) = json.forEach { replies += ChatApiResult(ok = true, content = it) }

    private suspend fun run(goal: String = "帮我点一杯蜜雪冰城"): AgentOutcome {
        val brain =
            AgentBrain { messages ->
                asked += messages
                replies.removeFirstOrNull() ?: ChatApiResult(ok = true, content = look)
            }
        val gate =
            object : AppGate {
                private val answered = mutableMapOf("com.android.launcher" to true)

                override fun settled(packageName: String): Boolean? = answered[packageName]

                override suspend fun ask(packageName: String): Boolean {
                    gated += packageName
                    return (allowApps && packageName !in denied).also { answered[packageName] = it }
                }
            }
        return PhoneAgent(phone, brain, gate, events, pause = {}).run(goal)
    }

    /** What a model that never gets anywhere keeps answering. */
    private val look = """{"action":"get_screen_state","args":{}}"""
    private val open = """{"thought":"先打开美团","action":"open_app","args":{"package_id":"com.sankuai.meituan"}}"""
    private val done = """{"action":"done","args":{"ok":true,"summary":"已经加到购物车","skill_params":{"店名":"蜜雪冰城"}}}"""

    @Test
    fun `without the accessibility service nothing is tried and the user is told what to switch on`() =
        runTest {
            phone.ready = InAppTools.NEEDS_ACCESSIBILITY
            assertEquals(AgentOutcome(RunStatus.FAILED, InAppTools.NEEDS_ACCESSIBILITY), run())
            assertTrue(phone.calls.isEmpty())
            assertTrue(asked.isEmpty())
        }

    @Test
    fun `the model opens an app and scrolls, while successful tasks are not archived as skills`() =
        runTest {
            says(open, """{"action":"scroll","args":{"direction":"down"}}""", done)
            val outcome = run()
            assertEquals(RunStatus.DONE, outcome.status)
            assertEquals(1, phone.called("open_app").size)
            assertEquals(1, phone.called("scroll").size)
            assertEquals("", events.archivedAs)
            assertEquals("false", (phone.called("task_end").single()["success"] as JsonPrimitive).content)
        }

    @Test
    fun `the screen is read again after anything that changes it, so the model need not ask`() =
        runTest {
            says(open, done)
            run()
            assertEquals(2, phone.called("get_screen_state").size)
            val afterOpen = asked[1].last().text
            assertTrue(afterOpen.startsWith("Result of open_app: ok"))
            assertTrue(afterOpen.contains("n1\tTextView\t美团"))
        }

    @Test
    fun `only the newest screen is sent in full`() =
        runTest {
            says(open, """{"action":"scroll","args":{"direction":"down"}}""", done)
            run()
            val last = asked.last()
            val observations = last.filter { it.role == "user" }.drop(1)
            assertTrue(observations.first().text
                    .contains("(an earlier screen, omitted)"))
            assertFalse(observations.first().text
                    .contains("TextView"))
            assertTrue(observations.last().text
                    .contains("TextView"))
        }

    @Test
    fun `destructive and interactive tools are not on offer`() {
        val forbidden =
            setOf(
                "click_node",
                "tap_node",
                "long_click_node",
                "tap_text",
                "type_append_text",
                "type_insert_text",
                "type_replace_text",
                "type_clear_text",
                "vault_fill",
                "system_autofill",
                "swipe",
                "open_uri",
                "skill_run",
                "vault_list_slots",
            )
        assertTrue(forbidden.intersect(PhoneAgent.OFFERED).isEmpty())
        assertTrue("scroll" in PhoneAgent.OFFERED)
        assertTrue("get_screen_state" in PhoneAgent.OFFERED)
    }

    @Test
    fun `an app the user does not allow is not opened and the task stops`() =
        runTest {
            allowApps = false
            says(open)
            val outcome = run()
            assertEquals(RunStatus.STOPPED, outcome.status)
            assertTrue(outcome.result.contains("美团"))
            assertTrue(phone.called("open_app").isEmpty())
        }

    @Test
    fun `a captcha is handed to the user before any navigation action`() =
        runTest {
            phone.screenText = FakePhone.screen("com.sankuai.meituan", "c1" to "请向右滑动滑块验证")
            says("""{"action":"scroll","args":{"direction":"down"}}""")
            val outcome = run()
            assertEquals(RunStatus.HANDED_OVER, outcome.status)
            assertTrue(phone.called("scroll").isEmpty())
        }

    @Test
    fun `the model can hand over or give up itself`() =
        runTest {
            says("""{"action":"hand_over","args":{"reason":"需要登录"}}""")
            assertEquals(AgentOutcome(RunStatus.HANDED_OVER, "需要登录"), run())
            says("""{"action":"fail","args":{"reason":"没装这个应用"}}""")
            assertEquals(AgentOutcome(RunStatus.FAILED, "没装这个应用"), run())
        }

    @Test
    fun `an unreadable reply is asked again, and three in a row end the task`() =
        runTest {
            says("我想想……", done)
            assertEquals(RunStatus.DONE, run().status)
            assertTrue(
                asked
                    .last()
                    .last()
                    .text
                    .contains("exactly one JSON object"),
            )
            says("一", "二", "三")
            val outcome = run()
            assertEquals(RunStatus.FAILED, outcome.status)
            assertTrue(outcome.result.contains("看不懂"))
        }

    @Test
    fun `a tool that is not on offer is refused and the model told`() =
        runTest {
            says("""{"action":"delete_file","args":{"path":"/sdcard/a"}}""", done)
            assertEquals(RunStatus.DONE, run().status)
            assertTrue(phone.called("delete_file").isEmpty())
            assertTrue(
                asked
                    .last()
                    .last()
                    .text
                    .contains("no tool named delete_file"),
            )
        }

    @Test
    fun `a model that does not answer ends the task with the reason`() =
        runTest {
            replies += ChatApiResult(ok = false, error = "HTTP 500: boom")
            val outcome = run()
            assertEquals(RunStatus.FAILED, outcome.status)
            assertTrue(outcome.result.contains("HTTP 500"))
        }

    @Test
    fun `a task that never finishes is stopped after the step limit`() =
        runTest {
            val outcome = run()
            assertEquals(AgentOutcome(RunStatus.FAILED, PhoneAgent.OUT_OF_STEPS), outcome)
            assertEquals(PhoneAgent.MAX_STEPS, asked.size)
        }

    @Test
    fun `a plan is kept in front of the model with its progress, and gives a long task more room`() =
        runTest {
            val plan = """{"action":"plan","args":{"steps":["打开美团，看到首页","进入拼好饭，看到商品列表","记下商品"]}}"""
            says(plan, """{"step":1,"action":"open_app","args":{"package_id":"com.sankuai.meituan"}}""")
            val outcome = run("看看今天的拼好饭")
            assertEquals(RunStatus.FAILED, outcome.status)
            assertEquals(PhoneAgent.MAX_STEPS + 3 * 12, asked.size)
            assertTrue(asked[1].last().text
                    .contains("Plan saved"))
            val board = asked[2].last().text
            assertTrue(board.contains("[now] 1. 打开美团，看到首页"))
            assertTrue(board.contains("[todo] 2. 进入拼好饭，看到商品列表"))
            assertEquals("定计划：1.打开美团，看到首页；2.进入拼好饭，看到商品列表；3.记下商品", events.steps.first().label)
            assertTrue(events.steps.any { it.label == "第1步：打开美团，看到首页" })
        }

    @Test
    fun `what the model writes down outlives the screen it was on`() =
        runTest {
            says(
                open,
                """{"action":"note","args":{"text":"蜜雪冰城 柠檬水 ¥3.9"}}""",
                """{"action":"press_back","args":{}}""",
                done,
            )
            run()
            assertTrue(asked[2].last().text.endsWith("Noted.\n\nNotes you wrote:\n- 蜜雪冰城 柠檬水 ¥3.9"))
            assertTrue(
                asked
                    .last()
                    .last()
                    .text
                    .contains("- 蜜雪冰城 柠檬水 ¥3.9"),
            )
            assertTrue(events.steps.any { it.label == "记下：蜜雪冰城 柠檬水 ¥3.9" })
        }

    @Test
    fun `the harness speaks up when the model acts without a plan or goes in circles`() =
        runTest {
            run()
            val said = asked.flatMap { messages -> messages.map { it.text } }
            assertTrue(said.any { it.contains("Harness: " + Planner.REPEATING) })
            assertTrue(said.any { it.contains("Harness: " + Planner.NO_PLAN) })
        }

    @Test
    fun `turns long past are folded into a line each`() =
        runTest {
            says(open)
            run()
            val last = asked.last()
            val opening = last[1].text
            val folded = "Earlier steps (their screens are gone):\n1. open_app -> Result of open_app: ok"
            assertTrue(opening.contains(folded))
            assertEquals(2 + 2 * 8, last.size)
        }

    @Test
    fun `a lookup is saved to end in a reading, with the detours the model names left out`() =
        runTest {
            says(
                open,
                """{"action":"note","args":{"text":"柠檬水 ¥3.9"}}""",
                """{"action":"done","args":{"ok":true,"summary":"柠檬水 ¥3.9","skill_drop":[2,3]}}""",
            )
            run("看看今天的拼好饭")
            val end = phone.called("task_end").single()
            assertEquals("true", (end["then_read"] as JsonPrimitive).content)
            assertEquals("[2,3]", end["drop"].toString())
            assertEquals(listOf("柠檬水 ¥3.9"), events.noted)
        }

    @Test
    fun `the reading begins once, notes persist, and scroll stays available`() =
        runTest {
            phone.results["task_status"] = ToolReply("goal: 看看拼好饭; steps: 2\n1. 打开美团\n2. 列表")
            says(
                open,
                """{"action":"note","args":{"text":"冰粉 ¥1.9 起"}}""",
                """{"action":"scroll","args":{"direction":"down"}}""",
                """{"action":"note","args":{"text":"冰粉：小份 ¥1.9，大份 ¥4.9"}}""",
                done,
            )
            run("看看拼好饭")
            assertEquals(1, phone.called("task_status").size)
            assertTrue(
                asked
                    .first()
                    .first()
                    .text
                    .contains("READ-ONLY MODE"),
            )
            assertEquals(1, phone.called("scroll").size)
        }

    @Test
    fun `a jump to a place the task has not been to is refused with the places it can jump to`() =
        runTest {
            says("""{"at":"拼好饭","action":"goto","args":{"at":"拼好饭 > 汉堡披萨"}}""", done)
            run("看看拼好饭")
            assertTrue(phone.called("task_goto").isEmpty())
            assertTrue(
                asked
                    .last()
                    .last()
                    .text
                    .contains("Places you can jump to: 拼好饭."),
            )
        }

    @Test
    fun `an app is opened at its first screen, which is where a replay of the task will start it`() =
        runTest {
            says(open, done)
            run()
            assertEquals("true", (phone.called("open_app").single()["fresh"] as JsonPrimitive).content)
        }

    @Test
    fun `repeating the same navigation action brings a loop hint`() =
        runTest {
            val scroll = """{"action":"scroll","args":{"direction":"down"}}"""
            says(scroll, look, scroll, look, scroll)
            run()
            val said = asked.flatMap { messages -> messages.map { it.text } }
            assertTrue(said.any { it.contains("Harness: " + Planner.CIRCLING) })
        }

    @Test
    fun `what the user adds while it runs reaches the model at the next step`() =
        runTest {
            says(open, done)
            events.notes += "要少冰"
            run()
            assertTrue(asked.first()[1].text
                    .contains("The user adds: 要少冰"))
            assertTrue(events.notes.isEmpty())
        }

    @Test
    fun `a failed scroll is shown as a failed step and the model sees why`() =
        runTest {
            phone.results["scroll"] = ToolReply("scroll failed", isError = true)
            says("""{"action":"scroll","args":{"direction":"down"}}""", done)
            run()
            assertFalse(events.steps.single().ok)
            assertTrue(
                asked
                    .last()
                    .last()
                    .text
                    .contains("scroll failed"),
            )
        }

    @Test
    fun `an app the task wanders into without being allowed stops before scrolling it`() =
        runTest {
            denied += "com.eg.pay"
            phone.screenAfterFirstRead = FakePhone.screen("com.eg.pay", "x1" to "收银台")
            says(look, """{"action":"scroll","args":{"direction":"down"}}""")
            val outcome = run()
            assertEquals(RunStatus.STOPPED, outcome.status)
            assertTrue(outcome.result.contains("com.eg.pay"))
            assertTrue(phone.called("scroll").isEmpty())
        }

    @Test
    fun `saved skills are not replayed and do not appear in the model prompt`() =
        runTest {
            phone.skillRun = "status: done"
            phone.skillOpens = listOf("com.sankuai.meituan")
            says(done)
            assertEquals(RunStatus.DONE, run().status)
            assertTrue(phone.called("skill_run").isEmpty())
            assertFalse(
                asked
                    .first()
                    .first()
                    .text
                    .contains("点{{店名}}外卖"),
            )
            assertEquals("false", (phone.called("task_end").single()["success"] as JsonPrimitive).content)
        }

    @Test
    fun `what a service says in its error is not kept, only what went wrong`() =
        runTest {
            replies += ChatApiResult(ok = false, error = "HTTP 401: Incorrect API key provided: sk-ab****wxyz")
            val outcome = run()
            assertEquals(RunStatus.FAILED, outcome.status)
            assertFalse(outcome.result.contains("sk-"))
            assertTrue(outcome.result.contains("密钥"))
        }

    @Test
    fun `a reply that cannot be used now and then does not end the task, only three in a row do`() =
        runTest {
            says("一", look, "二", look, "三", look, done)
            assertEquals(RunStatus.DONE, run().status)
        }

    @Test
    fun `scroll requires approval for the actual foreground app`() =
        runTest {
            phone.screenText = FakePhone.screen("com.sankuai.meituan", "n1" to "订单列表")
            allowApps = false
            says("""{"action":"scroll","args":{"direction":"down"}}""")
            val outcome = run()
            assertEquals(RunStatus.STOPPED, outcome.status)
            assertTrue(phone.called("scroll").isEmpty())
            assertTrue("com.sankuai.meituan" in gated)
        }

    @Test
    fun `unknown foreground package fails closed before scrolling`() =
        runTest {
            phone.screenText = "screen:unknown"
            says("""{"action":"scroll","args":{"direction":"down"}}""")
            val outcome = run()
            assertEquals(RunStatus.STOPPED, outcome.status)
            assertTrue(outcome.result.contains("前台应用"))
            assertTrue(phone.called("scroll").isEmpty())
        }

    @Test
    fun `click and type tool calls are rejected before reaching the phone`() =
        runTest {
            says(
                """{"action":"click_node","args":{"node_id":"n1"}}""",
                """{"action":"type_append_text","args":{"node_id":"n1","text":"submit"}}""",
                done,
            )
            assertEquals(RunStatus.DONE, run().status)
            assertTrue(phone.called("click_node").isEmpty())
            assertTrue(phone.called("type_append_text").isEmpty())
            assertTrue(asked.any { it.last().text
                    .contains("no tool named click_node") })
            assertTrue(asked.any { it.last().text
                    .contains("no tool named type_append_text") })
        }
}
