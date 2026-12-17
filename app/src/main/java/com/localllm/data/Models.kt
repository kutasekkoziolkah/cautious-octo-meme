package com.localllm.data

/** Liczba wątków domyślna dla telefonu (zwykle 4-6 na współczesnych układach). */
val DEFAULT_THREADS: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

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
)

data class GenerationStats(
    val promptTokens: Int,
    val generatedTokens: Int,
    val ms: Long,
    val cancelled: Boolean,
    val promptTruncated: Boolean,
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
