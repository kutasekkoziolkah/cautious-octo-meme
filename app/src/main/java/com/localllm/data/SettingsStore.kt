package com.localllm.data

import android.content.Context

/** Prosty zapis ustawień w SharedPreferences. */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("localllm_settings", Context.MODE_PRIVATE)

    fun load(): GenSettings {
        val d = GenSettings()
        return GenSettings(
            systemPrompt = prefs.getString("system_prompt", d.systemPrompt) ?: d.systemPrompt,
            temperature = prefs.getFloat("temperature", d.temperature),
            topK = prefs.getInt("top_k", d.topK),
            topP = prefs.getFloat("top_p", d.topP),
            minP = prefs.getFloat("min_p", d.minP),
            repeatPenalty = prefs.getFloat("repeat_penalty", d.repeatPenalty),
            maxTokens = prefs.getInt("max_tokens", d.maxTokens),
            contextSize = prefs.getInt("context_size", d.contextSize),
            threads = prefs.getInt("threads", d.threads),
            seed = prefs.getInt("seed", d.seed),
        )
    }

    fun save(s: GenSettings) {
        prefs.edit()
            .putString("system_prompt", s.systemPrompt)
            .putFloat("temperature", s.temperature)
            .putInt("top_k", s.topK)
            .putFloat("top_p", s.topP)
            .putFloat("min_p", s.minP)
            .putFloat("repeat_penalty", s.repeatPenalty)
            .putInt("max_tokens", s.maxTokens)
            .putInt("context_size", s.contextSize)
            .putInt("threads", s.threads)
            .putInt("seed", s.seed)
            .apply()
    }
}
