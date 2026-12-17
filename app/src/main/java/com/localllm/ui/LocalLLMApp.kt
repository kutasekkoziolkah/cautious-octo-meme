package com.localllm.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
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

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { }

    // Prośba o powiadomienie, żeby pasek statusu serwera był widoczny na Androidzie 13+.
    LaunchedEffect(state.settings.serverEnabled) {
        if (state.settings.serverEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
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
            server = state.server,
            isGenerating = state.isGenerating,
            onDismiss = { viewModel.showSettings(false) },
            onApply = { viewModel.applySettings(it) },
        )
    }
}
