package com.localllm.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localllm.ChatViewModel
import com.localllm.Screen

@Composable
fun LocalLLMApp(viewModel: ChatViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            viewModel.importModel(uri)
        }
    }

    when (state.screen) {
        Screen.MODELS -> ModelsScreen(
            state = state,
            onImport = { importLauncher.launch(arrayOf("*/*")) },
            onOpenModel = { viewModel.selectModel(it) },
            onDeleteModel = { viewModel.deleteModel(it) },
            onOpenSettings = { viewModel.showSettings(true) },
            onDismissError = { viewModel.dismissError() },
        )

        Screen.CHAT -> ChatScreen(
            state = state,
            onBack = { viewModel.backToModels() },
            onNewChat = { viewModel.newChat() },
            onSend = { viewModel.sendMessage(it) },
            onStop = { viewModel.stopGeneration() },
            onOpenSettings = { viewModel.showSettings(true) },
            onDismissError = { viewModel.dismissError() },
        )
    }

    if (state.showSettings) {
        SettingsSheet(
            settings = state.settings,
            isGenerating = state.isGenerating,
            onDismiss = { viewModel.showSettings(false) },
            onApply = { viewModel.applySettings(it) },
        )
    }
}
