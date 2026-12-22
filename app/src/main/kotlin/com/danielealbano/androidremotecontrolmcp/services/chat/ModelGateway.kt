package com.danielealbano.androidremotecontrolmcp.services.chat

import android.util.Base64
import com.danielealbano.androidremotecontrolmcp.data.model.ModelChoice
import com.danielealbano.androidremotecontrolmcp.data.model.ModelProvider
import com.danielealbano.androidremotecontrolmcp.data.model.ProviderKind
import com.danielealbano.androidremotecontrolmcp.data.repository.AssistSettingsRepository
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModelGate
import com.danielealbano.androidremotecontrolmcp.services.localmodel.LocalModels
import com.danielealbano.androidremotecontrolmcp.services.localmodel.ServerLaunch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** One conversation turn on its way to a model: text plus image files (shown to vision models). */
data class ChatMessage(
    val role: String,
    val text: String,
    val images: List<File> = emptyList(),
)

/** A resolved model choice: its provider, why it is not ready, and how to fit a conversation to it. */
private data class Prepared(
    val provider: ModelProvider?,
    val notReady: String?,
    val shape: (List<ChatMessage>) -> List<ChatMessage>,
    /** Seconds to wait for the reply: a phone CPU reads a long prompt far slower than a cloud service. */
    val timeout: (Int) -> Int = { it },
)

/** What an HTTP call to a provider returned. */
data class HttpReply(
    val code: Int,
    val body: String,
)

/** A streamed POST: where it goes and how long a silent connection is waited on. */
data class StreamRequest(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
    val timeoutMs: Int,
)

/** Plain HTTP for the providers; an interface so the gateway can be tested without a network. */
interface ProviderHttp {
    fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Int,
    ): HttpReply

    fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpReply

    /**
     * POSTs and hands every response line to [onLine] as it arrives (server-sent events).
     * Returns the status code; a non-2xx body is collected and returned as [HttpReply.body].
     */
    fun stream(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Int,
        onLine: (String) -> Unit,
    ): HttpReply

    /**
     * [stream], after handing [onOpen] a function that aborts the request from another thread:
     * a blocked read cannot be interrupted, so stopping a reply closes its connection instead.
     */
    fun streamAbortable(
        request: StreamRequest,
        onOpen: (abort: () -> Unit) -> Unit,
        onLine: (String) -> Unit,
    ): HttpReply = stream(request.url, request.headers, request.body, request.timeoutMs, onLine)
}

@Singleton
class UrlConnectionProviderHttp
    @Inject
    constructor() : ProviderHttp {
        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
            timeoutMs: Int,
        ): HttpReply = exchange("POST", url, headers, body, timeoutMs)

        override fun get(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpReply = exchange("GET", url, headers, null, timeoutMs)

        override fun stream(
            url: String,
            headers: Map<String, String>,
            body: String,
            timeoutMs: Int,
            onLine: (String) -> Unit,
        ): HttpReply = streamAbortable(StreamRequest(url, headers, body, timeoutMs), {}, onLine)

        override fun streamAbortable(
            request: StreamRequest,
            onOpen: (abort: () -> Unit) -> Unit,
            onLine: (String) -> Unit,
        ): HttpReply {
            val conn = URL(request.url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            onOpen { conn.disconnect() }
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = CONNECT_MS
                conn.readTimeout = request.timeoutMs
                conn.setRequestProperty("Accept", "text/event-stream")
                request.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in HTTP_OK_RANGE) {
                    val text = (conn.errorStream ?: conn.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
                    return HttpReply(code, text)
                }
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        onLine(line)
                        line = reader.readLine()
                    }
                }
                return HttpReply(code, "")
            } finally {
                conn.disconnect()
            }
        }

        private fun exchange(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
        ): HttpReply {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            try {
                conn.requestMethod = method
                conn.connectTimeout = CONNECT_MS
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val stream = if (code in HTTP_OK_RANGE) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val text = stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() }.orEmpty()
                return HttpReply(code, text)
            } finally {
                conn.disconnect()
            }
        }

        private companion object {
            const val CONNECT_MS = 15_000
            val HTTP_OK_RANGE = 200..299
        }
    }

/**
 * Runs the blocking [block]; when this coroutine is cancelled meanwhile (the user stopped the
 * reply) the abort function [block] registered is called from another thread.
 */
private suspend fun <T> abortable(block: (register: (() -> Unit) -> Unit) -> T): T =
    coroutineScope {
        val abort = AtomicReference<(() -> Unit)?>(null)
        val watcher =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    abort.getAndSet(null)?.invoke()
                }
            }
        try {
            block { stopIt ->
                abort.set(stopIt)
                // Cancelled before there was anything to abort: the watcher is gone, so abort here.
                if (!isActive) abort.getAndSet(null)?.invoke()
            }
        } finally {
            abort.set(null)
            watcher.cancel()
        }
    }

/** Routes every assistant conversation to the embedded local llama.cpp server only. */
@Singleton
class ModelGateway
    @Inject
    constructor(
        private val settings: AssistSettingsRepository,
        private val http: ProviderHttp,
        private val local: LocalModelGate,
    ) {
        suspend fun chat(
            messages: List<ChatMessage>,
            choice: ModelChoice,
            timeoutS: Int = DEFAULT_TIMEOUT_S,
        ): ChatApiResult {
            val prepared = prepare(choice)
            val provider = prepared.provider
            return when {
                prepared.notReady != null -> ChatApiResult(ok = false, error = prepared.notReady)
                provider == null -> ChatApiResult(ok = false, error = OFFLINE_ONLY)
                else ->
                    viaProvider(
                        provider,
                        provider.models.firstOrNull().orEmpty(),
                        prepared.shape(messages),
                        prepared.timeout(timeoutS),
                    )
            }
        }

        /**
         * Like [chat] but the embedded local server streams text deltas. Errors surface as [ChatApiResult].
         */
        suspend fun chatStream(
            messages: List<ChatMessage>,
            choice: ModelChoice,
            timeoutS: Int = DEFAULT_TIMEOUT_S,
            onDelta: (String) -> Unit,
        ): ChatApiResult {
            val prepared = prepare(choice)
            val provider = prepared.provider
            return when {
                prepared.notReady != null -> {
                    ChatApiResult(ok = false, error = prepared.notReady)
                }

                provider == null -> {
                    ChatApiResult(ok = false, error = OFFLINE_ONLY)
                }

                else -> {
                    val fitted = prepared.shape(messages)
                    streamViaProvider(
                        provider,
                        provider.models.firstOrNull().orEmpty(),
                        fitted,
                        prepared.timeout(timeoutS),
                        onDelta,
                    )
                }
            }
        }

        // Guard clauses keep each offline-only failure explicit and fail closed.
        @Suppress("ReturnCount")
        private suspend fun streamViaProvider(
            provider: ModelProvider,
            model: String,
            messages: List<ChatMessage>,
            timeoutS: Int,
            onDelta: (String) -> Unit,
        ): ChatApiResult {
            if (!isLocalTransport(provider)) return ChatApiResult(ok = false, error = OFFLINE_ONLY)
            val chosen = model.ifBlank { provider.models.firstOrNull().orEmpty() }
            if (chosen.isBlank()) return ChatApiResult(ok = false, error = LOCAL_MODEL_MISSING)
            val plain = ProviderRequests.body(provider.kind, chosen, messages.map { toApi(it) })
            val body = StreamingReplies.streamingBody(plain)
            val collected = StringBuilder()
            val thought = StringBuilder()
            val request =
                StreamRequest(
                    ProviderRequests.chatUrl(provider.kind, provider.baseUrl),
                    ProviderRequests.headers(provider.kind, provider.apiKey),
                    body,
                    timeoutS * MS_PER_S,
                )
            val sent =
                abortable { onOpen ->
                    runCatching {
                        http.streamAbortable(request, onOpen) { line ->
                            thought.append(StreamingReplies.reasoning(provider.kind, line))
                            val delta = StreamingReplies.delta(provider.kind, line)
                            if (!delta.isNullOrEmpty()) {
                                collected.append(delta)
                                onDelta(delta)
                            }
                        }
                    }
                }
            return sent.fold(
                onSuccess = { reply ->
                    when {
                        reply.code !in OK_RANGE -> {
                            val parsed = ProviderRequests.parseReply(provider.kind, reply.body)
                            ChatApiResult(ok = false, error = "HTTP ${reply.code}: ${parsed.error}")
                        }

                        collected.isEmpty() -> {
                            ChatApiResult(ok = false, error = "empty")
                        }

                        else -> {
                            ChatApiResult(ok = true, content = collected.toString(), reasoning = thought.toString())
                        }
                    }
                },
                onFailure = { e -> ChatApiResult(ok = false, error = e.message ?: "network error") },
            )
        }

        /** Lists only models already registered by the local model manager; never queries a server. */
        suspend fun listModels(provider: ModelProvider): Result<List<ModelInfo>> =
            if (!LocalModels.isLocal(provider)) {
                Result.failure(IllegalStateException(OFFLINE_ONLY))
            } else {
                Result.success(provider.models.map { ModelInfo(it, provider.modelContexts[it]) })
            }

        /** Checks local model files without loading weights or making a network request. */
        suspend fun probe(
            provider: ModelProvider,
        ): Boolean =
            LocalModels.isLocal(provider) && provider.models.any { local.installed(it) }

        /**
         * Resolves every conversation to the embedded llama.cpp provider. A cloud/remote choice
         * is deliberately ignored; missing or unavailable local models fail closed.
         */
        // Guard clauses keep missing/unavailable local-model states explicit and fail closed.
        @Suppress("ReturnCount")
        private suspend fun prepare(choice: ModelChoice): Prepared {
            val provider = settings.providers.first().firstOrNull { LocalModels.isLocal(it) }
            val identity: (List<ChatMessage>) -> List<ChatMessage> = { it }
            if (provider == null) return Prepared(null, LOCAL_MODEL_MISSING, identity)

            val model = if (LocalModels.isLocal(choice.providerId) && choice.model.isNotBlank()) {
                choice.model
            } else {
                provider.models.firstOrNull().orEmpty()
            }
            if (model.isBlank()) return Prepared(provider, LOCAL_MODEL_MISSING, identity)
            if (model !in provider.models) return Prepared(provider, LOCAL_MODEL_NOT_INSTALLED, identity)

            val notReady = local.wake(model)
            val spec = model.takeIf { notReady == null }?.let { local.spec(it) }
            val window = spec?.contextSize ?: provider.modelContexts[model] ?: ContextBudget.window(provider, model)
            val blind = spec != null && spec.mmproj == null
            val shape: (List<ChatMessage>) -> List<ChatMessage> = { messages ->
                val seen = if (blind) messages.map { it.copy(images = emptyList()) } else messages
                ContextBudget.fit(seen, window)
            }
            return Prepared(
                provider.copy(
                    kind = ProviderKind.OPENAI,
                    baseUrl = ServerLaunch.BASE_URL,
                    apiKey = "",
                    models = listOf(model),
                ),
                notReady,
                shape,
            ) { seconds -> maxOf(seconds, LOCAL_TIMEOUT_S) }
        }

        // Guard clauses keep transport and model checks explicit and fail closed.
        @Suppress("ReturnCount")
        private fun viaProvider(
            provider: ModelProvider,
            model: String,
            messages: List<ChatMessage>,
            timeoutS: Int,
        ): ChatApiResult {
            if (!isLocalTransport(provider)) return ChatApiResult(ok = false, error = OFFLINE_ONLY)
            val chosen = model.ifBlank { provider.models.firstOrNull().orEmpty() }
            if (chosen.isBlank()) return ChatApiResult(ok = false, error = LOCAL_MODEL_MISSING)
            val body = ProviderRequests.body(provider.kind, chosen, messages.map { toApi(it) })
            val sent =
                runCatching {
                    http.post(
                        ProviderRequests.chatUrl(provider.kind, provider.baseUrl),
                        ProviderRequests.headers(provider.kind, provider.apiKey),
                        body,
                        timeoutS * MS_PER_S,
                    )
                }
            return sent.fold(
                onSuccess = { reply ->
                    val parsed = ProviderRequests.parseReply(provider.kind, reply.body)
                    if (reply.code in OK_RANGE || parsed.ok) {
                        parsed
                    } else {
                        ChatApiResult(ok = false, error = "HTTP ${reply.code}: ${parsed.error}")
                    }
                },
                onFailure = { e -> ChatApiResult(ok = false, error = e.message ?: "network error") },
            )
        }

        private fun isLocalTransport(provider: ModelProvider): Boolean =
            LocalModels.isLocal(provider) &&
                provider.kind == ProviderKind.OPENAI &&
                provider.baseUrl == ServerLaunch.BASE_URL &&
                provider.apiKey.isBlank()

        private fun toApi(message: ChatMessage): ApiMessage =
            ApiMessage(
                role = message.role,
                text = message.text,
                images = message.images.mapNotNull { encode(it) },
            )

        private fun encode(file: File): ImageData? {
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            val mime = if (file.extension.equals("png", ignoreCase = true)) "image/png" else "image/jpeg"
            return ImageData(mime, Base64.encodeToString(bytes, Base64.NO_WRAP))
        }

        private companion object {
            const val DEFAULT_TIMEOUT_S = 45

            /** The on-device model may read a 2 000-token prompt for over a minute on an older phone. */
            const val LOCAL_TIMEOUT_S = 300
            const val MS_PER_S = 1000
            const val LOCAL_MODEL_MISSING = "没有可用的本机模型。请先下载并安装 GGUF 模型。"
            const val LOCAL_MODEL_NOT_INSTALLED = "所选本机模型不可用，请在本机模型设置中重新安装。"
            const val OFFLINE_ONLY = "GoBal Offline 仅允许使用本机模型，不支持云端服务商。"
            val OK_RANGE = 200..299
        }
    }
