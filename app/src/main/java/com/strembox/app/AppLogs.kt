package com.strembox.app

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app function log, separate from Player Logs (KING
 * 2026-12-24: app function logs, but separate; KING
 * 2026-12-25: every app process except the player).
 * Home/catalog, search, details/metadata, addon and CS3
 * repo/plugin/provider work, link fetching, settings,
 * DNS, update, library/CW actions and app errors land
 * here as operation summaries with timing, so a problem
 * is evidence he can copy from Settings > Diagnostic >
 * App Logs. Render/scroll/prefetch/image noise stays out
 * so the file does not fill with spam.
 *
 * Same shape as PlayerLogs: file-backed in filesDir,
 * capped at 256 KB (oldest lines dropped, newest
 * ~128 KB kept), consecutive identical lines collapse
 * into one "(xN)" line. URLs are reduced through
 * PlayerLogs.safeUrl and key=value secrets redacted,
 * so manifest URLs with tokens never land whole.
 */
object AppLogs {

    private const val MAX_BYTES = 256 * 1024
    private const val TRIM_TO_BYTES = 128 * 1024
    private const val MAX_LINE_CHARS = 500

    @Volatile private var logFile: File? = null
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var lastLineKey = ""
    private var repeatCount = 0

    @Synchronized
    fun init(context: Context) {
        if (logFile == null) {
            logFile = File(context.filesDir, "app-logs.txt")
            withFileLock { trimLocked() }
        }
    }

    @Synchronized
    fun log(tag: String, message: String) {
        withFileLock { logLocked(tag, message) }
    }

    private fun logLocked(tag: String, message: String) {
        val file = logFile ?: return
        val clean = sanitize(message).take(MAX_LINE_CHARS)
        if (clean.isBlank()) return
        val key = "$tag|$clean"
        if (key == lastLineKey) {
            repeatCount++
            return
        }
        flushRepeatLocked(file)
        lastLineKey = key
        appendLocked(file, "[${timeFormat.format(Date())}] [$tag] $clean\n")
    }

    @Synchronized
    fun read(): String = withFileLock {
        val file = logFile
        if (file == null) {
            ""
        } else {
            flushRepeatLocked(file)
            lastLineKey = ""
            try {
                if (file.exists()) file.readText() else ""
            } catch (_: Throwable) {
                ""
            }
        }
    }

    @Synchronized
    fun clear() {
        lastLineKey = ""
        repeatCount = 0
        try {
            withFileLock { logFile?.writeText("") }
        } catch (_: Throwable) {
        }
    }

    private fun sanitize(text: String): String {
        var out = text.replace('\n', ' ').replace('\r', ' ')
        out = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")
            .replace(out) { PlayerLogs.safeUrl(it.value) }
        out = Regex(
            """(?i)\b(token|api[_-]?key|auth|authorization|cookie|password|secret|signature|sig|key)\b\s*[:=]\s*\S+""",
        ).replace(out) { "${it.groupValues[1]}=***" }
        out = Regex("""(?i)\bBearer\s+\S+""").replace(out, "Bearer ***")
        return out.trim()
    }

    private fun <T> withFileLock(block: () -> T): T {
        val file = logFile ?: return block()
        var raf: RandomAccessFile? = null
        var lock: java.nio.channels.FileLock? = null
        try {
            raf = RandomAccessFile(file, "rw")
            lock = raf.channel.lock()
        } catch (_: Throwable) {
            // Locking must never break the app: append unlocked.
        }
        try {
            return block()
        } finally {
            try { lock?.release() } catch (_: Throwable) {}
            try { raf?.close() } catch (_: Throwable) {}
        }
    }

    private fun flushRepeatLocked(file: File) {
        if (repeatCount > 0) {
            appendLocked(file, "  (same line x${repeatCount + 1})\n")
            repeatCount = 0
        }
    }

    private fun appendLocked(file: File, line: String) {
        try {
            file.appendText(line)
            if (file.length() > MAX_BYTES) trimLocked()
        } catch (_: Throwable) {
            // Logging must never break the app.
        }
    }

    private fun trimLocked() {
        val file = logFile ?: return
        try {
            if (!file.exists() || file.length() <= MAX_BYTES) return
            val bytes = file.readBytes()
            var start = bytes.size - TRIM_TO_BYTES
            while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
            if (start < bytes.size) start++
            file.writeBytes(bytes.copyOfRange(start, bytes.size))
        } catch (_: Throwable) {
        }
    }
}
