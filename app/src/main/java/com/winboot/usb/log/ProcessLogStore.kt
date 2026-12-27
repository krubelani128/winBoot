package com.winboot.usb.log

import android.content.Context
import com.winboot.usb.model.LogEntry
import com.winboot.usb.model.LogLevel
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PreviousSessionSnapshot(
    val logs: List<LogEntry>,
    val wasInterrupted: Boolean,
    val summary: String?
)

/**
 * Persists the latest USB flashing/formatting process log and session status to internal storage
 * so that if Android kills, restarts, or crashes the app mid-process, the previous log is always
 * available when the app reopens.
 */
class ProcessLogStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val logFile = File(context.filesDir, LOG_FILE_NAME)
    private val lock = Any()
    private val dateTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun loadPreviousSession(): PreviousSessionSnapshot = synchronized(lock) {
        val entries = if (logFile.exists()) {
            runCatching {
                logFile.readLines(Charsets.UTF_8)
                    .mapNotNull { parseLogLine(it) }
                    .takeLast(MAX_SAVED_LINES)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val wasRunning = prefs.getBoolean(KEY_WAS_RUNNING, false)
        val lastPhase = prefs.getString(KEY_LAST_PHASE, null)
        val lastPercent = prefs.getInt(KEY_LAST_PERCENT, 0)
        val lastDetail = prefs.getString(KEY_LAST_DETAIL, null)
        val lastStarted = prefs.getString(KEY_LAST_STARTED, null)
        val crashSummary = prefs.getString(KEY_CRASH_SUMMARY, null)

        val wasInterrupted = wasRunning || !crashSummary.isNullOrBlank()
        val summary = when {
            !crashSummary.isNullOrBlank() -> "App crashed or restarted: $crashSummary"
            wasRunning -> buildString {
                append("Previous process stopped unexpectedly")
                if (!lastStarted.isNullOrBlank()) append(" (started $lastStarted)")
                if (!lastPhase.isNullOrBlank()) append(" during \"$lastPhase\" ($lastPercent%)")
                if (!lastDetail.isNullOrBlank()) append(" — $lastDetail")
                append(".")
            }
            !lastStarted.isNullOrBlank() && entries.isNotEmpty() ->
                "Last process ($lastStarted): ${lastPhase ?: "Finished"} ($lastPercent%)."
            else -> null
        }

        return PreviousSessionSnapshot(
            logs = entries,
            wasInterrupted = wasInterrupted,
            summary = summary
        )
    }

    fun startSession(label: String, initialEntries: List<LogEntry>) = synchronized(lock) {
        val startedAt = dateTimeFormat.format(Date())
        prefs.edit()
            .putBoolean(KEY_WAS_RUNNING, true)
            .putString(KEY_LAST_STARTED, startedAt)
            .putString(KEY_LAST_PHASE, label)
            .putInt(KEY_LAST_PERCENT, 0)
            .putString(KEY_LAST_DETAIL, "Starting...")
            .remove(KEY_CRASH_SUMMARY)
            .commit()

        runCatching {
            val header = formatLogLine(
                LogEntry(
                    timestamp = startedAt.substringAfter(' '),
                    level = LogLevel.INFO,
                    message = "=== Session started: $label ($startedAt) ==="
                )
            )
            val body = initialEntries.joinToString("\n") { formatLogLine(it) }
            logFile.writeText(if (body.isEmpty()) "$header\n" else "$header\n$body\n", Charsets.UTF_8)
        }
    }

    fun append(entry: LogEntry) = synchronized(lock) {
        runCatching {
            logFile.appendText(formatLogLine(entry) + "\n", Charsets.UTF_8)
        }
    }

    fun updateStatus(phaseLabel: String, percent: Int, detail: String) = synchronized(lock) {
        prefs.edit()
            .putString(KEY_LAST_PHASE, phaseLabel)
            .putInt(KEY_LAST_PERCENT, percent.coerceIn(0, 100))
            .putString(KEY_LAST_DETAIL, detail.take(200))
            .apply()
    }

    fun finishSession(phaseLabel: String, percent: Int, detail: String) = synchronized(lock) {
        prefs.edit()
            .putBoolean(KEY_WAS_RUNNING, false)
            .putString(KEY_LAST_PHASE, phaseLabel)
            .putInt(KEY_LAST_PERCENT, percent.coerceIn(0, 100))
            .putString(KEY_LAST_DETAIL, detail.take(200))
            .commit()
    }

    fun recordCrash(throwable: Throwable) = synchronized(lock) {
        val summary = "${throwable.javaClass.simpleName}: ${throwable.message ?: "Unexpected error"}"
        val stack = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
            .lines()
            .take(12)
            .joinToString(" | ")
        val nowTime = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

        prefs.edit()
            .putBoolean(KEY_WAS_RUNNING, true)
            .putString(KEY_CRASH_SUMMARY, summary.take(200))
            .commit()

        runCatching {
            logFile.appendText(
                formatLogLine(LogEntry(nowTime, LogLevel.ERROR, "CRASH: $summary")) + "\n" +
                    formatLogLine(LogEntry(nowTime, LogLevel.ERROR, "TRACE: $stack")) + "\n",
                Charsets.UTF_8
            )
        }
    }

    fun clearPreviousCrashFlag() = synchronized(lock) {
        prefs.edit()
            .putBoolean(KEY_WAS_RUNNING, false)
            .remove(KEY_CRASH_SUMMARY)
            .apply()
    }

    fun clearSavedLogs() = synchronized(lock) {
        runCatching { logFile.delete() }
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "winboot_session"
        private const val LOG_FILE_NAME = "last_process_log.txt"
        private const val MAX_SAVED_LINES = 250

        private const val KEY_WAS_RUNNING = "was_running"
        private const val KEY_LAST_STARTED = "last_started"
        private const val KEY_LAST_PHASE = "last_phase"
        private const val KEY_LAST_PERCENT = "last_percent"
        private const val KEY_LAST_DETAIL = "last_detail"
        private const val KEY_CRASH_SUMMARY = "crash_summary"

        internal fun formatLogLine(entry: LogEntry): String {
            val cleanMsg = entry.message.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
            return "${entry.timestamp}\t${entry.level.name}\t$cleanMsg"
        }

        internal fun parseLogLine(line: String): LogEntry? {
            if (line.isBlank()) return null
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) return null
            val level = runCatching { LogLevel.valueOf(parts[1]) }.getOrDefault(LogLevel.INFO)
            return LogEntry(timestamp = parts[0], level = level, message = parts[2])
        }
    }
}
