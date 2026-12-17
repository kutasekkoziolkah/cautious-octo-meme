package com.localllm.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/**
 * Zarządza modelami GGUF w prywatnym katalogu aplikacji (`files/models`).
 * Import kopiuje wybrany plik z SAF do tego katalogu, ponieważ llama.cpp potrzebuje zwykłej ścieżki w systemie plików.
 */
class ModelRepository(private val context: Context) {

    private val modelsDir: File
        get() = File(context.filesDir, "models").also { it.mkdirs() }

    fun listModels(): List<ModelFile> {
        val files = modelsDir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
        return files
            ?.sortedBy { it.name.lowercase() }
            ?.map { ModelFile(it.name, it.absolutePath, it.length()) }
            ?: emptyList()
    }

    @Throws(IOException::class)
    fun importModel(uri: Uri, onProgress: (fileName: String, copied: Long, total: Long) -> Unit): ModelFile {
        val resolver = context.contentResolver
        val displayName = sanitizeName(queryDisplayName(resolver, uri) ?: "model.gguf")
        val total = querySize(resolver, uri)
        val target = uniqueTarget(displayName)
        val tmp = File(modelsDir, target.name + ".part")

        try {
            val raw = resolver.openInputStream(uri) ?: throw IOException("nie można otworzyć wybranego pliku")
            raw.use { stream ->
                val input = stream.buffered(1 shl 20)

                // Sprawdzenie nagłówka GGUF (4 bajty: "GGUF").
                val magic = ByteArray(4)
                var read = 0
                while (read < 4) {
                    val r = input.read(magic, read, 4 - read)
                    if (r < 0) break
                    read += r
                }
                if (read < 4 ||
                    magic[0] != 'G'.code.toByte() || magic[1] != 'G'.code.toByte() ||
                    magic[2] != 'U'.code.toByte() || magic[3] != 'F'.code.toByte()
                ) {
                    throw IOException("to nie jest plik modelu GGUF")
                }

                tmp.outputStream().buffered(1 shl 20).use { output ->
                    output.write(magic, 0, read)
                    var copied = read.toLong()
                    var lastReport = copied
                    val buffer = ByteArray(1 shl 20)
                    onProgress(target.name, copied, total)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        if (copied - lastReport >= (1 shl 20)) {
                            lastReport = copied
                            onProgress(target.name, copied, total)
                        }
                    }
                    onProgress(target.name, copied, total)
                }
            }
            if (!tmp.renameTo(target)) {
                throw IOException("nie udało się zapisać pliku modelu")
            }
            return ModelFile(target.name, target.absolutePath, target.length())
        } catch (e: Exception) {
            tmp.delete()
            target.delete()
            throw e
        }
    }

    fun delete(model: ModelFile): Boolean = File(model.path).delete()

    private fun uniqueTarget(displayName: String): File {
        var candidate = File(modelsDir, displayName)
        if (!candidate.exists()) return candidate
        val base = displayName.removeSuffix(".gguf").removeSuffix(".GGUF")
        var i = 1
        while (true) {
            candidate = File(modelsDir, "$base-$i.gguf")
            if (!candidate.exists()) return candidate
            i++
        }
    }

    private fun sanitizeName(raw: String): String {
        var name = raw.substringAfterLast('/').substringAfterLast('\\')
        name = name.replace(Regex("[\\x00-\\x1F\\\\/:*?\"<>|]"), "_").trim().trim('.')
        if (name.isEmpty()) name = "model"
        if (!name.endsWith(".gguf", ignoreCase = true)) name += ".gguf"
        if (name.length > 120) {
            val ext = ".gguf"
            name = name.take(120 - ext.length) + ext
        }
        return name
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else null
            }
        }.getOrNull()
    }

    private fun querySize(resolver: ContentResolver, uri: Uri): Long {
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1L
                } else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }
}
