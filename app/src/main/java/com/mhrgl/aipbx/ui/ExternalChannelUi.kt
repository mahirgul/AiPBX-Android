package com.mhrgl.aipbx.ui

import android.graphics.Color
import androidx.annotation.DrawableRes
import com.mhrgl.aipbx.R
import java.security.SecureRandom

/** Maps canonical external channel icon keywords and hex colors to Android UI resources. */
object ExternalChannelUi {

    private val random = SecureRandom()

    @DrawableRes
    fun iconRes(iconKey: String?): Int = when (iconKey?.lowercase()) {
        "whatsapp" -> R.drawable.ic_channel_whatsapp
        "telegram" -> R.drawable.ic_channel_telegram
        "messenger" -> R.drawable.ic_channel_messenger
        "sms" -> R.drawable.ic_channel_sms
        else -> R.drawable.ic_channel_external
    }

    fun colorInt(hexColor: String?, iconKey: String? = null): Int {
        if (!hexColor.isNullOrBlank()) {
            try {
                return Color.parseColor(hexColor)
            } catch (_: IllegalArgumentException) {
            }
        }
        return when (iconKey?.lowercase()) {
            "whatsapp" -> 0xFF25D366.toInt()
            "telegram" -> 0xFF0088CC.toInt()
            "messenger" -> 0xFF0084FF.toInt()
            "sms" -> 0xFF0EA5A4.toInt()
            else -> 0xFF2563EB.toInt()
        }
    }

    fun newRequestNonce(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    fun shortTimestamp(raw: String?): String {
        val s = raw?.trim() ?: return ""
        if (s.length >= 16 && s[10] == ' ') return s.substring(11, 16)
        if (s.length >= 16 && s[10] == 'T') return s.substring(11, 16)
        return s.take(16)
    }

    fun countTemplatePlaceholders(body: String): Int {
        val matches = Regex("\\{\\{(\\d+)\\}\\}").findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        return matches.maxOrNull() ?: 0
    }

    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")
    private val audioExtensions = setOf("ogg", "oga", "mp3", "m4a", "aac", "opus", "wav")

    fun isImageMedia(msgType: String?, filename: String?): Boolean {
        val t = msgType?.trim()?.lowercase() ?: ""
        if (t == "image" || t == "sticker") return true
        val ext = filename?.substringAfterLast('.', "")?.trim()?.lowercase() ?: ""
        return ext.isNotEmpty() && ext in imageExtensions
    }

    fun isAudioMedia(msgType: String?, filename: String?): Boolean {
        val t = msgType?.trim()?.lowercase() ?: ""
        if (t == "audio" || t == "voice") return true
        val ext = filename?.substringAfterLast('.', "")?.trim()?.lowercase() ?: ""
        return ext.isNotEmpty() && ext in audioExtensions
    }

    fun formatRecordingDuration(totalSeconds: Int): String {
        val safe = totalSeconds.coerceAtLeast(0)
        val mins = safe / 60
        val secs = safe % 60
        return String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
    }
}
