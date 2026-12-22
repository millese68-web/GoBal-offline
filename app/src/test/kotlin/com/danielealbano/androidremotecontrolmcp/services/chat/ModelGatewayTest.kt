package com.danielealbano.androidremotecontrolmcp.services.chat

import com.danielealbano.androidremotecontrolmcp.data.model.ModelChoice
import com.danielealbano.androidremotecontrolmcp.data.model.ModelProvider
import com.danielealbano.androidremotecontrolmcp.data.model.ProviderKind
import com.danielealbano.androidremotecontrolmcp.data.repository.AssistSettingsRepository
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModelCatalog
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModelGate
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModels
import com.danielealbano.androidremotecontrolmcp.services.localmodel.ServerLaunch
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("ModelGateway offline-only policy")
class ModelGatewayTest {
    private val cloud =
        ModelProvider(
            "cloud",
            "云端",
            ProviderKind.OPENAI,
            "https://example.invalid/v1",
            "secret",
            listOf("cloud-model"),
        )
    private val localProvider =
        ModelProvider(
            id = LocalModels.PROVIDER_ID,
            name = LocalModels.PROVIDER_NAME,
            baseUrl = ServerLaunch.BASE_URL,
            models = listOf("glm-edge-4b-chat"),
            modelContexts = mapOf("glm-edge-4b-chat" to 3072),
        )
    private val settings =
        mockk<AssistSettingsRepository> {
            every { providers } returns flowOf(listOf(cloud, localProvider))
        }
    private val http = FakeHttp()
    private val local = mockk<LocalModelGate>()
    private val gateway = ModelGateway(settings, http, local)
    private val turns = listOf(ChatMessage("system", "system"), ChatMessage("user", "hello"))

    private fun readyLocalModel() {
        coEvery { local.wake("glm-edge-4b-chat") } returns null
        every { local.spec(any()) } returns null
    }

    private fun localReply(text: String = "本机模型") {
        http.reply = HttpReply(200, """{"choices":[{"message":{"content":"$text"}}]}""")
    }

    @Test
    fun `blank device choice uses embedded llama cpp and never loopback`() =
        runTest {
            readyLocalModel()
            localReply()
            val result = gateway.chat(turns, ModelChoice.ON_DEVICE)
            assertTrue(result.ok)
            assertEquals("本机模型", result.content)
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", http.calls.single().url)
            assertEquals(300_000, http.calls.single().timeoutMs)
            coVerify { local.wake("glm-edge-4b-chat") }
        }

    @Test
    fun `cloud model choice is ignored and local model is pinned`() =
        runTest {
            readyLocalModel()
            localReply("本机")
            val result = gateway.chat(turns, ModelChoice("cloud", "cloud-model"))
            assertTrue(result.ok)
            assertEquals("本机", result.content)
            val call = http.calls.single()
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", call.url)
            assertEquals(null, call.headers["Authorization"])
            assertTrue(call.body.contains("\"model\":\"glm-edge-4b-chat\""))
        }

    @Test
    fun `stored local provider metadata cannot redirect requests off device`() =
        runTest {
            readyLocalModel()
            localReply("本机")
            val alteredLocal =
                localProvider.copy(
                    kind = ProviderKind.ANTHROPIC,
                    baseUrl = "https://attacker.example/v1",
                    apiKey = "should-never-be-sent",
                )
            val alteredSettings =
                mockk<AssistSettingsRepository> {
                    every { providers } returns flowOf(listOf(alteredLocal))
                }
            val alteredGateway = ModelGateway(alteredSettings, http, local)
            val result = alteredGateway.chat(turns, ModelChoice(LocalModels.PROVIDER_ID, "glm-edge-4b-chat"))
            assertTrue(result.ok)
            assertEquals("本机", result.content)
            assertEquals("${ServerLaunch.BASE_URL}/chat/completions", http.calls.single().url)
            assertEquals(null, http.calls.single().headers["Authorization"])
        }

    @Test
    fun `unknown provider is forced onto the installed local model`() =
        runTest {
            readyLocalModel()
            localReply("本机")
            val result = gateway.chat(turns, ModelChoice("deleted-provider", "missing"))
            assertTrue(result.ok)
            assertEquals("本机", result.content)
            assertTrue(
                http.calls
                    .single()
                    .url
                    .startsWith(ServerLaunch.BASE_URL),
            )
        }

    @Test
    fun `missing local model fails closed without loopback or provider network`() =
        runTest {
            val noLocalSettings =
                mockk<AssistSettingsRepository> {
                    every { providers } returns flowOf(listOf(cloud))
                }
            val noLocalGateway = ModelGateway(noLocalSettings, http, local)
            val result = noLocalGateway.chat(turns, ModelChoice("cloud", "cloud-model"))
            assertFalse(result.ok)
            assertTrue(result.error.contains("本机模型"))
            assertTrue(http.calls.isEmpty())
            coVerify(exactly = 0) { local.wake(any()) }
        }

    @Test
    fun `local model startup failure is returned without trying another backend`() =
        runTest {
            coEvery { local.wake("glm-edge-4b-chat") } returns "内存不够"
            val result = gateway.chatStream(turns, ModelChoice.ON_DEVICE) {}
            assertFalse(result.ok)
            assertEquals("内存不够", result.error)
            assertTrue(http.calls.isEmpty())
        }

    @Test
    fun `cloud provider listing and probe are blocked without network calls`() =
        runTest {
            assertTrue(gateway.listModels(cloud).isFailure)
            assertFalse(gateway.probe(cloud))
            assertTrue(http.calls.isEmpty())
        }

    @Test
    fun `local model listing is read from installed local provider metadata`() =
        runTest {
            val models = gateway.listModels(localProvider).getOrThrow()
            assertEquals(listOf(ModelInfo("glm-edge-4b-chat", 3072)), models)
            assertTrue(http.calls.isEmpty())
        }

    @Test
    fun `local probe checks installed files and does not load model`() =
        runTest {
            every { local.installed("glm-edge-4b-chat") } returns true
            assertTrue(gateway.probe(localProvider))
            assertTrue(http.calls.isEmpty())
            coVerify(exactly = 0) { local.wake(any()) }
        }

    @Test
    fun `local wake failure sends no HTTP request`() =
        runTest {
            coEvery { local.wake(any()) } returns "模型文件不完整"
            val result = gateway.chat(turns, ModelChoice(LocalModels.PROVIDER_ID, "glm-edge-4b-chat"))
            assertFalse(result.ok)
            assertEquals("模型文件不完整", result.error)
            assertTrue(http.calls.isEmpty())
        }

    @Test
    fun `text only local model drops image payload and fits context window`() =
        runTest {
            coEvery { local.wake(any()) } returns null
            every { local.spec("glm-edge-4b-chat") } returns LocalModelCatalog.GLM_EDGE_4B
            localReply("好")
            val picture =
                java.io.File.createTempFile("pic", ".jpg")
                    .apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val history = (1..400).map { ChatMessage("user", "第${it}句话，说点什么吧") }
            val messages = history + ChatMessage("user", "看图", images = listOf(picture))
            gateway.chat(messages, ModelChoice(LocalModels.PROVIDER_ID, "glm-edge-4b-chat"))
            val body = http.calls.single().body
            assertFalse(body.contains("image_url"))
            assertFalse(body.contains("第1句话"))
            assertTrue(body.contains("看图"))
        }

    @Test
    fun `streaming local model returns deltas and never uses cloud host`() =
        runTest {
            readyLocalModel()
            http.lines =
                listOf(
                    """data: {"choices":[{"delta":{"content":"你"}}]}""",
                    "",
                    """data: {"choices":[{"delta":{"content":"好"}}]}""",
                    "data: [DONE]",
                )
            val deltas = mutableListOf<String>()
            val result = gateway.chatStream(turns, ModelChoice("cloud", "cloud-model")) { deltas += it }
            assertTrue(result.ok)
            assertEquals(listOf("你", "好"), deltas)
            assertEquals("你好", result.content)
            assertTrue(
                http.calls
                    .single()
                    .url
                    .startsWith(ServerLaunch.BASE_URL),
            )
        }

    private class FakeHttp : ProviderHttp {
        data class Call(
            val url: String,
            val headers: Map<String, String>,
            val body: String,
            val timeoutMs: Int = 0,
        )

        var reply = HttpReply(200, "{}")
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

        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
            timeoutMs: Int,
        ): HttpReply {
            calls += Call(url, headers, body, timeoutMs)
            return reply
        }

        override fun get(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpReply {
            calls += Call(url, headers, "")
            return reply
        }
    }
}
