package com.strembox.app

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app player process log (KING 2026-12-21: "No guessing
 * at all" -- every playback event must be evidence he can copy from
 * Settings > Player Logs, not a theory).
 *
 * File-backed in filesDir so the log survives the player closing
 * (auto-close evidence) and even a process death. Capped: past
 * 256 KB the oldest lines are dropped, keeping the newest
 * ~128 KB, so it can never slow the app or fill storage.
 * Consecutive identical lines collapse into one "(xN)" line so
 * a buffering/log flood cannot push the useful lines out.
 * Repeated libmpv warn lines (same text, only a temp filename
 * or counter changed) collapse over a 60s window into one line
 * plus a "(same warn xN)" summary -- log evidence 2026-12-21:
 * The screenshot warn trio every 5s filled the whole log.
 *
 * Nothing sensitive is written: stream URLs are reduced to
 * scheme://host/...ext (no path, query, userinfo or token),
 * header values are never logged, and sanitize() redacts any
 * URL or key=value secret that slips into a playback message.
 */
object PlayerLogs {

    private const val MAX_BYTES = 256 * 1024
    private const val TRIM_TO_BYTES = 128 * 1024
    private const val MAX_LINE_CHARS = 500

    @Volatile private var logFile: File? = null
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var lastLineKey = ""
    private var repeatCount = 0
    // libmpv warn dedupe window: normalized key -> (firstAtMs, suppressed)
    private val warnSeen = HashMap<String, LongArray>()

    @Volatile private var crashHandlerInstalled = false

    @Synchronized
    fun init(context: Context) {
        if (logFile == null) {
            logFile = File(context.filesDir, "player-logs.txt")
            withFileLock { trimLocked() }
        }
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            // Auto-close evidence: a Java/Kotlin crash must land
            // in a log before the process dies, so the next log
            // shows crash vs finish instead of just stopping.
            // Player crash -> Player Logs, home crash ->
            // App Logs (KING 2026-12-24: Player Logs only
            // player). One shared process now (KING
            // 2026-12-27), so route by the stack instead
            // of by which process died.
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val frames = error.stackTrace.take(8)
                        .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    val msg = "uncaught ${error.javaClass.simpleName}: " +
                        "${error.message ?: "-"} thread=${thread.name} at $frames"
                    val fromPlayer = error.stackTrace.any {
                        it.className.startsWith(
                            "com.strembox.app.PlayerActivity") ||
                            it.className.startsWith(
                                "com.strembox.app.NativePlayerOverlay") ||
                            it.className.startsWith(
                                "com.strembox.app.ExoEngine") ||
                            it.className.startsWith(
                                "com.strembox.app.PlayerKeepAliveService")
                    }
                    if (fromPlayer) log("CRASH", msg)
                    else AppLogs.log("CRASH", msg)
                } catch (_: Throwable) {
                }
                previous?.uncaughtException(thread, error)
            }
        }
    }

    @Synchronized
    fun log(tag: String, message: String) {
        // Home and player append to the same file from
        // many threads: the file lock (plus @Synchronized)
        // keeps lines whole and the trim rewrite from
        // racing an append.
        withFileLock { logLocked(tag, message) }
    }

    private fun logLocked(tag: String, message: String) {
        val file = logFile ?: return
        val clean = sanitize(message).take(MAX_LINE_CHARS)
        if (clean.isBlank()) return
        if (clean.startsWith("libmpv warn")) {
            // Same warn again within 60s (temp filename / counter
            // digits normalized away): count it, don't append.
            val warnKey = tag + "|" + clean
                .replace(Regex("'[^']*'"), "'...'")
                .replace(Regex("\\d{6,}"), "#")
            val now = System.currentTimeMillis()
            val seen = warnSeen[warnKey]
            if (seen != null && now - seen[0] < 60_000L) {
                seen[1]++
                return
            }
            if (seen != null && seen[1] > 0) {
                flushRepeatLocked(file)
                appendLocked(
                    file,
                    "  (same warn x${seen[1] + 1} in last minute)\n",
                )
            }
            warnSeen[warnKey] = longArrayOf(now, 0L)
            if (warnSeen.size > 64) {
                warnSeen.entries.removeAll { now - it.value[0] >= 60_000L }
            }
        }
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
    fun read(): String = withFileLock { readLocked() }

    private fun readLocked(): String {
        val file = logFile ?: return ""
        flushRepeatLocked(file)
        // Surface suppressed warn repeats before handing the log out.
        for ((_, seen) in warnSeen) {
            if (seen[1] > 0) {
                appendLocked(file, "  (same warn x${seen[1] + 1} in last minute)\n")
                seen[1] = 0
            }
        }
        lastLineKey = ""
        return try {
            if (file.exists()) file.readText() else ""
        } catch (_: Throwable) {
            ""
        }
    }

    @Synchronized
    fun clear() {
        lastLineKey = ""
        repeatCount = 0
        warnSeen.clear()
        try {
            withFileLock { logFile?.writeText("") }
        } catch (_: Throwable) {
        }
    }

    /** scheme://host/...ext -- never path, query or token. */
    fun safeUrl(raw: String): String {
        return try {
            val uri = Uri.parse(raw.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "?"
            val host = uri.host ?: "?"
            val ext = uri.lastPathSegment
                ?.substringAfterLast('.', "")
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } }
            if (ext != null) "$scheme://$host/...$ext" else "$scheme://$host/..."
        } catch (_: Throwable) {
            "(bad url)"
        }
    }

    private fun sanitize(text: String): String {
        var out = text.replace('\n', ' ').replace('\r', ' ')
        // Any full URL inside an engine message -> safe form.
        out = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""").replace(out) { safeUrl(it.value) }
        // key=value / key: value secrets.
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
            // Locking must never break playback/logging:
            // fall through and append unlocked.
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
            // Logging must never break playback.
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
