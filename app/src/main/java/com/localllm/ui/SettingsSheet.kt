package com.localllm.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.localllm.data.GenSettings
import com.localllm.server.ServerState
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: GenSettings,
    server: ServerState,
    isGenerating: Boolean,
    onDismiss: () -> Unit,
    onApply: (GenSettings) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(settings) { mutableStateOf(settings) }
    var portText by remember(settings) { mutableStateOf(settings.serverPort.toString()) }
    val maxThreads = remember { Runtime.getRuntime().availableProcessors().coerceAtLeast(1) }
    val loadChanged = draft.contextSize != settings.contextSize || draft.threads != settings.threads

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            Text(
                text = "Ustawienia",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(16.dp))

            Text(
                text = "Model",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(4.dp))

            Text("Rozmiar kontekstu", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(2048, 4096, 8192, 16384).forEach { size ->
                    FilterChip(
                        selected = draft.contextSize == size,
                        onClick = { draft = draft.copy(contextSize = size) },
                        label = { Text("${size / 1024}K") },
                    )
                }
            }
            Text(
                text = "Większy kontekst pozwala na dłuższą rozmowę, ale zużywa więcej pamięci RAM.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            Text(
                text = "Wątki CPU: ${draft.threads} (dostępne: $maxThreads)",
                style = MaterialTheme.typography.labelLarge,
            )
            Slider(
                value = draft.threads.toFloat().coerceIn(1f, maxThreads.toFloat()),
                onValueChange = { draft = draft.copy(threads = it.roundToInt().coerceIn(1, maxThreads)) },
                valueRange = 1f..maxThreads.toFloat(),
                steps = (maxThreads - 2).coerceAtLeast(0),
                enabled = maxThreads > 1,
            )

            if (loadChanged) {
                Text(
                    text = if (isGenerating) {
                        "Zmiana kontekstu lub wątków zostanie zastosowana po zakończeniu generowania (model zostanie przeładowany)."
                    } else {
                        "Zmiana kontekstu lub wątków spowoduje ponowne wczytanie modelu."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            Text(
                text = "Generowanie",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = draft.systemPrompt,
                onValueChange = { draft = draft.copy(systemPrompt = it) },
                label = { Text("Prompt systemowy") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 6,
            )
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Myślenie (Qwen3, DeepSeek...)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = "Pokazuje rozumowanie w osobnym, zwijanym bloku. Wyłączenie zwykle przyspiesza odpowiedzi.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = draft.enableThinking,
                    onCheckedChange = { draft = draft.copy(enableThinking = it) },
                )
            }
            Spacer(Modifier.height(8.dp))

            SettingSlider(
                title = "Temperatura",
                value = String.format(Locale.getDefault(), "%.2f", draft.temperature) +
                    if (draft.temperature == 0f) " (deterministycznie)" else "",
                sliderValue = draft.temperature,
                range = 0f..1.5f,
                onChange = { draft = draft.copy(temperature = (it * 20).roundToInt() / 20f) },
            )
            SettingSlider(
                title = "Top-K (0 = wyłączone)",
                value = draft.topK.toString(),
                sliderValue = draft.topK.toFloat(),
                range = 0f..100f,
                onChange = { draft = draft.copy(topK = it.roundToInt()) },
            )
            SettingSlider(
                title = "Top-P",
                value = String.format(Locale.getDefault(), "%.2f", draft.topP),
                sliderValue = draft.topP,
                range = 0.1f..1f,
                onChange = { draft = draft.copy(topP = (it * 20).roundToInt() / 20f) },
            )
            SettingSlider(
                title = "Min-P",
                value = String.format(Locale.getDefault(), "%.2f", draft.minP),
                sliderValue = draft.minP,
                range = 0f..0.5f,
                onChange = { draft = draft.copy(minP = (it * 20).roundToInt() / 20f) },
            )
            SettingSlider(
                title = "Kara za powtarzanie",
                value = String.format(Locale.getDefault(), "%.2f", draft.repeatPenalty),
                sliderValue = draft.repeatPenalty,
                range = 1f..1.5f,
                onChange = { draft = draft.copy(repeatPenalty = (it * 20).roundToInt() / 20f) },
            )
            SettingSlider(
                title = "Maks. liczba tokenów odpowiedzi",
                value = draft.maxTokens.toString(),
                sliderValue = draft.maxTokens.toFloat(),
                range = 64f..2048f,
                onChange = {
                    draft = draft.copy(maxTokens = ((it / 16).roundToInt() * 16).coerceIn(64, 2048))
                },
            )

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            Text(
                text = "Serwer LAN (API OpenAI)",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Udostępnij model w sieci lokalnej", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = "Zgodny z OpenAI API: /v1/models i /v1/chat/completions (także streaming SSE). " +
                            "Działa w tle po zgaszeniu ekranu.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = draft.serverEnabled,
                    onCheckedChange = { draft = draft.copy(serverEnabled = it) },
                )
            }

            if (draft.serverEnabled) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = portText,
                    onValueChange = { value ->
                        portText = value.filter { it.isDigit() }.take(5)
                    },
                    label = { Text("Port") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = { Text("Zakres 1024-65535, domyślnie 8080") },
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft.serverApiKey,
                    onValueChange = { draft = draft.copy(serverApiKey = it) },
                    label = { Text("Klucz API (opcjonalny)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    supportingText = { Text("Jeśli ustawisz klucz, klienci muszą wysyłać nagłówek Authorization: Bearer ...") },
                )
                Spacer(Modifier.height(8.dp))

                if (server.running) {
                    Text(
                        text = buildString {
                            append("Serwer działa")
                            if (!server.model.isNullOrBlank()) append(" • model: ${server.model}")
                            if (server.urls.isNotEmpty()) {
                                append("\n")
                                append(server.urls.joinToString("\n"))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (server.error != null) {
                    Text(
                        text = "Błąd serwera: ${server.error}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        text = "Serwer uruchomi się po kliknięciu Zastosuj.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) { Text("Anuluj") }
                Button(
                    onClick = {
                        val port = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: settings.serverPort
                        onApply(draft.copy(serverPort = port, serverApiKey = draft.serverApiKey.trim()))
                    },
                ) { Text("Zastosuj") }
            }
        }
    }
}

@Composable
private fun SettingSlider(
    title: String,
    value: String,
    sliderValue: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = sliderValue.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
        )
    }
}
