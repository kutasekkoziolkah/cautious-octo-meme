package com.localllm.server

import android.content.Context
import android.util.Log
import com.localllm.data.ModelFile
import com.localllm.data.ModelRepository
import com.localllm.data.SettingsStore
import com.localllm.llm.GenerationParams
import com.localllm.llm.LocalLlmEngine
import com.localllm.llm.PromptMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.UUID

private const val TAG = "LocalApiServer"

/**
 * Minimalny serwer HTTP zgodny z podstawowym API OpenAI:
 * GET /v1/models, POST /v1/chat/completions (również stream SSE), GET /health.
 */
class LocalApiServer(
    private val context: Context,
    private val port: Int,
    private val apiKey: String,
    private val onModelLoaded: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requestMutex = Mutex()
    private val repo = ModelRepository(context)
    private val settingsStore = SettingsStore(context)
    private val connections: MutableSet<Socket> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var lastError: String? = null
        private set

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start(): Boolean {
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            serverSocket = socket
            scope.launch { acceptLoop(socket) }
            true
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            runCatching { scope.cancel() }
            false
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        connections.toList().forEach { runCatching { it.close() } }
        connections.clear()
        scope.cancel()
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        while (currentCoroutineContext().isActive) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive || socket.isClosed) break
                continue
            }
            connections.add(client)
            scope.launch {
                try {
                    handleClient(client)
                } catch (_: Throwable) {
                    // pojedyncze żądanie nie może zabić serwera
                } finally {
                    connections.remove(client)
                    runCatching { client.close() }
                }
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.soTimeout = 30_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())

        val headerBytes = readHeaders(input) ?: return
        val headerText = String(headerBytes, Charsets.ISO_8859_1)
        val lines = headerText.split(Regex("\\r?\\n"))
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            respondError(output, 400, "Nieprawidłowe żądanie HTTP")
            return
        }

        val method = parts[0].uppercase(Locale.ROOT)
        val path = parts[1].substringBefore('?')
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                    line.substring(idx + 1).trim()
            }
        }

        if (method == "OPTIONS") {
            respondOptions(output)
            return
        }

        if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        val body = try {
            readBody(input, headers)
        } catch (t: Throwable) {
            respondError(output, 400, "Nie udało się odczytać treści żądania")
            return
        }
        socket.soTimeout = 0

        val authorized = apiKey.isBlank() ||
            headers["authorization"] == "Bearer $apiKey" ||
            headers["x-api-key"] == apiKey
        if (!authorized) {
            respondError(output, 401, "Nieprawidłowy klucz API", code = "invalid_api_key")
            return
        }

        when {
            method == "GET" && path == "/health" -> {
                respondJson(output, 200, JSONObject().put("status", "ok"))
            }

            method == "GET" && path == "/" -> {
                respondJson(
                    output,
                    200,
                    JSONObject()
                        .put("name", "LocalLLM")
                        .put("api", "OpenAI-compatible")
                        .put("endpoints", JSONArray().put("/v1/models").put("/v1/chat/completions")),
                )
            }

            method == "GET" && path == "/v1/models" -> {
                handleModels(output)
            }

            method == "POST" &&
                (path == "/v1/chat/completions" || path == "/chat/completions") -> {
                handleChat(output, body)
            }

            else -> respondError(output, 404, "Nie znaleziono endpointu")
        }
    }

    private fun handleModels(output: OutputStream) {
        val data = JSONArray()
        for (model in repo.listModels()) {
            data.put(
                JSONObject()
                    .put("id", model.name)
                    .put("object", "model")
                    .put("created", 0L)
                    .put("owned_by", "local"),
            )
        }
        respondJson(output, 200, JSONObject().put("object", "list").put("data", data))
    }

    private suspend fun handleChat(output: OutputStream, bodyBytes: ByteArray) {
        if (!requestMutex.tryLock()) {
            respondError(output, 429, "Model jest zajęty innym żądaniem. Spróbuj ponownie za chwilę.", code = "model_busy")
            return
        }
        try {
            val body = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                ?: run {
                    respondError(output, 400, "Treść żądania nie jest poprawnym JSON-em")
                    return
                }

            val messagesArray = body.optJSONArray("messages")
            if (messagesArray == null || messagesArray.length() == 0) {
                respondError(output, 400, "Pole messages jest wymagane")
                return
            }

            val messages = mutableListOf<PromptMessage>()
            for (i in 0 until messagesArray.length()) {
                val item = messagesArray.optJSONObject(i) ?: continue
                val role = item.optString("role", "user")
                if (role !in setOf("system", "user", "assistant")) continue
                messages.add(PromptMessage(role, contentText(item.opt("content"))))
            }
            if (messages.none { it.role == "user" }) {
                respondError(output, 400, "Brak wiadomości użytkownika")
                return
            }

            val requestedModel = body.optString("model", "").takeIf { it.isNotBlank() }
            val model = resolveModel(requestedModel)
            if (model == null) {
                respondError(
                    output,
                    404,
                    if (requestedModel.isNullOrBlank()) {
                        "Brak zaimportowanych modeli GGUF w aplikacji"
                    } else {
                        "Nie znaleziono modelu: $requestedModel"
                    },
                    code = "model_not_found",
                )
                return
            }

            if (LocalLlmEngine.isGenerating) {
                respondError(output, 429, "Model jest zajęty (trwa generowanie). Spróbuj ponownie.", code = "model_busy")
                return
            }

            val settings = settingsStore.load()
            val loadResult = LocalLlmEngine.load(
                path = model.path,
                name = model.name,
                contextSize = settings.contextSize,
                threads = settings.threads,
            )
            if (loadResult.isFailure) {
                respondError(
                    output,
                    500,
                    "Nie udało się wczytać modelu: ${loadResult.exceptionOrNull()?.message ?: "nieznany błąd"}",
                    type = "server_error",
                )
                return
            }
            onModelLoaded(model.name)

            val stream = body.optBoolean("stream", false)
            val includeUsage = body.optJSONObject("stream_options")
                ?.optBoolean("include_usage", false) ?: false
            val thinking = body.optBoolean(
                "enable_thinking",
                body.optJSONObject("chat_template_kwargs")
                    ?.optBoolean("enable_thinking", settings.enableThinking)
                    ?: settings.enableThinking,
            ) && body.optString("reasoning_effort", "") != "none"

            val params = GenerationParams(
                temperature = body.optDouble("temperature", settings.temperature.toDouble())
                    .toFloat().coerceIn(0f, 2f),
                topK = body.optInt("top_k", settings.topK).coerceIn(0, 200),
                topP = body.optDouble("top_p", settings.topP.toDouble())
                    .toFloat().coerceIn(0.01f, 1f),
                minP = body.optDouble("min_p", settings.minP.toDouble())
                    .toFloat().coerceIn(0f, 1f),
                repeatPenalty = body.optDouble("repeat_penalty", settings.repeatPenalty.toDouble())
                    .toFloat().coerceIn(1f, 2f),
                maxTokens = body.optInt(
                    "max_tokens",
                    body.optInt("max_completion_tokens", settings.maxTokens),
                ).coerceIn(1, 4096),
                seed = body.optInt("seed", settings.seed),
            )

            val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").take(24)
            val created = System.currentTimeMillis() / 1000L
            val modelName = model.name
            if (stream) {
                streamChat(output, id, created, modelName, messages, thinking, params, includeUsage)
            } else {
                completeChat(output, id, created, modelName, messages, thinking, params)
            }
        } finally {
            requestMutex.unlock()
        }
    }

    private suspend fun streamChat(
        output: OutputStream,
        id: String,
        created: Long,
        modelName: String,
        messages: List<PromptMessage>,
        thinking: Boolean,
        params: GenerationParams,
        includeUsage: Boolean,
    ) {
        writeStreamHeaders(output)
        val writer = ChunkedWriter(output)
        var disconnected = false

        fun send(json: JSONObject) {
            if (disconnected) return
            try {
                writer.writeChunk(("data: " + json.toString() + "\n\n").toByteArray(Charsets.UTF_8))
            } catch (_: IOException) {
                disconnected = true
                LocalLlmEngine.cancel()
            }
        }

        send(chunkJson(id, created, modelName, JSONObject().put("role", "assistant").put("content", ""), null))

        val result = LocalLlmEngine.chat(messages, thinking, params) { contentDelta, reasoningDelta ->
            if (disconnected) return@chat
            if (reasoningDelta.isNotEmpty()) {
                send(
                    chunkJson(
                        id,
                        created,
                        modelName,
                        JSONObject().put("reasoning_content", reasoningDelta),
                        null,
                    ),
                )
            }
            if (contentDelta.isNotEmpty()) {
                send(
                    chunkJson(
                        id,
                        created,
                        modelName,
                        JSONObject().put("content", contentDelta),
                        null,
                    ),
                )
            }
        }

        if (disconnected) return

        if (result.error != null) {
            send(
                JSONObject().put(
                    "error",
                    JSONObject()
                        .put("message", result.error)
                        .put("type", "server_error"),
                ),
            )
        } else {
            val stats = result.stats
            val finish = if (stats != null && stats.generatedTokens >= params.maxTokens) "length" else "stop"
            send(chunkJson(id, created, modelName, JSONObject(), finish))
            if (includeUsage && stats != null) {
                val usage = JSONObject()
                    .put("prompt_tokens", stats.promptTokens)
                    .put("completion_tokens", stats.generatedTokens)
                    .put("total_tokens", stats.promptTokens + stats.generatedTokens)
                send(
                    JSONObject()
                        .put("id", id)
                        .put("object", "chat.completion.chunk")
                        .put("created", created)
                        .put("model", modelName)
                        .put("choices", JSONArray())
                        .put("usage", usage),
                )
            }
        }

        if (!disconnected) {
            try {
                writer.writeChunk("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                writer.finish()
            } catch (_: IOException) {
                // klient rozłączył się w trakcie wysyłania końcówki
            }
        }
    }

    private suspend fun completeChat(
        output: OutputStream,
        id: String,
        created: Long,
        modelName: String,
        messages: List<PromptMessage>,
        thinking: Boolean,
        params: GenerationParams,
    ) {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val result = LocalLlmEngine.chat(messages, thinking, params) { c, r ->
            content.append(c)
            reasoning.append(r)
        }

        if (result.error != null) {
            respondError(output, 500, result.error ?: "błąd generowania", type = "server_error")
            return
        }

        val stats = result.stats
        val finish = if (stats != null && stats.generatedTokens >= params.maxTokens) "length" else "stop"
        val message = JSONObject()
            .put("role", "assistant")
            .put("content", content.toString())
        if (reasoning.isNotEmpty()) {
            message.put("reasoning_content", reasoning.toString())
        }

        val usage = JSONObject()
            .put("prompt_tokens", stats?.promptTokens ?: 0)
            .put("completion_tokens", stats?.generatedTokens ?: 0)
            .put("total_tokens", (stats?.promptTokens ?: 0) + (stats?.generatedTokens ?: 0))

        val response = JSONObject()
            .put("id", id)
            .put("object", "chat.completion")
            .put("created", created)
            .put("model", modelName)
            .put("choices", JSONArray().put(
                JSONObject()
                    .put("index", 0)
                    .put("message", message)
                    .put("finish_reason", finish),
            ))
            .put("usage", usage)
        respondJson(output, 200, response)
    }

    private fun chunkJson(
        id: String,
        created: Long,
        modelName: String,
        delta: JSONObject,
        finishReason: String?,
    ): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", modelName)
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("delta", delta)
                        .put("finish_reason", finishReason ?: JSONObject.NULL),
                ),
            )
    }

    private fun resolveModel(requested: String?): ModelFile? {
        val models = repo.listModels()
        if (models.isEmpty()) return null
        val loadedPath = LocalLlmEngine.loaded.value?.path
        if (requested.isNullOrBlank()) {
            return models.firstOrNull { it.path == loadedPath } ?: models.first()
        }
        val wanted = requested.trim()
        // Klienci OpenAI często mają wpisany na sztywno model (np. "qwen2_5"), którego nazwa
        // nie odpowiada plikowi w aplikacji. Skoro w telefonie jest zwykle jeden model,
        // przyjmujemy nieznaną nazwę i kierujemy żądanie do załadowanego lub pierwszego modelu.
        val exact = models.firstOrNull {
            it.name.equals(wanted, ignoreCase = true) ||
                it.name.removeSuffix(".gguf").equals(wanted, ignoreCase = true)
        }
        if (exact != null) return exact
        Log.i(TAG, "Nieznana nazwa modelu w żądaniu (\"$wanted\") - używam dostępnego modelu")
        return models.firstOrNull { it.path == loadedPath } ?: models.first()
    }

    private fun contentText(value: Any?): String {
        return when (value) {
            null, JSONObject.NULL -> ""
            is String -> value
            is JSONArray -> buildString {
                for (i in 0 until value.length()) {
                    val part = value.optJSONObject(i)
                    if (part != null) {
                        append(part.optString("text", ""))
                    } else {
                        append(value.optString(i, ""))
                    }
                }
            }
            is JSONObject -> value.optString("text", "")
            else -> value.toString()
        }
    }

    private fun readHeaders(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A || last4 == 0x0A0A) break
            if (out.size() > 64 * 1024) return null
        }
        return out.toByteArray()
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            return readChunkedBody(input)
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0) return ByteArray(0)
        if (length > 8 * 1024 * 1024) throw IOException("żądanie jest za duże")
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n < 0) throw IOException("nieoczekiwany koniec treści")
            read += n
        }
        return data
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readAsciiLine(input) ?: throw IOException("brak rozmiaru chunka")
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("nieprawidłowy rozmiar chunka")
            if (size == 0) {
                // nagłówki końcowe
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + size > 8 * 1024 * 1024) throw IOException("żądanie jest za duże")
            val chunk = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(chunk, read, size - read)
                if (n < 0) throw IOException("nieoczekiwany koniec chunka")
                read += n
            }
            out.write(chunk)
            readAsciiLine(input)
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > 8192) throw IOException("linia jest za długa")
        }
        return out.toString("ISO-8859-1")
    }

    private fun writeStreamHeaders(output: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun respondJson(output: OutputStream, status: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type, Authorization, X-API-Key\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun respondError(
        output: OutputStream,
        status: Int,
        message: String,
        type: String = "invalid_request_error",
        code: String? = null,
    ) {
        val error = JSONObject().put("message", message).put("type", type)
        if (code != null) error.put("code", code)
        respondJson(output, status, JSONObject().put("error", error))
    }

    private fun respondOptions(output: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type, Authorization, X-API-Key\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "Error"
    }

    private class ChunkedWriter(private val output: OutputStream) {
        fun writeChunk(bytes: ByteArray) {
            synchronized(this) {
                output.write((bytes.size.toString(16) + "\r\n").toByteArray(Charsets.ISO_8859_1))
                output.write(bytes)
                output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
            }
        }

        fun finish() {
            synchronized(this) {
                output.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
            }
        }
    }
}
