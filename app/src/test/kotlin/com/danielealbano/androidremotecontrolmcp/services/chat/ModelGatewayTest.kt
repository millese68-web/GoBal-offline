package com.danielealbano.androidremotecontrolmcp.services.chat

import com.danielealbano.androidremotecontrolmcp.data.model.ModelChoice
import com.danielealbano.androidremotecontrolmcp.data.model.ModelProvider
import com.danielealbano.androidremotecontrolmcp.data.model.ProviderKind
import com.danielealbano.androidremotecontrolmcp.data.repository.AssistSettingsRepository
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModelCatalog
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModelGate
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModels
import com.danielealbano.androidremotecontrolmcp.services.localmodel.ServerLaunch
import com.danielealbano.androidremotecontrolmcp.services.remote.RemoteChats
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("ModelGateway")
class ModelGatewayTest {
    private val provider = ModelProvider("p1", "测试", ProviderKind.OPENAI, "https://x.com/v1", "key", listOf("m1", "m2"))
    private val onPhone =
        ModelProvider(
            id = LocalModels.PROVIDER_ID,
            name = "本机模型",
            baseUrl = ServerLaunch.BASE_URL,
            models = listOf("glm-edge-4b-chat"),
        )
    private val loopback = mockk<PhoneMcpLoopbackClient>()
    private val settings =
        mockk<AssistSettingsRepository> { every { providers } returns flowOf(listOf(provider, onPhone)) }
    private val http = FakeHttp()
    private val remote = mockk<RemoteChats> { every { handles(any()) } returns false }
    private val local = mockk<LocalModelGate>()
    private val gateway = ModelGateway(loopback, settings, http, local, remote)

    @Test
    fun `the on-device model is woken before the request goes to it`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"本机"}}]}""")
            val result = gateway.chat(turns, ModelChoice(LocalModels.PROVIDER_ID, ""))
            assertEquals("本机", result.content)
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", http.calls.single().url)
            assertEquals(300_000, http.calls.single().timeoutMs)
            coVerify { local.wake("glm-edge-4b-chat") }
        }

    @Test
    fun `a text-only on-device model gets no pictures and a conversation cut to its window`() =
        runTest {
            coEvery { local.wake(any()) } returns null
            every { local.spec("glm-edge-4b-chat") } returns LocalModelCatalog.GLM_EDGE_4B
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"好"}}]}""")
            val picture =
                java.io.File
                    .createTempFile("pic", ".jpg")
                    .apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val history = (1..400).map { ChatMessage("user", "第${it}句话，说点什么吧") }
            val turns = history + ChatMessage("user", "看图", images = listOf(picture))
            gateway.chat(turns, ModelChoice(LocalModels.PROVIDER_ID, "glm-edge-4b-chat"))
            val body = http.calls.single().body
            assertFalse(body.contains("image_url"))
            assertFalse(body.contains("第1句话"))
            assertTrue(body.contains("看图"))
        }

    @Test
    fun `when the on-device model cannot wake the reason is returned and nothing is sent`() =
        runTest {
            coEvery { local.wake(any()) } returns "内存不够"
            val result = gateway.chatStream(turns, ModelChoice(LocalModels.PROVIDER_ID, "glm-edge-4b-chat")) {}
            assertFalse(result.ok)
            assertEquals("内存不够", result.error)
            assertTrue(http.calls.isEmpty())
        }

    @Test
    fun `probing the on-device model only looks at its files`() =
        runTest {
            every { local.installed("glm-edge-4b-chat") } returns true
            assertTrue(gateway.probe(onPhone))
            assertTrue(http.calls.isEmpty())
            coVerify(exactly = 0) { local.wake(any()) }
        }

    private val turns = listOf(ChatMessage("system", "s"), ChatMessage("user", "hi"))

    @Test
    fun `no choice resolves to the embedded local model and never uses loopback`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"本机模型"}}]}""")
            val result = gateway.chat(turns, ModelChoice.ON_DEVICE)
            assertEquals("本机模型", result.content)
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", http.calls.single().url)
            verify(exactly = 0) { loopback.chat(any(), any()) }
        }    @Test
    fun `a cloud provider choice is ignored and local model is used`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"本机"}}]}""")
            val result = gateway.chat(turns, ModelChoice("p1", "m2"))
            assertEquals("本机", result.content)
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", http.calls.single().url)
            assertTrue(http.calls.single().headers["Authorization"] == null)
        }    @Test
    fun `a blank or cloud model selection resolves to the first installed local model`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"ok"}}]}""")
            gateway.chat(turns, ModelChoice("p1", ""))
            assertTrue(http.calls.single().url.startsWith(ServerLaunch.BASE_URL))
            assertTrue(http.calls.single().body.contains("\\\"model\\\":\\\"glm-edge-4b-chat\\\""))
        }    @Test
    fun `http errors become readable failures`() =
        runTest {
            http.reply = HttpReply(401, """{"error":{"message":"invalid api key"}}""")
            val result = gateway.chat(turns, ModelChoice("p1", "m1"))
            assertFalse(result.ok)
            assertEquals("HTTP 401: invalid api key", result.error)
        }

    @Test
    fun `an unknown provider id does not fall back to loopback or cloud`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"本机"}}]}""")
            assertEquals("本机", gateway.chat(turns, ModelChoice("gone", "m")).content)
            assertTrue(http.calls.single().url.startsWith(ServerLaunch.BASE_URL))
            verify(exactly = 0) { loopback.chat(any(), any()) }
        }    @Test
    fun `cloud model listing is rejected without network access`() =
        runTest {
            assertTrue(gateway.listModels(provider).isFailure)
            assertTrue(http.calls.isEmpty())
        }    @Test
    fun `cloud provider key checks are disabled in offline build`() =
        runTest {
            val openRouter = provider.copy(baseUrl = "https://openrouter.ai/api/v1")
            assertTrue(gateway.listModels(openRouter).isFailure)
            assertTrue(http.calls.isEmpty())
        }    @Test
    fun `provider listing never probes a cloud endpoint`() =
        runTest {
            val commandCode = provider.copy(baseUrl = "https://api.commandcode.ai/provider/v1")
            assertTrue(gateway.listModels(commandCode).isFailure)
            assertTrue(http.calls.isEmpty())
        }    @Test
    fun `cloud provider probe is rejected without network access`() =
        runTest {
            val openRouter = provider.copy(baseUrl = "https://openrouter.ai/api/v1")
            assertFalse(gateway.probe(openRouter))
            assertTrue(http.calls.isEmpty())
        }    @Test
    fun `chatStream hands local deltas out as they arrive and returns the whole reply`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.lines =
                listOf(
                    "data: {\\\"choices\\\":[{\\\"delta\\\":{\\\"content\\\":\\\"你\\\"}}]}",
                    "",
                    "data: {\\\"choices\\\":[{\\\"delta\\\":{\\\"content\\\":\\\"好\\\"}}]}",
                    "data: [DONE]",
                )
            val deltas = mutableListOf<String>()
            val result = gateway.chatStream(turns, ModelChoice("p1", "m1")) { deltas += it }
            assertEquals(listOf("你", "好"), deltas)
            assertEquals(ChatApiResult(ok = true, content = "你好"), result)
            assertTrue(http.calls.single().url.startsWith(ServerLaunch.BASE_URL))
        }    @Test
    fun `chatStream keeps local reasoning out of the reply and returns it separately`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.lines =
                listOf(
                    "data: {\\\"choices\\\":[{\\\"delta\\\":{\\\"reasoning_content\\\":\\\"用户在打招呼\\\"}}]}",
                    "data: {\\\"choices\\\":[{\\\"delta\\\":{\\\"content\\\":\\\"你好\\\"}}]}",
                    "data: [DONE]",
                )
            val deltas = mutableListOf<String>()
            val result = gateway.chatStream(turns, ModelChoice("p1", "m1")) { deltas += it }
            assertEquals(listOf("你好"), deltas)
            assertEquals(ChatApiResult(ok = true, content = "你好", reasoning = "用户在打招呼"), result)
            assertTrue(http.calls.single().url.startsWith(ServerLaunch.BASE_URL))
        }    @Test
    fun `chatStream on the local model emits the whole reply once`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns null
            every { local.spec(any()) } returns null
            http.reply = HttpReply(200, """{"choices":[{"message":{"content":"本机"}}]}""")
            val deltas = mutableListOf<String>()
            gateway.chatStream(turns, ModelChoice.ON_DEVICE) { deltas += it }
            assertEquals(listOf("本机"), deltas)
            verify(exactly = 0) { loopback.chat(any(), any()) }
        }    @Test
    fun `cloud provider is never probed in offline mode`() =
        runTest {
            assertFalse(gateway.probe(provider))
            assertTrue(http.calls.isEmpty())
        }    private class FakeHttp : ProviderHttp {
        data class Call(
            val url: String,
            val headers: Map<String, String>,
            val body: String,
            val timeoutMs: Int = 0,
        )

        var reply = HttpReply(200, "{}")
        var replies = ArrayDeque<HttpReply>()
        var lines: List<String> = emptyList()
        val calls = mutableListOf<Call>()

        override fun stream(
            url: String,
            headers: Map<String, String>,
            body: String,
            timeoutMs: Int,
            onLine: (String) -> Unit,
        ): HttpReply {
            calls += Call(url, headers, body, timeoutMs)
            lines.forEach(onLine)
            return HttpReply(200, "")
        }

        private fun next(): HttpReply = replies.removeFirstOrNull() ?: reply

        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
            timeoutMs: Int,
        ): HttpReply {
            calls += Call(url, headers, body, timeoutMs)
            return next()
        }

        override fun get(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpReply {
            calls += Call(url, headers, "")
            return next()
        }
    }
}
