package com.mhrgl.aipbx.util

import com.mhrgl.aipbx.R
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.mhrgl.aipbx.BuildConfig
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.service.BackgroundModePolicy
import com.mhrgl.aipbx.service.PbxForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogManager {

    private const val TAG = "AppLogManager"

    /**
     * Collects device and system info and joins it with the current Logcat output.
     */
    suspend fun collectLogs(context: Context): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val prefs = AppPreferences.getInstance(context)
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
        val now = dateFormat.format(Date())

        val pushCfg = prefs.pushConfig
        val pushSummary = when {
            pushCfg == null -> "None"
            pushCfg.enabled -> "Enabled (${pushCfg.provider})"
            else -> "Disabled (${pushCfg.provider})"
        }
        val bgMode = if (BackgroundModePolicy.shouldUsePushWakeMode(prefs)) {
            "Push-to-Wake (FCM)"
        } else {
            "Always-Connected"
        }
        val batteryExempt = runCatching {
            if (BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)) "Yes" else "No"
        }.getOrDefault("Unknown")

        sb.append("====================================================\n")
        sb.append("            AI PBX SYSTEM & DIAGNOSTIC REPORT         \n")
        sb.append("====================================================\n")
        sb.append("Date & Time      : $now\n")
        sb.append("App Version      : v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})\n")
        sb.append("Package          : ${context.packageName}\n")
        sb.append("Device           : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})\n")
        sb.append("Android Version  : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("CPU ABI          : ${Build.SUPPORTED_ABIS.joinToString(", ")}\n")
        sb.append("----------------------------------------------------\n")
        sb.append("PBX Server       : ${prefs.serverUrl}\n")
        sb.append("Domain           : ${prefs.domain}\n")
        sb.append("Extension        : ${prefs.extension}\n")
        sb.append("Username         : ${prefs.username}\n")
        sb.append("Full Name        : ${prefs.fullName}\n")
        sb.append("WebSocket URL    : ${prefs.wsUrl}\n")
        sb.append("TURN Server      : ${prefs.turnUrl ?: "None"}\n")
        sb.append("Push Config      : $pushSummary\n")
        sb.append("FCM Token        : ${if (!prefs.fcmToken.isNullOrEmpty()) "Present (${prefs.fcmToken?.take(15)}...)" else "None"}\n")
        sb.append("Background Mode  : $bgMode (stayConnected=${prefs.stayConnected})\n")
        sb.append("Battery Exempt   : $batteryExempt\n")
        sb.append("Service Running  : ${if (PbxForegroundService.isServiceRunning) "Yes" else "No"}\n")
        sb.append("Network Type     : ${getActiveNetworkType(context)}\n")
        sb.append("====================================================\n\n")

        sb.append("--- APP DIAGNOSTIC LOG (in-app, survives OEM logcat restrictions) ---\n")
        val inAppLines = runCatching { DiagnosticLogStore.readRecentLines(1500) }.getOrDefault(emptyList())
        if (inAppLines.isEmpty()) {
            sb.append("(no in-app events recorded yet)\n")
        } else {
            for (entry in inAppLines) {
                sb.append(entry).append("\n")
            }
        }
        sb.append("\n")

        appendLastCrash(context, sb)
        appendRecentProcessExits(context, sb, dateFormat)

        sb.append("--- LOGCAT OUTPUT (recent events) ---\n")

        val logcatSb = StringBuilder()
        var process: Process? = null
        try {
            // Get the last 1500 lines from Logcat
            process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "1500"))
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    logcatSb.append(DiagnosticLogBuffer.sanitize(line!!)).append("\n")
                }
            }
            process.waitFor()
        } catch (e: Exception) {
            logcatSb.append("Logcat read error: ${e.message}\n")
            Log.e(TAG, "Logcat reading failed", e)
        } finally {
            runCatching { process?.destroy() }
        }
        val logcatText = logcatSb.toString()
        sb.append(logcatText)
        DiagnosticLogBuffer.detectVendorLogcatSuppression(logcatText)?.let { notice ->
            sb.append("[Note] ").append(notice).append("\n")
        }

        sb.toString()
    }

    private fun appendLastCrash(context: Context, sb: StringBuilder) {
        val crashFile = File(context.filesDir, "last_crash.txt")
        if (!crashFile.isFile || !crashFile.canRead()) return
        try {
            val content = crashFile.readText(Charsets.UTF_8).trim()
            if (content.isNotEmpty()) {
                val safe = DiagnosticLogBuffer.sanitize(content)
                sb.append("--- LAST UNCAUGHT CRASH (last_crash.txt) ---\n")
                sb.append(if (safe.length > 8192) safe.take(8192) + "\n...(truncated)" else safe)
                sb.append("\n\n")
            }
        } catch (_: Exception) {
            // Ignore unreadable crash file
        }
    }

    private fun appendRecentProcessExits(context: Context, sb: StringBuilder, dateFormat: SimpleDateFormat) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (reasons.isEmpty()) return
            sb.append("--- RECENT PROCESS EXITS (ApplicationExitInfo) ---\n")
            for (info in reasons) {
                val ts = dateFormat.format(Date(info.timestamp))
                val reason = DiagnosticLogBuffer.formatExitReason(info.reason)
                val desc = info.description?.let { DiagnosticLogBuffer.sanitize(it) }.orEmpty()
                sb.append("$ts | reason=$reason (${info.reason}) | status=${info.status} | importance=${info.importance} | pss=${info.pss}KB")
                if (desc.isNotEmpty()) {
                    sb.append(" | desc=$desc")
                }
                sb.append("\n")
            }
            sb.append("\n")
        } catch (_: Throwable) {
            // Ignore if OS restricts exit history
        }
    }

    /**
     * Determines the active network type (Wi-Fi, mobile, etc.)
     */
    private fun getActiveNetworkType(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "Unknown"
            val network = cm.activeNetwork ?: return "No Network"
            val caps = cm.getNetworkCapabilities(network) ?: return "Unknown"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "Other"
            }
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    /**
     * Saves the logs to a text file (in the Cache/Logs folder).
     */
    suspend fun saveLogsToFile(context: Context): File = withContext(Dispatchers.IO) {
        val logContent = collectLogs(context)
        val logsDir = File(context.cacheDir, "logs").apply { mkdirs() }
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val file = File(logsDir, "aipbx_logs_$timeStamp.txt")
        FileOutputStream(file).use { out ->
            out.write(logContent.toByteArray(Charsets.UTF_8))
        }
        file
    }

    /**
     * Saves the log file directly to the device's Downloads folder.
     * Gives the user local file access like a download link.
     */
    suspend fun exportLogsToDownloads(context: Context): Uri? = withContext(Dispatchers.IO) {
        val logContent = collectLogs(context)
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "aipbx_logs_$timeStamp.txt"

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AiPBX")
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { os ->
                        os.write(logContent.toByteArray(Charsets.UTF_8))
                    }
                    return@withContext uri
                }
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloadsDir, "AiPBX").apply { mkdirs() }
                val targetFile = File(targetDir, fileName)
                FileOutputStream(targetFile).use { fos ->
                    fos.write(logContent.toByteArray(Charsets.UTF_8))
                }
                return@withContext Uri.fromFile(targetFile)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving to Downloads", e)
        }
        null
    }

    /**
     * Opens export / sharing (share sheet) of the log file through FileProvider.
     */
    fun shareLogs(context: Context, logFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                logFile
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "AI PBX System Logs (${logFile.name})")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooser = Intent.createChooser(shareIntent, context.getString(R.string.logs_share_chooser)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share logs", e)
            Toast.makeText(context, context.getString(R.string.logs_share_failed, e.message), Toast.LENGTH_LONG).show()
        }
    }
}
