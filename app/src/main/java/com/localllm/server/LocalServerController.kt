package com.localllm.server

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ServerState(
    val running: Boolean = false,
    val port: Int = 8080,
    val urls: List<String> = emptyList(),
    val model: String? = null,
    val error: String? = null,
)

/** Sterowanie usługą serwera i współdzielony stan dla UI. */
object LocalServerController {

    private val _state = MutableStateFlow(ServerState())
    val state: StateFlow<ServerState> = _state.asStateFlow()

    fun isRunning(): Boolean = _state.value.running

    fun start(context: Context, port: Int, apiKey: String) {
        val app = context.applicationContext
        val intent = Intent(app, LocalServerService::class.java)
            .setAction(LocalServerService.ACTION_START)
            .putExtra(LocalServerService.EXTRA_PORT, port.coerceIn(1024, 65535))
            .putExtra(LocalServerService.EXTRA_API_KEY, apiKey)
        ContextCompat.startForegroundService(app, intent)
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        app.stopService(Intent(app, LocalServerService::class.java))
    }

    internal fun update(state: ServerState) {
        _state.value = state
    }

    internal fun updateModel(modelName: String?) {
        _state.update { it.copy(model = modelName) }
    }
}
