package com.localllm

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.localllm.data.ChatMessage
import com.localllm.data.GenSettings
import com.localllm.data.GenerationStats
import com.localllm.data.ImportState
import com.localllm.data.ModelFile
import com.localllm.data.ModelInfo
import com.localllm.data.ModelRepository
import com.localllm.data.Role
import com.localllm.data.SettingsStore
import com.localllm.llm.LlamaBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class Screen { MODELS, CHAT }

data class UiState(
    val screen: Screen = Screen.MODELS,
    val models: List<ModelFile> = emptyList(),
    val settings: GenSettings = GenSettings(),
    val importState: ImportState? = null,
    val loadingModelName: String? = null,
    val loadedModelPath: String? = null,
    val modelInfo: ModelInfo? = null,
    val messages: List<ChatMessage> = emptyList(),
    val isGenerating: Boolean = false,
    val streamingMessageId: Long? = null,
    val lastStats: GenerationStats? = null,
    val showSettings: Boolean = false,
    val error: String? = null,
) {
    val loadedModel: ModelFile?
        get() = models.firstOrNull { it.path == loadedModelPath }
}

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ModelRepository(app)
    private val store = SettingsStore(app)

    private val _state = MutableStateFlow(UiState(settings = store.load()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile private var handle: Long = 0L
    private var nextId: Long = 1L

    // Generowanie działa poza viewModelScope, żeby po zamknięciu ekranu móc bezpiecznie
    // dokończyć wywołanie JNI i dopiero potem zwolnić model.
    private val genScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleLock = Any()

    @Volatile private var generationInProgress = false
    @Volatile private var destroyed = false
    private var deferredFreeHandle: Long = 0L

    @Volatile private var pendingLoad: ModelFile? = null
    @Volatile private var needsReload = false

    private var backendReady = false

    init {
        viewModelScope.launch(Dispatchers.IO) {
            ensureBackend()
            val models = repo.listModels()
            _state.update { it.copy(models = models) }
        }
    }

    @Synchronized
    private fun ensureBackend() {
        if (!backendReady) {
            LlamaBridge.nativeBackendInit()
            backendReady = true
        }
    }

    fun refreshModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val models = repo.listModels()
            _state.update { it.copy(models = models) }
        }
    }

    // ---------------------------------------------------------------------
    // Import i zarządzanie modelami
    // ---------------------------------------------------------------------

    fun importModel(uri: Uri) {
        if (_state.value.importState != null) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(error = null, importState = ImportState("Przygotowywanie pliku...", 0L, -1L))
            }
            try {
                repo.importModel(uri) { name, copied, total ->
                    _state.update { it.copy(importState = ImportState(name, copied, total)) }
                }
                val models = repo.listModels()
                _state.update { it.copy(models = models, importState = null) }
            } catch (e: Exception) {
                val models = repo.listModels()
                _state.update {
                    it.copy(
                        models = models,
                        importState = null,
                        error = "Nie udało się zaimportować modelu: ${e.message ?: "nieznany błąd"}",
                    )
                }
            }
        }
    }

    fun deleteModel(model: ModelFile) {
        val s = _state.value
        if (s.isGenerating) {
            _state.update { it.copy(error = "Zatrzymaj generowanie, zanim usuniesz model.") }
            return
        }
        if (s.loadingModelName != null) return

        if (s.loadedModelPath == model.path) {
            val h = handle
            handle = 0L
            if (h != 0L) LlamaBridge.nativeFreeModel(h)
            _state.update {
                it.copy(
                    loadedModelPath = null,
                    modelInfo = null,
                    messages = emptyList(),
                    lastStats = null,
                    streamingMessageId = null,
                    screen = Screen.MODELS,
                )
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            repo.delete(model)
            val models = repo.listModels()
            _state.update { it.copy(models = models) }
        }
    }

    // ---------------------------------------------------------------------
    // Wczytywanie modelu
    // ---------------------------------------------------------------------

    fun selectModel(model: ModelFile) {
        val s = _state.value
        if (s.loadingModelName != null) return

        if (s.isGenerating) {
            pendingLoad = model
            stopGeneration()
            return
        }

        if (s.loadedModelPath == model.path && handle != 0L) {
            _state.update { it.copy(screen = Screen.CHAT, error = null) }
            return
        }

        startLoad(model, keepConversation = false)
    }

    private fun startLoad(model: ModelFile, keepConversation: Boolean) {
        val s = _state.value
        if (s.loadingModelName != null || s.isGenerating) return
        val settings = s.settings
        val modelPath = model.path
        val modelName = model.name

        _state.update { it.copy(loadingModelName = modelName, error = null) }

        viewModelScope.launch(Dispatchers.IO) {
            ensureBackend()

            // Zwalniamy poprzedni model PRZED wczytaniem nowego, żeby nie zabrakło pamięci RAM.
            val old = handle
            handle = 0L
            if (old != 0L) LlamaBridge.nativeFreeModel(old)

            val newHandle = try {
                LlamaBridge.nativeLoadModel(modelPath, settings.contextSize, settings.threads, 0)
            } catch (t: Throwable) {
                0L
            }

            if (newHandle == 0L) {
                val msg = runCatching { LlamaBridge.nativeLastError() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "nieznany błąd"
                _state.update {
                    it.copy(
                        loadingModelName = null,
                        loadedModelPath = null,
                        modelInfo = null,
                        messages = emptyList(),
                        lastStats = null,
                        streamingMessageId = null,
                        screen = Screen.MODELS,
                        error = "Nie udało się wczytać modelu: $msg",
                    )
                }
                return@launch
            }

            if (destroyed) {
                LlamaBridge.nativeFreeModel(newHandle)
                return@launch
            }

            handle = newHandle
            val info = parseModelInfo(
                runCatching { LlamaBridge.nativeModelInfo(newHandle) }.getOrDefault("")
            )

            _state.update { st ->
                if (keepConversation) {
                    st.copy(
                        loadingModelName = null,
                        loadedModelPath = modelPath,
                        modelInfo = info,
                        error = null,
                    )
                } else {
                    st.copy(
                        screen = Screen.CHAT,
                        loadingModelName = null,
                        loadedModelPath = modelPath,
                        modelInfo = info,
                        messages = emptyList(),
                        lastStats = null,
                        streamingMessageId = null,
                        error = null,
                    )
                }
            }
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

    // ---------------------------------------------------------------------
    // Generowanie
    // ---------------------------------------------------------------------

    fun sendMessage(raw: String) {
        val text = raw.trim()
        val s = _state.value
        if (text.isEmpty()) return
        if (s.isGenerating || s.loadingModelName != null) return
        if (s.screen != Screen.CHAT) return
        if (s.loadedModelPath == null || handle == 0L) return

        val h = handle
        val settings = s.settings
        val userMsg = ChatMessage(nextId++, Role.USER, text)
        val assistantId = nextId++
        val assistantMsg = ChatMessage(assistantId, Role.ASSISTANT, "")

        LlamaBridge.nativeResetCancel(h)
        generationInProgress = true

        _state.update {
            it.copy(
                messages = it.messages + userMsg + assistantMsg,
                isGenerating = true,
                streamingMessageId = assistantId,
                lastStats = null,
                error = null,
            )
        }

        // Historia liczona bez pustej wiadomości asystenta, którą właśnie dodaliśmy.
        val history = _state.value.messages.filter { it.id != assistantId }
        val promptMessages = buildList {
            if (settings.systemPrompt.isNotBlank()) {
                add(ChatMessage(0L, Role.SYSTEM, settings.systemPrompt))
            }
            addAll(history)
        }
        val roles = promptMessages.map { it.role.apiName }.toTypedArray()
        val contents = promptMessages.map { it.content }.toTypedArray()

        genScope.launch {
            var resultJson = ""
            try {
                val prompt = LlamaBridge.nativeApplyChatTemplate(h, roles, contents, true)
                if (prompt.isBlank()) {
                    _state.update {
                        it.copy(error = "Nie udało się zbudować promptu z szablonu czatu.")
                    }
                } else {
                    resultJson = LlamaBridge.nativeGenerate(
                        handle = h,
                        prompt = prompt,
                        temperature = settings.temperature,
                        topK = settings.topK,
                        topP = settings.topP,
                        minP = settings.minP,
                        repeatPenalty = settings.repeatPenalty,
                        maxTokens = settings.maxTokens,
                        seed = settings.seed,
                    ) { piece ->
                        appendToMessage(assistantId, piece)
                    }
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(error = "Błąd generowania: ${t.message ?: t.javaClass.simpleName}")
                }
            } finally {
                finishGeneration(assistantId, resultJson)
            }
        }
    }

    fun stopGeneration() {
        val h = handle
        if (h != 0L) LlamaBridge.nativeCancel(h)
    }

    private fun appendToMessage(id: Long, piece: String) {
        if (piece.isEmpty() || destroyed) return
        _state.update { s ->
            s.copy(
                messages = s.messages.map { msg ->
                    if (msg.id == id) msg.copy(content = msg.content + piece) else msg
                }
            )
        }
    }

    private fun finishGeneration(assistantId: Long, resultJson: String) {
        var freeHandle = 0L
        synchronized(lifecycleLock) {
            generationInProgress = false
            if (destroyed) {
                freeHandle = deferredFreeHandle
                deferredFreeHandle = 0L
            }
        }
        if (freeHandle != 0L) {
            LlamaBridge.nativeFreeModel(freeHandle)
            return
        }
        if (destroyed) return

        var errorMsg: String? = null
        var stats: GenerationStats? = null
        if (resultJson.isNotBlank()) {
            runCatching {
                val o = JSONObject(resultJson)
                val err = o.optString("error", "")
                if (err.isNotBlank()) errorMsg = err
                if (o.has("generatedTokens")) {
                    stats = GenerationStats(
                        promptTokens = o.optInt("promptTokens", 0),
                        generatedTokens = o.optInt("generatedTokens", 0),
                        ms = o.optLong("ms", 0L),
                        cancelled = o.optBoolean("cancelled", false),
                        promptTruncated = o.optBoolean("promptTruncated", false),
                    )
                }
            }
        }

        _state.update { s ->
            val content = s.messages.firstOrNull { it.id == assistantId }?.content.orEmpty()
            val messages = if (content.isEmpty() && (stats?.cancelled == true || errorMsg != null)) {
                s.messages.filterNot { it.id == assistantId }
            } else {
                s.messages
            }
            s.copy(
                messages = messages,
                isGenerating = false,
                streamingMessageId = null,
                lastStats = stats ?: s.lastStats,
                error = errorMsg ?: s.error,
            )
        }

        if (destroyed) return

        val toLoad = pendingLoad
        if (toLoad != null) {
            pendingLoad = null
            startLoad(toLoad, keepConversation = false)
        } else if (needsReload) {
            needsReload = false
            reloadCurrentModel()
        }
    }

    // ---------------------------------------------------------------------
    // Rozmowa i ustawienia
    // ---------------------------------------------------------------------

    fun newChat() {
        if (_state.value.isGenerating) stopGeneration()
        _state.update {
            it.copy(messages = emptyList(), lastStats = null, error = null, streamingMessageId = null)
        }
    }

    fun backToModels() {
        if (_state.value.isGenerating) stopGeneration()
        _state.update { it.copy(screen = Screen.MODELS, showSettings = false) }
    }

    fun showSettings(show: Boolean) {
        _state.update { it.copy(showSettings = show) }
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    fun applySettings(newSettings: GenSettings) {
        val old = _state.value.settings
        val loadChanged = old.contextSize != newSettings.contextSize || old.threads != newSettings.threads
        store.save(newSettings)
        _state.update { it.copy(settings = newSettings, showSettings = false) }

        if (loadChanged && handle != 0L) {
            if (_state.value.isGenerating) {
                needsReload = true
            } else {
                reloadCurrentModel()
            }
        }
    }

    private fun reloadCurrentModel() {
        val s = _state.value
        val path = s.loadedModelPath ?: return
        if (s.loadingModelName != null || s.isGenerating) {
            needsReload = true
            return
        }
        val model = s.models.firstOrNull { it.path == path }
        if (model == null) {
            val h = handle
            handle = 0L
            if (h != 0L) LlamaBridge.nativeFreeModel(h)
            _state.update {
                it.copy(
                    loadedModelPath = null,
                    modelInfo = null,
                    messages = emptyList(),
                    screen = Screen.MODELS,
                )
            }
            return
        }
        startLoad(model, keepConversation = true)
    }

    override fun onCleared() {
        var freeNow = 0L
        synchronized(lifecycleLock) {
            destroyed = true
            val h = handle
            handle = 0L
            if (h != 0L) {
                if (generationInProgress) {
                    deferredFreeHandle = h
                    LlamaBridge.nativeCancel(h)
                } else {
                    freeNow = h
                }
            }
        }
        if (freeNow != 0L) {
            LlamaBridge.nativeFreeModel(freeNow)
        }
        super.onCleared()
    }
}
