package com.localllm.llm

/**
 * Strumieniowy filtr oddzielający blok rozumowania (`` ... ``)
 * od widocznej odpowiedzi. Radzi sobie z tagami podzielonymi między tokeny.
 */
class ReasoningFilter(startInThinking: Boolean = false) {

    data class Delta(val content: String, val reasoning: String)

    private var inThinking: Boolean = startInThinking
    private var pending: String = ""

    fun feed(chunk: String): Delta {
        if (chunk.isEmpty()) return Delta("", "")
        pending += chunk
        val content = StringBuilder()
        val reasoning = StringBuilder()

        while (pending.isNotEmpty()) {
            if (inThinking) {
                val endIdx = pending.indexOf(THINK_END)
                val startIdx = pending.indexOf(THINK_START)
                val closeIdx = when {
                    endIdx >= 0 && startIdx >= 0 -> minOf(endIdx, startIdx)
                    endIdx >= 0 -> endIdx
                    else -> startIdx
                }
                if (closeIdx >= 0) {
                    reasoning.append(pending, 0, closeIdx)
                    if (closeIdx == endIdx) {
                        pending = pending.substring(closeIdx + THINK_END.length)
                        inThinking = false
                    } else {
                        // podwójny znacznik otwarcia - pomijamy
                        pending = pending.substring(closeIdx + THINK_START.length)
                    }
                } else {
                    val keep = maxOf(
                        partialSuffixLength(pending, THINK_END),
                        partialSuffixLength(pending, THINK_START),
                    )
                    val emit = pending.length - keep
                    if (emit > 0) {
                        reasoning.append(pending, 0, emit)
                        pending = pending.substring(emit)
                    }
                    break
                }
            } else {
                val startIdx = pending.indexOf(THINK_START)
                val endIdx = pending.indexOf(THINK_END)
                val tagIdx = when {
                    startIdx >= 0 && endIdx >= 0 -> minOf(startIdx, endIdx)
                    startIdx >= 0 -> startIdx
                    else -> endIdx
                }
                if (tagIdx >= 0) {
                    content.append(pending, 0, tagIdx)
                    if (tagIdx == startIdx) {
                        pending = pending.substring(tagIdx + THINK_START.length)
                        inThinking = true
                    } else {
                        // zbłąkany znacznik zamknięcia - po prostu go ukrywamy
                        pending = pending.substring(tagIdx + THINK_END.length)
                    }
                } else {
                    val keep = maxOf(
                        partialSuffixLength(pending, THINK_START),
                        partialSuffixLength(pending, THINK_END),
                    )
                    val emit = pending.length - keep
                    if (emit > 0) {
                        content.append(pending, 0, emit)
                        pending = pending.substring(emit)
                    }
                    break
                }
            }
        }
        return Delta(content.toString(), reasoning.toString())
    }

    fun flush(): Delta {
        if (pending.isEmpty()) return Delta("", "")
        val out = if (inThinking) Delta("", pending) else Delta(pending, "")
        pending = ""
        return out
    }

    private fun partialSuffixLength(text: String, tag: String): Int {
        val maxLen = minOf(text.length, tag.length - 1)
        for (len in maxLen downTo 1) {
            if (text.endsWith(tag.substring(0, len))) return len
        }
        return 0
    }

    companion object {
        const val THINK_START = "<think>"
        const val THINK_END = "</think>"
    }
}
