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
    var screenAfterFirstRead: String? = null
    val pages = mutableMapOf<String, String>()
    val results = mutableMapOf<String, ToolReply>()
    val calls = mutableListOf<Pair<String, JsonObject>>()

    override fun notReady(): String? = ready

    override fun specs(): List<ToolSpec> = PhoneAgent.OFFERED.map { ToolSpec(it, "does $it") }

    override suspend fun call(tool: String, args: JsonObject): ToolReply {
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

        fun screen(app: String, vararg nodes: Pair<String, String>, more: String = ""): String =
            buildString {
                appendLine("note:flags")
                appendLine("screen:1080x2400 density:420 orientation:portrait")
                append(window("SYSTEM", "com.android.systemui", focused = false, listOf(CLOCK), "s1"))
                val rows = nodes.map { (id, text) -> "$id\tTextView\t$text\t-\t-\t0,0,10,10\ton,clk" }
                append(window("APPLICATION", app, focused = true, rows, nodes.joinToString("\n") { it.first }))
                append(more)
            }.trimEnd()

        fun window(type: String, app: String, focused: Boolean, rows: List<String>, tree: String): String =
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
    val noted = mutableListOf<String>()
    val plans = mutableListOf<List<PlanItem>>()
    val trees = mutableListOf<List<TreeLine>>()

    override fun step(step: AgentStep) { steps += step }
    override fun waitingForApproval(waiting: Boolean) { this.waiting += waiting }
    override fun archived(skillName: String) { archivedAs = skillName }
    override fun noted(text: String) { noted += text }
    override fun planned(plan: List<PlanItem>) { plans += plan }
    override fun mapped(tree: List<TreeLine>) { trees += tree }
    override fun takeNotes(): List<String> = notes.toList().also { notes.clear() }
}

@DisplayName("PhoneAgent offline read-only profile")
class PhoneAgentTest {
    private val phone = FakePhone()
    private val events = Recorder()
    private val asked = mutableListOf<List<ChatMessage>>()
    private val replies = ArrayDeque<ChatApiResult>()
    private var allowApps = true
    private val gated = mutableListOf<String>()
    private val denied = mutableSetOf<String>()

    private fun says(vararg json: String) = json.forEach { replies += ChatApiResult(ok = true, content = it) }

    private suspend fun run(goal: String = "读取当前页面并整理信息"): AgentOutcome {
        val brain = AgentBrain { messages ->
            asked += messages
            replies.removeFirstOrNull() ?: ChatApiResult(ok = true, content = done)
        }
        val gate = object : AppGate {
            private val answered = mutableMapOf("com.android.launcher" to true)
            override fun settled(packageName: String): Boolean? = answered[packageName]
            override suspend fun ask(packageName: String): Boolean {
                gated += packageName
                return (allowApps && packageName !in denied).also { answered[packageName] = it }
            }
        }
        return PhoneAgent(phone, brain, gate, events, pause = {}).run(goal)
    }

    private val look = """{"action":"get_screen_state","args":{}}"""
    private val open = """{"action":"open_app","args":{"package_id":"com.sankuai.meituan"}}"""
    private val scroll = """{"action":"scroll","args":{"direction":"down"}}"""
    private val done = """{"action":"done","args":{"ok":true,"summary":"页面信息已整理"}}"""

    @Test
    fun `without accessibility service nothing is attempted`() = runTest {
        phone.ready = InAppTools.NEEDS_ACCESSIBILITY
        assertEquals(AgentOutcome(RunStatus.FAILED, InAppTools.NEEDS_ACCESSIBILITY), run())
        assertTrue(phone.calls.isEmpty())
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `only read only navigation tools are offered`() {
        val allowed = setOf(
            "open_app", "shadow_open_app", "scroll", "scroll_to_node", "press_back", "press_home",
            "get_screen_state", "list_apps", "task_status", "wait_for_idle", "wait_for_node",
        )
        assertEquals(allowed, PhoneAgent.OFFERED)
        val forbidden = setOf(
            "click_node", "tap_node", "long_click_node", "tap_text", "type_append_text",
            "type_insert_text", "type_replace_text", "type_clear_text", "vault_fill",
            "system_autofill", "open_uri", "swipe", "skill_run", "vault_list_slots",
        )
        assertTrue(forbidden.intersect(PhoneAgent.OFFERED).isEmpty())
    }

    @Test
    fun `saved skills are neither replayed nor shown to the model`() = runTest {
        phone.skillRun = "status: done\nskill: old skill"
        phone.skillOpens = listOf("com.sankuai.meituan")
        says(done)
        assertEquals(RunStatus.DONE, run().status)
        assertTrue(phone.called("skill_run").isEmpty())
        assertFalse(asked.first().first().text.contains("Saved skills"))
        assertFalse(asked.first().first().text.contains("点{{店名}}外卖"))
        assertEquals("false", (phone.called("task_end").single()["success"] as JsonPrimitive).content)
        assertEquals("", events.archivedAs)
    }

    @Test
    fun `app launch requires the target app approval`() = runTest {
        allowApps = false
        says(open, done)
        val outcome = run()
        assertEquals(RunStatus.STOPPED, outcome.status)
        assertTrue(outcome.result.contains("美团"))
        assertTrue(phone.called("open_app").isEmpty())
        assertTrue("com.sankuai.meituan" in gated)
    }

    @Test
    fun `scroll requires approval for the actual foreground app`() = runTest {
        phone.screenText = FakePhone.screen("com.sankuai.meituan", "n1" to "订单列表")
        allowApps = false
        says(scroll)
        val outcome = run()
        assertEquals(RunStatus.STOPPED, outcome.status)
        assertTrue(phone.called("scroll").isEmpty())
        assertTrue("com.sankuai.meituan" in gated)
    }

    @Test
    fun `unknown foreground package fails closed before scrolling`() = runTest {
        phone.screenText = "screen:unknown"
        says(scroll)
        val outcome = run()
        assertEquals(RunStatus.STOPPED, outcome.status)
        assertTrue(outcome.result.contains("前台应用"))
        assertTrue(phone.called("scroll").isEmpty())
    }

    @Test
    fun `a newly foregrounded unapproved app stops the next navigation action`() = runTest {
        phone.screenText = FakePhone.screen("com.eg.pay", "x1" to "收银台")
        denied += "com.eg.pay"
        says(scroll)
        val outcome = run()
        assertEquals(RunStatus.STOPPED, outcome.status)
        assertTrue(outcome.result.contains("com.eg.pay"))
        assertTrue(phone.called("scroll").isEmpty())
    }

    @Test
    fun `approved app can be read and scrolled but not interacted with`() = runTest {
        phone.screenText = FakePhone.screen("com.sankuai.meituan", "n1" to "订单列表")
        says(look, scroll, done)
        val outcome = run()
        assertEquals(RunStatus.DONE, outcome.status)
        assertTrue(phone.called("get_screen_state").isNotEmpty())
        assertEquals(1, phone.called("scroll").size)
        assertTrue(phone.called("click_node").isEmpty())
        assertTrue(phone.called("type_append_text").isEmpty())
    }

    @Test
    fun `click and type instructions from the model are rejected at the tool allowlist`() = runTest {
        val click = """{"action":"click_node","args":{"node_id":"n1"}}"""
        val type = """{"action":"type_append_text","args":{"node_id":"n1","text":"submit"}}"""
        says(click, type, done)
        assertEquals(RunStatus.DONE, run().status)
        assertTrue(phone.called("click_node").isEmpty())
        assertTrue(phone.called("type_append_text").isEmpty())
        assertTrue(asked.any { messages -> messages.last().text.contains("no tool named click_node") })
        assertTrue(asked.any { messages -> messages.last().text.contains("no tool named type_append_text") })
    }

    @Test
    fun `model cannot invoke skill replay even when it names the tool`() = runTest {
        val skill = """{"action":"skill_run","args":{"utterance":"旧技能"}}"""
        says(skill, done)
        assertEquals(RunStatus.DONE, run().status)
        assertTrue(phone.called("skill_run").isEmpty())
        assertTrue(asked.any { messages -> messages.last().text.contains("no tool named skill_run") })
    }

    @Test
    fun `screen is reread before a scroll and after the navigation action`() = runTest {
        phone.screenText = FakePhone.screen("com.sankuai.meituan", "n1" to "订单列表")
        says(scroll, done)
        assertEquals(RunStatus.DONE, run().status)
        assertTrue(phone.called("get_screen_state").size >= 2)
        assertEquals(1, phone.called("scroll").size)
    }

    @Test
    fun `local read only tasks do not archive executable skills`() = runTest {
        says(scroll, done)
        assertEquals(RunStatus.DONE, run().status)
        val end = phone.called("task_end").single()
        assertEquals("false", (end["success"] as JsonPrimitive).content)
        assertEquals("", events.archivedAs)
    }

    @Test
    fun `a model handover and a model failure remain available`() = runTest {
        says("""{"action":"hand_over","args":{"reason":"需要登录"}}""")
        assertEquals(AgentOutcome(RunStatus.HANDED_OVER, "需要登录"), run())
        says("""{"action":"fail","args":{"reason":"没有安装应用"}}""")
        assertEquals(AgentOutcome(RunStatus.FAILED, "没有安装应用"), run())
    }

    @Test
    fun `a model reply error ends the task without exposing credentials`() = runTest {
        replies += ChatApiResult(ok = false, error = "HTTP 401: Incorrect API key provided: sk-ab****wxyz")
        val outcome = run()
        assertEquals(RunStatus.FAILED, outcome.status)
        assertFalse(outcome.result.contains("sk-"))
        assertTrue(outcome.result.contains("密钥"))
    }
}
