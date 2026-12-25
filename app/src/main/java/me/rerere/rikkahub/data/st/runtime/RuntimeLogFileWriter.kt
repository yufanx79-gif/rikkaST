package me.rerere.rikkahub.data.st.runtime

import java.io.File

/**
 * Pure JVM helper for durable `tavern-runtime.log` persistence.
 *
 * Guarantees:
 * - Always calls `mkdirs()` before appending (fixes silently lost writes when a cleaner app
 *   removes `/sdcard/Android/data/<pkg>/files/` or before the directory is first created).
 * - Automatically falls back from primary (`getExternalFilesDir(null)`) to secondary (`filesDir`)
 *   when primary is null, unmounted, not a directory, or throws on write.
 * - Rotates files exceeding [maxBytes] by keeping the trailing half aligned to a newline boundary.
 */
internal object RuntimeLogFileWriter {

    data class WriteResult(
        val file: File?,
        val usedFallback: Boolean,
        val error: String? = null,
    )

    fun append(
        primaryDir: File?,
        fallbackDir: File,
        fileName: String,
        maxBytes: Long,
        text: String,
    ): WriteResult {
        var primaryError: String? = null
        if (primaryDir != null) {
            val primaryAttempt = runCatching {
                writeToDir(primaryDir, fileName, maxBytes, text)
            }
            if (primaryAttempt.isSuccess) {
                return WriteResult(
                    file = primaryAttempt.getOrThrow(),
                    usedFallback = false,
                    error = null,
                )
            }
            primaryError = primaryAttempt.exceptionOrNull()?.let { e ->
                "${e::class.simpleName}: ${e.message}"
            } ?: "primary write failed"
        } else {
            primaryError = "external files dir unavailable"
        }

        val fallbackAttempt = runCatching {
            writeToDir(fallbackDir, fileName, maxBytes, text)
        }
        return if (fallbackAttempt.isSuccess) {
            WriteResult(
                file = fallbackAttempt.getOrThrow(),
                usedFallback = true,
                error = primaryError,
            )
        } else {
            val fbErr = fallbackAttempt.exceptionOrNull()?.let { e ->
                "${e::class.simpleName}: ${e.message}"
            } ?: "fallback write failed"
            WriteResult(
                file = null,
                usedFallback = true,
                error = "$primaryError | fallback=$fbErr",
            )
        }
    }

    fun resolveExisting(
        primaryDir: File?,
        fallbackDir: File,
        fileName: String,
    ): Pair<File?, Boolean> {
        val primaryFile = primaryDir?.let { File(it, fileName) }?.takeIf { it.isFile }
        val fallbackFile = File(fallbackDir, fileName).takeIf { it.isFile }
        return when {
            primaryFile != null && fallbackFile != null -> {
                if (fallbackFile.lastModified() > primaryFile.lastModified()) {
                    fallbackFile to true
                } else {
                    primaryFile to false
                }
            }
            primaryFile != null -> primaryFile to false
            fallbackFile != null -> fallbackFile to true
            else -> null to false
        }
    }

    private fun writeToDir(dir: File, fileName: String, maxBytes: Long, text: String): File {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        if (!dir.isDirectory) {
            throw java.io.IOException("Log directory is not accessible: ${dir.absolutePath}")
        }
        val file = File(dir, fileName)
        if (file.exists() && maxBytes > 0L && file.length() > maxBytes) {
            val keepChars = (maxBytes / 2).toInt().coerceAtLeast(1)
            val tail = file.readText(Charsets.UTF_8).takeLast(keepChars)
            val aligned = tail.substringAfter('\n', tail)
            file.writeText(aligned, Charsets.UTF_8)
        }
        file.appendText(text, Charsets.UTF_8)
        return file
    }
}
