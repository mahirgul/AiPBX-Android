package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.util.L10n
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.util.DiagnosticLogStore

class AiPbxFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        DiagnosticLogStore.i(TAG, "New FCM Token received: ${token.take(15)}...")
        val prefs = AppPreferences.getInstance(this)
        if (prefs.pushConfig?.let { it.enabled && it.provider == "fcm" } != true) return
        val session = prefs.sessionSnapshot() ?: return
        prefs.fcmToken = token
        FcmHelper.notifyStatusChanged()
        FcmHelper.sendTokenToServer(this, token, session)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val prefs = AppPreferences.getInstance(this)
        if (!prefs.isLoggedIn) {
            Log.d(TAG, "Ignoring incoming FCM push because user is logged out")
            return
        }
        val pushConfig = prefs.pushConfig ?: return
        if (!pushConfig.enabled || pushConfig.provider != "fcm") return
        val sender = remoteMessage.from
        if (!pushConfig.fcmSenderId.isNullOrBlank() && sender != pushConfig.fcmSenderId) {
            Log.w(TAG, "Ignoring FCM push from unexpected sender")
            return
        }
        PbxForegroundService.ensureNotificationChannels(this)
        val data = remoteMessage.data
        val action = data["action"] ?: "incoming_call"
        val liveWsActive = PbxForegroundService.isServiceRunning &&
            com.mhrgl.aipbx.data.ChatWebSocketManager.instance.isConnected
        DiagnosticLogStore.i(TAG, "FCM received: action=$action (liveWs=$liveWsActive)")

        when (action) {
            "incoming_call" -> {
                DiagnosticLogStore.i(TAG, "Waking up PbxForegroundService for incoming_call push")

                // Ensure foreground service is running and reconnects SIP to receive the incoming INVITE;
                // if Android blocks background FGS start, show a high-priority fallback notification.
                val started = PbxForegroundService.startWithAction(this, PbxForegroundService.ACTION_FCM_WAKE)
                if (!started) {
                    showFallbackIncomingCallNotification(
                        callerName = data["caller_name"]?.takeIf { it.isNotBlank() } ?: data["caller_id"].orEmpty(),
                        callerNumber = data["caller_id"].orEmpty()
                    )
                }
            }
            "voicemail" -> {
                if (liveWsActive) {
                    // PbxForegroundService.onVoicemail already displayed this alert via live WebSocket.
                    return
                }
                VoicemailNotifications.show(
                    this, data["caller"] ?: "", data["duration"]?.toIntOrNull() ?: 0, data["new_count"]?.toIntOrNull() ?: 1,
                    data["text"] ?: ""
                )
            }
            "test_push" -> {
                val title = data["title"] ?: getString(R.string.app_name)
                val body = data["body"] ?: L10n.str(R.string.push_test_body)
                showTestNotification(title, body)
            }
            "external_message" -> {
                if (liveWsActive) {
                    // PbxForegroundService.onExternalMessage already posted the live WebSocket alert.
                    return
                }
                val extChannel = data["external_channel"]?.trim().orEmpty()
                    .ifEmpty { data["channel"]?.trim().orEmpty() }
                val extThreadId = data["external_thread_id"]?.trim().orEmpty()
                    .ifEmpty { data["thread_id"]?.trim().orEmpty() }
                if (extChannel.isNotEmpty() && extThreadId.isNotEmpty()) {
                    handleExternalMessagePush(extChannel, extThreadId, data)
                }
            }
            "new_message", "group_created", "group_member_added" -> {
                if (action == "new_message" && liveWsActive) {
                    // PbxForegroundService.onNewMessage already posted the live WebSocket alert
                    // (including external app_notice and group call_started Join notifications).
                    return
                }
                val extChannel = data["external_channel"]?.trim().orEmpty()
                val extThreadId = data["external_thread_id"]?.trim().orEmpty()
                if (extChannel.isNotEmpty() && extThreadId.isNotEmpty()) {
                    handleExternalMessagePush(extChannel, extThreadId, data)
                    return
                }
                val convId = data["conversation_id"]?.toIntOrNull() ?: 0
                if (convId > 0 && com.mhrgl.aipbx.ui.ChatKeys.activeConversationId == convId) {
                    return
                }
                val isCallStarted = data["system_event"] == "call_started"
                val isAppNotice = data["system_event"] == "app_notice"
                val callId = if (isCallStarted) data["call_id"]?.toLongOrNull() ?: 0L else 0L
                val callVideo = if (isCallStarted) {
                    val v = data["call_video"]?.trim()?.lowercase()
                    v == "1" || v == "true"
                } else {
                    false
                }
                val convType = data["conversation_type"] ?: "direct"
                val isGroup = convType == "group" || isCallStarted
                val senderExt = data["sender_ext"] ?: ""
                val groupTitle = data["group_title"]?.takeIf { it.isNotBlank() }
                val rawTitle = data["title"]?.takeIf { it.isNotBlank() }
                val title = rawTitle ?: groupTitle ?: if (isCallStarted) {
                    L10n.str(if (callVideo) R.string.ui_video_call else R.string.ui_call)
                } else {
                    L10n.str(R.string.push_new_message_title)
                }
                val senderName = data["sender_name"]?.takeIf { it.isNotBlank() } ?: senderExt
                val rawBody = data["body"]?.takeIf { it.isNotBlank() }
                val body = rawBody ?: if (isCallStarted) {
                    val callLabel = L10n.str(if (callVideo) R.string.ui_video_call else R.string.ui_call)
                    if (senderName.isNotBlank()) "$senderName: $callLabel" else callLabel
                } else {
                    L10n.str(R.string.push_new_message)
                }
                val targetName = if (isGroup) (groupTitle ?: title) else senderName
                val targetExt = if (isGroup) "" else senderExt
                showChatNotification(
                    title = title,
                    body = body,
                    convId = convId,
                    targetExt = targetExt,
                    targetName = targetName,
                    isGroup = isGroup,
                    allowReply = !isCallStarted && !isAppNotice,
                    callId = callId,
                    callVideo = callVideo
                )
            }
            else -> {
                if (!BackgroundModePolicy.shouldUsePushWakeMode(prefs)) {
                    Log.d(TAG, "Unknown push action: $action, ensuring service is alive")
                    PbxForegroundService.startWithAction(this, PbxForegroundService.ACTION_WATCHDOG)
                } else {
                    Log.d(TAG, "Unknown push action: $action ignored in Push-to-Wake mode")
                }
            }
        }
    }

    private fun handleExternalMessagePush(channel: String, threadId: String, data: Map<String, String>) {
        val key = com.mhrgl.aipbx.ui.ChatKeys.canonicalExternalKey(channel, threadId)
        if (com.mhrgl.aipbx.ui.ChatKeys.activeExternalThreadKey == key) {
            return
        }
        val title = data["title"]?.takeIf { it.isNotBlank() }
            ?: data["group_title"]?.takeIf { it.isNotBlank() }
            ?: channel.replaceFirstChar { it.uppercase() }
        val body = data["body"]?.takeIf { it.isNotBlank() }
            ?: L10n.str(R.string.push_new_message)
        ChatNotifications.showExternal(
            context = this,
            channel = channel,
            threadId = threadId,
            title = title,
            body = body
        )
    }

    private fun showChatNotification(
        title: String,
        body: String,
        convId: Int,
        targetExt: String,
        targetName: String,
        isGroup: Boolean,
        allowReply: Boolean = true,
        callId: Long = 0L,
        callVideo: Boolean = false
    ) {
        ChatNotifications.show(
            context = this,
            title = title,
            body = body,
            convId = convId,
            targetExt = targetExt,
            targetName = targetName,
            isGroup = isGroup,
            allowReply = allowReply,
            callId = callId,
            callVideo = callVideo
        )
    }

    private fun showFallbackIncomingCallNotification(callerName: String, callerNumber: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openIntent = Intent(this, com.mhrgl.aipbx.ui.DialerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = android.app.PendingIntent.getActivity(
            this, 9998, openIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val label = callerName.ifBlank { callerNumber.ifBlank { getString(R.string.app_name) } }
        val notif = NotificationCompat.Builder(this, PbxForegroundService.CHANNEL_ID_CALLS)
            .setContentTitle(getString(R.string.notif_call_incoming_title))
            .setContentText(getString(R.string.notif_call_incoming_desc, label))
            .setSmallIcon(R.drawable.ic_stat_aipbx)
            .setColor(0xFF0284C7.toInt())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(PbxForegroundService.NOTIFICATION_ID_CALL, notif)
    }

    private fun showTestNotification(title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notif = NotificationCompat.Builder(this, PbxForegroundService.CHANNEL_ID_SERVICE)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_stat_aipbx)
            .setColor(0xFF0284C7.toInt())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(9999, notif)
    }

    companion object {
        private const val TAG = "AiPbxFcmService"
    }
}
