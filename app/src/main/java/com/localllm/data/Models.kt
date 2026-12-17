package com.localllm.data

import java.io.File

/**
 * Wykrywa liczbę rdzeni wydajnych (big/mid), żeby domyślnie nie wrzucać pracy na wolne rdzenie little.
 * W razie braku danych (np. emulator) wraca do rozsądnego przybliżenia.
 */
private fun detectDefaultThreads(): Int {
    val available = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val cpuDirs = File("/sys/devices/system/cpu").listFiles { f ->
        f.isDirectory && Regex("cpu\\d+").matches(f.name)
    } ?: return available.coerceIn(2, 6)

    val freqs = cpuDirs.mapNotNull { cpu ->
        runCatching {
            File(cpu, "cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
        }.getOrNull()
    }
    if (freqs.size < 2) return available.coerceIn(2, 6)

    val maxFreq = freqs.max()
    val perfCores = freqs.count { it * 100 >= maxFreq * 65 }
    return if (perfCores >= 2) perfCores.coerceIn(2, minOf(available, 6))
    else available.coerceIn(2, 4)
}

/** Domyślna liczba wątków: rdzenie wydajne telefonu, maksymalnie 6. */
val DEFAULT_THREADS: Int by lazy { detectDefaultThreads() }

data class GenSettings(
    val systemPrompt: String =
        "Jesteś pomocnym asystentem. Odpowiadaj zwięźle i po polsku, chyba że użytkownik poprosi inaczej.",
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.1f,
    val maxTokens: Int = 512,
    val contextSize: Int = 4096,
    val threads: Int = DEFAULT_THREADS,
    val seed: Int = -1,
    val enableThinking: Boolean = false,
    val serverEnabled: Boolean = false,
    val serverPort: Int = 8080,
    val serverApiKey: String = "",
)

data class ModelFile(
    val name: String,
    val path: String,
    val sizeBytes: Long,
)

data class ImportState(
    val fileName: String,
    val bytesCopied: Long,
    val totalBytes: Long,
) {
    val progress: Float?
        get() = if (totalBytes > 0) (bytesCopied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
}

enum class Role(val apiName: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

data class ChatMessage(
    val id: Long,
    val role: Role,
    val content: String,
    /** Ukryty tekst z bloku myślenia (..); nie jest wysyłany z powrotem w historii. */
    val reasoning: String = "",
)

data class GenerationStats(
    val promptTokens: Int,
    val generatedTokens: Int,
    val ms: Long,
    val cancelled: Boolean,
    val promptTruncated: Boolean,
    val cachedTokens: Int = 0,
) {
    val tokensPerSecond: Float
        get() = if (ms > 0) generatedTokens * 1000f / ms.toFloat() else 0f
}

data class ModelInfo(
    val description: String,
    val params: Long,
    val contextTrain: Int,
    val context: Int,
    val vocabSize: Int,
)
