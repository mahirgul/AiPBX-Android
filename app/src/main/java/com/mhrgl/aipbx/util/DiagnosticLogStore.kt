package com.mhrgl.aipbx.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM rolling diagnostic buffer backed by an optional private file with rotation.
 *
 * Keeps diagnostic logs accessible on OEM ROMs (Honor/Huawei MagicOS/EMUI, Xiaomi, Android 16/17+)
 * where system `logcat` is disabled, empty, or vendor-encrypted (e.g. `(HKS)...(HKE)`).
 */
internal class DiagnosticLogBuffer(
    private val logFile: File? = null,
    private val maxMemoryLines: Int = DEFAULT_MAX_MEMORY_LINES,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES
) {
    private val lock = Any()
    private val memoryLines = ArrayDeque<String>(maxMemoryLines)
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aipbx-diag-log").apply { isDaemon = true }
    }

    fun append(level: Char, tag: String, message: String, throwable: Throwable? = null, timestampMs: Long = System.currentTimeMillis()) {
        val safeMsg = sanitize(message)
        val suffix = throwable?.let {
            val detail = sanitize(it.message ?: "")
            if (detail.isNotEmpty()) " | ${it.javaClass.simpleName}: $detail" else " | ${it.javaClass.simpleName}"
        } ?: ""
        val formatted = "${formatTimestamp(timestampMs)} $level/$tag: $safeMsg$suffix"

        synchronized(lock) {
            if (memoryLines.size >= maxMemoryLines) {
                memoryLines.removeFirst()
            }
            memoryLines.addLast(formatted)
        }

        val target = logFile ?: return
        runCatching {
            writer.execute { writeLineLocked(target, formatted) }
        }
    }

    /**
     * Reads up to [maxLines] recent lines. Prefers persisted rolling files (so logs from before an
     * OEM background kill or crash are included) and falls back to the in-memory ring buffer.
     */
    fun readRecentLines(maxLines: Int = DEFAULT_MAX_MEMORY_LINES): List<String> {
        val limit = maxLines.coerceAtLeast(1)
        val target = logFile
        if (target != null) {
            flushPendingWrites()
            val diskLines = readFilesTail(target, limit)
            if (diskLines.isNotEmpty()) {
                return diskLines
            }
        }
        synchronized(lock) {
            return if (memoryLines.size <= limit) {
                memoryLines.toList()
            } else {
                memoryLines.toList().takeLast(limit)
            }
        }
    }

    fun flushPendingWrites(timeoutMs: Long = 1000L) {
        if (logFile == null) return
        runCatching {
            writer.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun writeLineLocked(target: File, line: String) {
        try {
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() >= maxFileBytes) {
                val rotated = rotatedFile(target)
                if (rotated.exists()) rotated.delete()
                target.renameTo(rotated)
            }
            FileOutputStream(target, true).use { fos ->
                fos.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
        } catch (_: Throwable) {
            // Logging must never crash the app.
        }
    }

    private fun readFilesTail(target: File, maxLines: Int): List<String> {
        val combined = ArrayDeque<String>(maxLines)
        val files = listOf(rotatedFile(target), target)
        for (file in files) {
            if (!file.isFile || !file.canRead()) continue
            try {
                file.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    for (line in seq) {
                        if (combined.size >= maxLines) {
                            combined.removeFirst()
                        }
                        combined.addLast(line)
                    }
                }
            } catch (_: Throwable) {
                // Ignore unreadable log slice.
            }
        }
        return combined.toList()
    }

    companion object {
        const val DEFAULT_MAX_MEMORY_LINES = 1500
        const val DEFAULT_MAX_FILE_BYTES = 256L * 1024L

        private val TIMESTAMP_FORMAT = ThreadLocal.withInitial {
            SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        }

        private val BEARER_REGEX = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}""")
        private val AUTH_HEADER_REGEX = Regex("""(?i)\b((?:Proxy-)?Authorization)\s*:\s*[^\r\n]+""")
        private val KV_SECRET_REGEX = Regex("""(?i)\b(password|sip_password|sipPassword|turnPass|turn_credential|credential|secret|token|fcm_token|api_key|apiKey)\s*([=:])\s*(?:"([^"]*)"|'([^']*)'|([^\s,;}\]]+))""")
        private val JSON_SECRET_REGEX = Regex("""(?i)"(password|sip_password|sipPassword|turnPass|turn_credential|credential|secret|token|fcm_token|api_key|apiKey)"\s*:\s*"[^"]*"""")
        private val HKS_MARKER_REGEX = Regex("""\(HKS\)[0-9A-Fa-f]{32,}\(HKE\)""")

        internal fun rotatedFile(target: File): File = File(target.parentFile, "${target.name}.1")

        internal fun formatTimestamp(timestampMs: Long): String =
            TIMESTAMP_FORMAT.get()?.format(Date(timestampMs)) ?: timestampMs.toString()

        /**
         * Masks credentials/tokens and flattens control characters so logs are safe to share.
         */
        fun sanitize(raw: String): String {
            var s = AUTH_HEADER_REGEX.replace(raw, "$1: [REDACTED]")
            s = s
                .replace("\r\n", " | ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .trim()
            if (s.length > 600) {
                s = s.take(600) + "...(truncated)"
            }
            s = BEARER_REGEX.replace(s, "$1 [REDACTED]")
            s = JSON_SECRET_REGEX.replace(s, "\"$1\":\"[REDACTED]\"")
            s = KV_SECRET_REGEX.replace(s) { m ->
                val key = m.groupValues[1]
                val sep = m.groupValues[2]
                "$key$sep[REDACTED]"
            }
            return s
        }

        /**
         * Detects when OEM firmware (such as Honor/Huawei MagicOS `(HKS)...(HKE)`) encrypted or
         * suppressed system `logcat` output so the report clearly explains why logcat is blank.
         */
        fun detectVendorLogcatSuppression(logcatText: String): String? {
            if (HKS_MARKER_REGEX.containsMatchIn(logcatText)) {
                return "System logcat was encrypted/redacted by device firmware ((HKS)...(HKE), typical on Honor/Huawei MagicOS). Refer to APP DIAGNOSTIC LOG above."
            }
            val meaningfulLines = logcatText.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("--------- beginning of ") }
            if (meaningfulLines.isEmpty()) {
                return "System logcat returned no application entries (restricted by OS/OEM). Refer to APP DIAGNOSTIC LOG above."
            }
            return null
        }

        fun formatExitReason(reasonCode: Int): String = when (reasonCode) {
            0 -> "UNKNOWN"
            1 -> "EXIT_SELF"
            2 -> "SIGNALED"
            3 -> "LOW_MEMORY"
            4 -> "CRASH"
            5 -> "CRASH_NATIVE"
            6 -> "ANR"
            7 -> "INITIALIZATION_FAILURE"
            8 -> "PERMISSION_CHANGE"
            9 -> "EXCESSIVE_RESOURCE_USAGE"
            10 -> "USER_REQUESTED"
            11 -> "USER_STOPPED"
            12 -> "DEPENDENCY_DIED"
            13 -> "OTHER (OEM/system kill)"
            14 -> "FREEZER"
            15 -> "PACKAGE_STATE_CHANGE"
            16 -> "PACKAGE_UPDATED"
            else -> "CODE_$reasonCode"
        }
    }
}

/**
 * Application-wide leaf logger: writes to both Android Logcat and a private persistent rolling
 * buffer so customer diagnostic exports always contain SIP/WebRTC/FCM/service history even on
 * Honor, Huawei, Xiaomi, or Android 16/17+ devices that restrict system `logcat`.
 */
object DiagnosticLogStore {
    @Volatile
    private var buffer: DiagnosticLogBuffer = DiagnosticLogBuffer(logFile = null)

    @Volatile
    private var initialized: Boolean = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val file = File(File(context.applicationContext.filesDir, "logs"), "aipbx_runtime.log")
            val existing = buffer.readRecentLines()
            val newBuffer = DiagnosticLogBuffer(logFile = file)
            for (line in existing) {
                newBuffer.append('I', "Init", line)
            }
            buffer = newBuffer
            initialized = true
        }
    }

    fun d(tag: String, message: String) {
        val safe = DiagnosticLogBuffer.sanitize(message)
        runCatching { Log.d(tag, safe) }
        buffer.append('D', tag, message)
    }

    fun i(tag: String, message: String) {
        val safe = DiagnosticLogBuffer.sanitize(message)
        runCatching { Log.i(tag, safe) }
        buffer.append('I', tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val safe = DiagnosticLogBuffer.sanitize(message)
        runCatching {
            if (throwable != null) Log.w(tag, safe, throwable) else Log.w(tag, safe)
        }
        buffer.append('W', tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val safe = DiagnosticLogBuffer.sanitize(message)
        runCatching {
            if (throwable != null) Log.e(tag, safe, throwable) else Log.e(tag, safe)
        }
        buffer.append('E', tag, message, throwable)
    }

    fun readRecentLines(maxLines: Int = DiagnosticLogBuffer.DEFAULT_MAX_MEMORY_LINES): List<String> =
        buffer.readRecentLines(maxLines)

    fun flush() {
        buffer.flushPendingWrites()
    }
}
