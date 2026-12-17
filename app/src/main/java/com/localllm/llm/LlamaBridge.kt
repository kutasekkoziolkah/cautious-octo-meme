package com.localllm.llm

/**
 * Cienki most do biblioteki natywnej (llama.cpp).
 * Wszystkie funkcje z przedrostkiem `native` są implementowane w `app/src/main/cpp/llm_jni.cpp`.
 */
object LlamaBridge {
    init {
        System.loadLibrary("localllm")
    }

    external fun nativeBackendInit()
    external fun nativeLastError(): String
    external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int): Long
    external fun nativeFreeModel(handle: Long)
    external fun nativeResetCancel(handle: Long)
    external fun nativeCancel(handle: Long)
    external fun nativeApplyChatTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
        enableThinking: Boolean,
    ): String

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        maxTokens: Int,
        seed: Int,
        callback: TokenCallback,
    ): String

    external fun nativeModelInfo(handle: Long): String
    external fun nativeSystemInfo(): String
}

fun interface TokenCallback {
    fun onToken(piece: String)
}
