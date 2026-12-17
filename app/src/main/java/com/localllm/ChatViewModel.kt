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
import com.localllm.llm.GenerationParams
import com.localllm.llm.GenerationResult
import com.localllm.llm.LocalLlmEngine
import com.localllm.llm.PromptMessage
import com.localllm.server.LocalServerController
import com.localllm.server.ServerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    val server: ServerState = ServerState(),
) {
    val loadedModel: ModelFile?
        get() = models.firstOrNull { it.path == loadedModelPath }
}

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ModelRepository(app)
    private val store = SettingsStore(app)

    private val _state = MutableStateFlow(UiState(settings = store.load()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var nextId: Long = 1L

    private val genScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var pendingLoad: ModelFile? = null
    @Volatile private var needsReload = false

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val models = repo.listModels()
            _state.update { it.copy(models = models) }
        }
        viewModelScope.launch {
            LocalLlmEngine.loaded.collect { loaded ->
                _state.update { st ->
                    if (loaded == null) {
                        st.copy(loadedModelPath = null, modelInfo = null)
                    } else {
                        st.copy(loadedModelPath = loaded.path, modelInfo = loaded.info)
                    }
                }
            }
        }
        viewModelScope.launch {
            LocalServerController.state.collect { server ->
                _state.update { it.copy(server = server) }
            }
        }
        val initial = _state.value.settings
        if (initial.serverEnabled) {
            LocalServerController.start(app, initial.serverPort, initial.serverApiKey)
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
        if (s.isGenerating || LocalLlmEngine.isGenerating) {
            _state.update { it.copy(error = "Trwa generowanie - poczekaj lub zatrzymaj je przed usunięciem modelu.") }
            return
        }
        if (s.loadingModelName != null) return

        val isLoaded = s.loadedModelPath == model.path || LocalLlmEngine.loaded.value?.path == model.path
        if (isLoaded) {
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
            if (isLoaded) {
                LocalLlmEngine.unload()
            }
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

        if (LocalLlmEngine.loaded.value?.path == model.path) {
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
            val result = LocalLlmEngine.load(
                path = modelPath,
                name = modelName,
                contextSize = settings.contextSize,
                threads = settings.threads,
            )

            result.onSuccess { loaded ->
                _state.update { st ->
                    if (keepConversation) {
                        st.copy(
                            loadingModelName = null,
                            loadedModelPath = modelPath,
                            modelInfo = loaded.info,
                            error = null,
                        )
                    } else {
                        st.copy(
                            screen = Screen.CHAT,
                            loadingModelName = null,
                            loadedModelPath = modelPath,
                            modelInfo = loaded.info,
                            messages = emptyList(),
                            lastStats = null,
                            streamingMessageId = null,
                            error = null,
                        )
                    }
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        loadingModelName = null,
                        loadedModelPath = null,
                        modelInfo = null,
                        messages = emptyList(),
                        lastStats = null,
                        streamingMessageId = null,
                        screen = Screen.MODELS,
                        error = "Nie udało się wczytać modelu: ${err.message ?: "nieznany błąd"}",
                    )
                }
            }
        }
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
        if (s.loadedModelPath == null || LocalLlmEngine.loaded.value == null) return

        val settings = s.settings
        val userMsg = ChatMessage(nextId++, Role.USER, text)
        val assistantId = nextId++
        val assistantMsg = ChatMessage(assistantId, Role.ASSISTANT, "")

        _state.update {
            it.copy(
                messages = it.messages + userMsg + assistantMsg,
                isGenerating = true,
                streamingMessageId = assistantId,
                lastStats = null,
                error = null,
            )
        }

        // Historia bez pustej wiadomości asystenta, którą właśnie dodaliśmy.
        val history = _state.value.messages.filter { it.id != assistantId }
        val promptMessages = buildList {
            if (settings.systemPrompt.isNotBlank()) {
                add(PromptMessage(Role.SYSTEM.apiName, settings.systemPrompt))
            }
            addAll(history.map { PromptMessage(it.role.apiName, it.content) })
        }
        val params = GenerationParams(
            temperature = settings.temperature,
            topK = settings.topK,
            topP = settings.topP,
            minP = settings.minP,
            repeatPenalty = settings.repeatPenalty,
            maxTokens = settings.maxTokens,
            seed = settings.seed,
        )

        genScope.launch {
            var result: GenerationResult? = null
            var thrownError: String? = null
            try {
                result = LocalLlmEngine.chat(
                    messages = promptMessages,
                    enableThinking = settings.enableThinking,
                    params = params,
                ) { contentDelta, reasoningDelta ->
                    appendDeltaToMessage(assistantId, contentDelta, reasoningDelta)
                }
            } catch (t: Throwable) {
                thrownError = "Błąd generowania: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                finishGeneration(assistantId, result, thrownError)
            }
        }
    }

    fun stopGeneration() {
        LocalLlmEngine.cancel()
    }

    private fun appendDeltaToMessage(id: Long, contentDelta: String, reasoningDelta: String) {
        if ((contentDelta.isEmpty() && reasoningDelta.isEmpty()) || _state.value.loadingModelName != null) return
        _state.update { s ->
            s.copy(
                messages = s.messages.map { msg ->
                    if (msg.id == id) {
                        msg.copy(
                            content = msg.content + contentDelta,
                            reasoning = msg.reasoning + reasoningDelta,
                        )
                    } else {
                        msg
                    }
                },
            )
        }
    }

    private fun finishGeneration(assistantId: Long, result: GenerationResult?, thrownError: String?) {
        val stats = result?.stats
        val errorMsg = thrownError ?: result?.error

        _state.update { s ->
            val msg = s.messages.firstOrNull { it.id == assistantId }
            val hasText = msg != null && (msg.content.isNotEmpty() || msg.reasoning.isNotEmpty())
            val drop = !hasText ||
                (errorMsg != null && msg?.content.isNullOrEmpty()) ||
                (stats?.cancelled == true && msg?.content.isNullOrEmpty() && msg?.reasoning.isNullOrEmpty())
            val messages = if (drop) {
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

    fun applySettings(newSettingsRaw: GenSettings) {
        val newSettings = newSettingsRaw.copy(
            serverPort = newSettingsRaw.serverPort.coerceIn(1024, 65535),
            threads = newSettingsRaw.threads.coerceAtLeast(1),
        )
        val old = _state.value.settings
        val loadChanged = old.contextSize != newSettings.contextSize || old.threads != newSettings.threads
        val serverChanged = old.serverEnabled != newSettings.serverEnabled ||
            old.serverPort != newSettings.serverPort ||
            old.serverApiKey != newSettings.serverApiKey

        store.save(newSettings)
        _state.update { it.copy(settings = newSettings, showSettings = false) }

        if (serverChanged) {
            val app = getApplication<Application>()
            if (newSettings.serverEnabled) {
                LocalServerController.start(app, newSettings.serverPort, newSettings.serverApiKey)
            } else {
                LocalServerController.stop(app)
            }
        }

        if (loadChanged && LocalLlmEngine.loaded.value != null) {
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
            viewModelScope.launch(Dispatchers.IO) {
                LocalLlmEngine.unload()
                _state.update {
                    it.copy(
                        loadedModelPath = null,
                        modelInfo = null,
                        messages = emptyList(),
                        screen = Screen.MODELS,
                    )
                }
            }
            return
        }
        startLoad(model, keepConversation = true)
    }

    override fun onCleared() {
        LocalLlmEngine.cancel()
        genScope.cancel()
        super.onCleared()
    }
}
