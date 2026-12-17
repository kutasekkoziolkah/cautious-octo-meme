package com.localllm.llm

import com.localllm.data.GenerationStats
import com.localllm.data.ModelInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

data class PromptMessage(val role: String, val content: String)

data class GenerationParams(
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.1f,
    val maxTokens: Int = 512,
    val seed: Int = -1,
)

data class GenerationResult(
    val stats: GenerationStats?,
    val error: String?,
)

data class LoadedModel(
    val path: String,
    val name: String,
    val info: ModelInfo,
    val contextSize: Int,
    val threads: Int,
)

/**
 * Wspólny silnik modelu używany zarówno przez czat, jak i przez serwer LAN.
 * Model (uchwyt JNI) żyje przez cały proces, a operacje ładowania i generowania są serializowane.
 */
object LocalLlmEngine {

    private val mutex = Mutex()
    private val handleLock = Any()

    private var handle: Long = 0L
    private var backendReady = false

    private val _loaded = MutableStateFlow<LoadedModel?>(null)
    val loaded: StateFlow<LoadedModel?> = _loaded.asStateFlow()

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating.asStateFlow()

    private val cancelRequested = AtomicBoolean(false)
    private val generationActive = AtomicBoolean(false)

    val isGenerating: Boolean
        get() = _generating.value

    @Synchronized
    private fun ensureBackend() {
        if (!backendReady) {
            LlamaBridge.nativeBackendInit()
            backendReady = true
        }
    }

    private fun freeCurrentHandleLocked() {
        synchronized(handleLock) {
            val old = handle
            handle = 0L
            if (old != 0L) {
                runCatching { LlamaBridge.nativeFreeModel(old) }
            }
        }
    }

    suspend fun load(path: String, name: String, contextSize: Int, threads: Int): Result<LoadedModel> =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val current = _loaded.value
                if (current != null && current.path == path &&
                    current.contextSize == contextSize && current.threads == threads
                ) {
                    return@withContext Result.success(current)
                }

                ensureBackend()
                // Zwalniamy poprzedni model przed wczytaniem nowego, żeby nie zabrakło RAM.
                freeCurrentHandleLocked()
                _loaded.value = null

                val newHandle = try {
                    LlamaBridge.nativeLoadModel(path, contextSize, threads, 0)
                } catch (t: Throwable) {
                    0L
                }

                if (newHandle == 0L) {
                    val msg = runCatching { LlamaBridge.nativeLastError() }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: "nieznany błąd"
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                val infoJson = runCatching { LlamaBridge.nativeModelInfo(newHandle) }.getOrDefault("")
                val info = parseModelInfo(infoJson) ?: ModelInfo("", 0L, 0, contextSize, 0)
                val model = LoadedModel(path, name, info, contextSize, threads)

                synchronized(handleLock) { handle = newHandle }
                cancelRequested.set(false)
                _loaded.value = model
                Result.success(model)
            }
        }

    suspend fun unload() {
        cancel()
        mutex.withLock {
            withContext(Dispatchers.IO) {
                freeCurrentHandleLocked()
                _loaded.value = null
                cancelRequested.set(false)
            }
        }
    }

    fun cancel() {
        val wasActive = generationActive.get()
        if (!wasActive) cancelRequested.set(true)
        synchronized(handleLock) {
            val h = handle
            if (h != 0L) {
                runCatching { LlamaBridge.nativeCancel(h) }
            }
        }
    }

    /**
     * Buduje prompt z historii, uruchamia generowanie i zwraca delty oddzielone na odpowiedź
     * i blok myślenia. [onDelta] jest wywoływane synchronicznie z wątku generowania.
     */
    suspend fun chat(
        messages: List<PromptMessage>,
        enableThinking: Boolean,
        params: GenerationParams,
        onDelta: (content: String, reasoning: String) -> Unit,
    ): GenerationResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val h = synchronized(handleLock) { handle }
            if (h == 0L) {
                return@withContext GenerationResult(null, "model nie jest załadowany")
            }
            ensureBackend()

            val roles = messages.map { it.role }.toTypedArray()
            val contents = messages.map { it.content }.toTypedArray()
            val prompt = try {
                LlamaBridge.nativeApplyChatTemplate(h, roles, contents, true, enableThinking)
            } catch (t: Throwable) {
                return@withContext GenerationResult(
                    null,
                    "Nie udało się zbudować promptu: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            if (prompt.isBlank()) {
                return@withContext GenerationResult(null, "Nie udało się zbudować promptu z szablonu czatu.")
            }

            LlamaBridge.nativeResetCancel(h)
            if (cancelRequested.getAndSet(false)) {
                return@withContext GenerationResult(
                    GenerationStats(0, 0, 0L, cancelled = true, promptTruncated = false, cachedTokens = 0),
                    null,
                )
            }

            generationActive.set(true)
            if (cancelRequested.getAndSet(false)) {
                generationActive.set(false)
                return@withContext GenerationResult(
                    GenerationStats(0, 0, 0L, cancelled = true, promptTruncated = false, cachedTokens = 0),
                    null,
                )
            }

            _generating.value = true
            var result = GenerationResult(null, "nieznany błąd generowania")
            val filter = ReasoningFilter(
                startInThinking = prompt.trimEnd().endsWith(ReasoningFilter.THINK_START),
            )
            try {
                val json = LlamaBridge.nativeGenerate(
                    handle = h,
                    prompt = prompt,
                    temperature = params.temperature,
                    topK = params.topK,
                    topP = params.topP,
                    minP = params.minP,
                    repeatPenalty = params.repeatPenalty,
                    maxTokens = params.maxTokens,
                    seed = params.seed,
                ) { piece ->
                    val delta = filter.feed(piece)
                    if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty()) {
                        onDelta(delta.content, delta.reasoning)
                    }
                }
                val tail = filter.flush()
                if (tail.content.isNotEmpty() || tail.reasoning.isNotEmpty()) {
                    onDelta(tail.content, tail.reasoning)
                }
                result = parseGenerationResult(json)
            } catch (t: Throwable) {
                result = GenerationResult(null, "Błąd generowania: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                generationActive.set(false)
                _generating.value = false
            }
            result
        }
    }

    private fun parseModelInfo(json: String): ModelInfo? {
        return runCatching {
            val o = JSONObject(json)
            if (!o.has("context")) {
                null
            } else {
                ModelInfo(
                    description = o.optString("description", ""),
                    params = o.optLong("params", 0L),
                    contextTrain = o.optInt("contextTrain", 0),
                    context = o.optInt("context", 0),
                    vocabSize = o.optInt("vocab", 0),
                )
            }
        }.getOrNull()
    }

    private fun parseGenerationResult(json: String): GenerationResult {
        if (json.isBlank()) return GenerationResult(null, "brak odpowiedzi z modelu")
        return runCatching {
            val o = JSONObject(json)
            val err = o.optString("error", "")
            if (err.isNotBlank()) {
                GenerationResult(null, err)
            } else if (!o.has("generatedTokens")) {
                GenerationResult(null, "nieprawidłowa odpowiedź modelu")
            } else {
                GenerationResult(
                    stats = GenerationStats(
                        promptTokens = o.optInt("promptTokens", 0),
                        generatedTokens = o.optInt("generatedTokens", 0),
                        ms = o.optLong("ms", 0L),
                        cancelled = o.optBoolean("cancelled", false),
                        promptTruncated = o.optBoolean("promptTruncated", false),
                        cachedTokens = o.optInt("cachedTokens", 0),
                    ),
                    error = null,
                )
            }
        }.getOrElse {
            GenerationResult(null, "błąd parsowania wyniku modelu: ${it.message ?: "nieznany błąd"}")
        }
    }
}
