package com.mhrgl.aipbx.model

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

data class ServerInfo(
    @SerializedName("success") val success: Boolean,
    @SerializedName("service") val service: String?,
    @SerializedName("version") val version: String?,
    @SerializedName("site_title") val siteTitle: String?,
    @SerializedName("brand_title") val brandTitle: String?,
    @SerializedName("brand_sub") val brandSub: String?,
    @SerializedName("server_time") val serverTime: Long?,
    // The company's own look (absent on older servers): paths on the server.
    @SerializedName("logo_url") val logoUrl: String? = null,
    @SerializedName("logo_url_dark") val logoUrlDark: String? = null,
    @SerializedName("logo_style") val logoStyle: String? = null,
    @SerializedName("favicon_url") val faviconUrl: String? = null,
    @SerializedName("brand_color") val brandColor: String? = null
)

data class PushConfig(
    @SerializedName("enabled") val enabled: Boolean = false,
    @SerializedName("provider") val provider: String = "none",
    @SerializedName("fcm_project_id") val fcmProjectId: String? = null,
    @SerializedName("fcm_app_id") val fcmAppId: String? = null,
    @SerializedName("fcm_api_key") val fcmApiKey: String? = null,
    @SerializedName("fcm_sender_id") val fcmSenderId: String? = null
)

data class LoginResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("error") val error: String?,
    @SerializedName("token") val token: String?,
    @SerializedName("user") val user: UserProfile?,
    @SerializedName("sip") val sip: SipCredentials?,
    @SerializedName("push_config") val pushConfig: PushConfig? = null,
    /** Two-step verification is on for the account: a 6-digit code is needed with the password. */
    @SerializedName("otp_required") val otpRequired: Boolean = false
)

/** The server accepted the password but asks for the two-step verification code (or the code is wrong). */
class OtpRequiredException(message: String) : Exception(message)

/** The server rejected the session for good (401/403: expired, password changed, account inactive). */
class SessionExpiredException(message: String) : Exception(message)

data class UserProfile(
    @SerializedName("id") val id: Int,
    @SerializedName("username") val username: String,
    @SerializedName("full_name") val fullName: String?,
    @SerializedName("extension") val extension: String,
    @SerializedName("role") val role: String?
)

data class SipCredentials(
    @SerializedName("extension") val extension: String,
    @SerializedName("sip_username") val sipUsername: String,
    @SerializedName("sip_password") val sipPassword: String,
    @SerializedName("domain") val domain: String,
    @SerializedName("ws_url") val wsUrl: String,
    @SerializedName("turn") val turn: TurnConfig?
)

data class TurnConfig(
    @SerializedName("username") val username: String?,
    @SerializedName("credential") val credential: String?,
    @SerializedName("urls") val urls: List<String>?
)

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED
}

enum class CallStatus {
    IDLE,
    CONNECTING,
    RINGING_OUTGOING,
    RINGING_INCOMING,
    ACTIVE,
    ON_HOLD,
    ENDED
}

/** One voicemail message of the user's own mailbox (api/mobile/voicemail.php). */
data class VoicemailMessage(
    @SerializedName("id") val id: String,
    @SerializedName("new") val isNew: Boolean,
    @SerializedName("caller_name") val callerName: String?,
    @SerializedName("caller_number") val callerNumber: String?,
    @SerializedName("time") val time: String?,
    @SerializedName("duration") val duration: Int,
    @SerializedName("has_audio") val hasAudio: Boolean,
    // Voicemail as text (server 1.24+), empty without.
    @SerializedName("summary") val summary: String? = null,
    @SerializedName("transcript") val transcript: String? = null
)

data class VoicemailResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("messages") val messages: List<VoicemailMessage>?,
    @SerializedName("new_count") val newCount: Int,
    @SerializedName("id") val id: String?,
    @SerializedName("error") val error: String?
)

data class CallHistoryResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("extension") val extension: String?,
    @SerializedName("filter") val filter: String?,
    @SerializedName("total_returned") val totalReturned: Int,
    @SerializedName("stats") val stats: CallStats?,
    @SerializedName("calls") val calls: List<CallRecord>?
)

data class CallStats(
    @SerializedName("total_calls") val totalCalls: Int,
    @SerializedName("incoming_calls") val incomingCalls: Int,
    @SerializedName("outgoing_calls") val outgoingCalls: Int,
    @SerializedName("missed_calls") val missedCalls: Int,
    @SerializedName("total_billsec") val totalBillsec: Int
)

data class CallRecord(
    @SerializedName("id") val id: Long,
    /** Key for hiding the call from the own history (server 1.5.3+); null on older servers. */
    @SerializedName("call_key") val callKey: String? = null,
    @SerializedName("calldate") val calldate: String,
    @SerializedName("direction") val direction: String, // "in", "out", "missed"
    @SerializedName("party") val party: String,
    @SerializedName("party_name") val partyName: String?,
    @SerializedName("duration") val duration: Int,
    @SerializedName("billsec") val billsec: Int,
    @SerializedName("disposition") val disposition: String?,
    @SerializedName("channel") val channel: String?
)

data class ContactsResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("total") val total: Int,
    @SerializedName("contacts") val contacts: List<ContactItem>?
)

data class ContactItem(
    @SerializedName("extension") val extension: String,
    @SerializedName("name") val name: String,
    @SerializedName("role") val role: String?,
    /** Role in the app's language (built-in roles) or as named by the admin. */
    @SerializedName("role_name") val roleName: String? = null,
    @SerializedName("status") val status: String, // "online", "busy", "offline"
    @SerializedName("sip_status") val sipStatus: String?,
    @SerializedName("webrtc_status") val webrtcStatus: String?,
    @SerializedName("mob_webrtc_status") val mobWebrtcStatus: String? = null
)

data class FeaturesResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("message") val message: String?,
    @SerializedName("features") val features: FeatureSettings?
)

data class FeatureSettings(
    @SerializedName("extension") val extension: String,
    @SerializedName("dnd_enabled") val dndEnabled: Boolean,
    @SerializedName("call_forward_number") val callForwardNumber: String?,
    @SerializedName("cf_busy_number") val cfBusyNumber: String? = null,
    @SerializedName("cf_noanswer_number") val cfNoAnswerNumber: String? = null,
    @SerializedName("cf_noanswer_timeout") val cfNoAnswerTimeout: Int? = 20,
    @SerializedName("allowed_phone_mode") val allowedPhoneMode: String? = "both",
    // Server 1.22+: video calls on for the PBX and allowed for this user.
    @SerializedName("video") val video: VideoSettings? = null,
    @SerializedName("chat_calls") val chatCalls: Boolean = false,
    // Server 1.87+: enabled external inbox plugins (WhatsApp, Telegram, Messenger, SMS) visible to this user.
    @SerializedName("external_channels") val externalChannels: List<ExternalChannelInfo>? = null
)

data class ExternalChannelAccount(
    @SerializedName("id") val id: String = "",
    @SerializedName("label") val label: String = "",
    @SerializedName("address") val address: String = ""
)

data class ExternalChannelInfo(
    @SerializedName("slug") val slug: String = "",
    @SerializedName("label") val label: String = "",
    @SerializedName("icon") val icon: String = "chat",
    @SerializedName("color") val color: String = "#2563EB",
    @SerializedName("capabilities") val capabilities: List<String> = emptyList(),
    @SerializedName("accounts") val accounts: List<ExternalChannelAccount> = emptyList()
)

data class ExternalAgent(
    @SerializedName("id") val id: Int = 0,
    @SerializedName("name") val name: String = ""
)

data class ExternalThread(
    @SerializedName("channel") val channel: String = "",
    @SerializedName("channel_label") val channelLabel: String = "",
    @SerializedName("channel_icon") val channelIcon: String = "chat",
    @SerializedName("channel_color") val channelColor: String = "#2563EB",
    @SerializedName("thread_id") val threadId: String = "",
    @SerializedName("account_id") val accountId: String = "",
    @SerializedName("account_label") val accountLabel: String = "",
    @SerializedName("peer_id") val peerId: String = "",
    @SerializedName("peer_name") val peerName: String = "",
    @SerializedName("status") val status: String = "assigned",
    @SerializedName("assigned_user_id") val assignedUserId: Int? = null,
    @SerializedName("last_message_at") val lastMessageAt: String = "",
    @SerializedName("last_preview") val lastPreview: String = "",
    @SerializedName("unread_count") val unreadCount: Int = 0,
    @SerializedName("window_open") val windowOpen: Boolean = true,
    @SerializedName("agents") val agents: List<ExternalAgent> = emptyList()
)

data class ExternalMessage(
    @SerializedName("id") val id: String = "",
    @SerializedName("direction") val direction: String = "in",
    @SerializedName("sender") val sender: String = "",
    @SerializedName("msg_type") val msgType: String = "text",
    @SerializedName("body") val body: String = "",
    @SerializedName("filename") val filename: String = "",
    @SerializedName("has_media") val hasMedia: Boolean = false,
    @SerializedName("media_id") val mediaId: String = "",
    @SerializedName("status") val status: String = "sent",
    @SerializedName("error_detail") val errorDetail: String = "",
    @SerializedName("created_at") val createdAt: String = ""
)

data class ExternalEvent(
    @SerializedName("id") val id: String = "",
    @SerializedName("event_type") val eventType: String = "",
    @SerializedName("actor") val actor: String = "",
    @SerializedName("target") val target: String = "",
    @SerializedName("note") val note: String = "",
    @SerializedName("created_at") val createdAt: String = ""
)

data class ExternalTemplate(
    @SerializedName("name") val name: String = "",
    @SerializedName("language") val language: String = "",
    @SerializedName("header") val header: String = "",
    @SerializedName("body") val body: String = ""
)

data class ExternalInboxListResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("error") val error: String? = null,
    @SerializedName("channels") val channels: List<ExternalChannelInfo> = emptyList(),
    @SerializedName("threads") val threads: List<ExternalThread> = emptyList(),
    @SerializedName("total_unread") val totalUnread: Int = 0
)

data class ExternalThreadResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("error") val error: String? = null,
    @SerializedName("channel") val channel: ExternalChannelInfo? = null,
    @SerializedName("thread") val thread: ExternalThread? = null,
    @SerializedName("messages") val messages: List<ExternalMessage> = emptyList(),
    @SerializedName("events") val events: List<ExternalEvent> = emptyList()
)

data class ExternalTemplatesResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("error") val error: String? = null,
    @SerializedName("templates") val templates: List<ExternalTemplate> = emptyList()
)

data class ExternalActionResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("error") val error: String? = null,
    @SerializedName("thread_id") val threadId: String? = null,
    @SerializedName("unconfirmed") val unconfirmed: Boolean = false
)

data class ExternalAttachmentData(
    val bytes: ByteArray,
    val mime: String,
    val filename: String
)

data class VideoSettings(
    @SerializedName("enabled") val enabled: Boolean,
    @SerializedName("resolution") val resolution: String? = "1280x720",
    @SerializedName("fps") val fps: Int? = 24
)

data class AgentQueueItem(
    @SerializedName("id") val id: Int = 0,
    @SerializedName("queue_name") val queueName: String,
    @SerializedName("title") val title: String,
    @SerializedName("assigned") val assigned: Boolean = false,
    @SerializedName("is_static") val isStatic: Boolean = false,
    @SerializedName("in_queue") val inQueue: Boolean = false,
    @SerializedName("is_paused") val isPaused: Boolean = false,
    @SerializedName("device_offline") val deviceOffline: Boolean = false,
    @SerializedName("waiting_count") val waitingCount: Int = 0
)

data class AgentPauseReasonOption(
    @SerializedName("value") val value: String? = null,
    @SerializedName("reason_key") val reasonKey: String? = null,
    @SerializedName("label") val label: String? = null,
    @SerializedName("icon") val icon: String? = null
)

data class AgentStatusResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("can_operate") val canOperate: Boolean = false,
    @SerializedName("agent_extension") val agentExtension: String = "",
    @SerializedName("is_logged_in") val isLoggedIn: Boolean = false,
    @SerializedName("is_paused") val isPaused: Boolean = false,
    @SerializedName("pause_reason") val pauseReason: String? = null,
    @SerializedName("pause_reason_label") val pauseReasonLabel: String? = null,
    @SerializedName("pause_duration") val pauseDuration: Int = 0,
    @SerializedName("queues") val queues: List<AgentQueueItem>? = emptyList(),
    @SerializedName("reasons") val reasons: List<String>? = emptyList(),
    @SerializedName("reason_icons") val reasonIcons: Map<String, String>? = emptyMap(),
    @SerializedName("reason_options") val reasonOptions: List<AgentPauseReasonOption>? = null,
    @SerializedName("message") val message: String? = null,
    @SerializedName("error") val error: String? = null
)

data class FcmTokenResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("message") val message: String?,
    @SerializedName("device_id") val deviceId: String?,
    @SerializedName("id") val id: Int?
)

// --- CHAT & MEDIA MODELS ---

data class ChatConversationsResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("conversations") val conversations: List<ChatConversation>?
)

data class ChatConversation(
    @SerializedName("id") val id: Int,
    @SerializedName("type") val type: String,
    @SerializedName("direct_key") val directKey: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("avatar_url") val avatarUrl: String? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("created_by") val createdBy: String,
    @SerializedName("last_message_text") val lastMessageText: String? = null,
    @SerializedName("last_message_at") val lastMessageAt: String? = null,
    @SerializedName("last_system_event") val lastSystemEvent: String? = null,
    @SerializedName("last_system_meta") val lastSystemMeta: String? = null,
    @SerializedName("unread_count") val unreadCount: Int = 0,
    @SerializedName("target_ext") val targetExt: String? = null,
    @SerializedName("target_name") val targetName: String? = null,
    @SerializedName("target_online") val targetOnline: Boolean = false,
    @SerializedName("member_count") val memberCount: Int = 0,
    @SerializedName("online_count") val onlineCount: Int = 0,
    @SerializedName("my_role") val myRole: String? = null,
    @SerializedName("participants") val participants: List<ChatParticipant>? = null
)

data class ChatParticipant(
    @SerializedName("conversation_id") val conversationId: Int = 0,
    @SerializedName("extension") val extension: String,
    @SerializedName("name") val name: String? = null,
    @SerializedName("role") val role: String = "member",
    @SerializedName("joined_at") val joinedAt: String? = null,
    @SerializedName("is_online") var isOnline: Boolean = false
)

data class ChatMessagesResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("messages") val messages: List<ChatMessage>?
)

data class ChatMessage(
    @SerializedName("id") val id: Long,
    @SerializedName("conversation_id") val conversationId: Int,
    @SerializedName("sender_ext") val senderExt: String,
    @SerializedName("sender_name") val senderName: String,
    @SerializedName("msg_type") val msgType: String,
    @SerializedName("message") val message: String? = null,
    @SerializedName("attachment_url") val attachmentUrl: String? = null,
    @SerializedName("file_name") val fileName: String? = null,
    @SerializedName("file_size") val fileSize: Long = 0,
    @SerializedName("mime_type") val mimeType: String? = null,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("is_me") var isMe: Boolean = false,
    @SerializedName("system_event") val systemEvent: String? = null,
    @SerializedName("system_meta") val systemMeta: String? = null,
    /** Own messages: "sent", "delivered" or "read". */
    @SerializedName("status") var status: String? = null,
    /** Deleted by its sender: text and attachment are cleared on the server. */
    @SerializedName("is_deleted") val isDeleted: Boolean = false
)

data class ChatUploadResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("msg_type") val msgType: String? = null,
    @SerializedName("attachment_url") val attachmentUrl: String? = null,
    @SerializedName("thumb_url") val thumbUrl: String? = null,
    @SerializedName("file_name") val fileName: String? = null,
    @SerializedName("file_size") val fileSize: Long = 0,
    @SerializedName("mime_type") val mimeType: String? = null,
    @SerializedName("error") val error: String? = null
)

data class DirectChatResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("conversation") val conversation: ChatConversation?
)

data class GroupChatResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("conversation") val conversation: ChatConversation?,
    @SerializedName("error") val error: String? = null
)

data class GroupMembersAddedResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("added") val added: List<String>? = null,
    @SerializedName("error") val error: String? = null
)

data class GenericChatActionResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("error") val error: String? = null
)

data class ChatCallInfo(
    @SerializedName("id") val id: Long,
    @SerializedName("conversation_id") val conversationId: Int,
    @SerializedName("video") val video: Boolean,
    @SerializedName("started_by") val startedBy: String? = null,
    @SerializedName("dial") val dial: String
)

data class ChatCallResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("created") val created: Boolean = false,
    @SerializedName("call") val call: ChatCallInfo? = null,
    @SerializedName("error") val error: String? = null
)

/** The server answered 410: the call has ended (or was never closed and is too old to join). */
class ChatCallEndedException(message: String) : Exception(message)

data class ChatCallMeta(
    val callId: Long,
    val video: Boolean,
    val actor: String? = null,
    val duration: Int? = null,
    val parties: Int? = null
)

private val chatCallMetaGson = Gson()

fun parseChatCallMeta(systemMeta: String?): ChatCallMeta? {
    if (systemMeta.isNullOrBlank()) return null
    return try {
        val obj = chatCallMetaGson.fromJson(systemMeta, JsonObject::class.java) ?: return null
        fun str(key: String): String? {
            val el = obj.get(key) ?: return null
            return if (el.isJsonNull) null else el.asString
        }
        val callId = str("call_id")?.toLongOrNull() ?: return null
        val videoRaw = str("video")
        val video = videoRaw == "1" || videoRaw.equals("true", ignoreCase = true)
        val actor = str("actor")?.takeIf { it.isNotEmpty() }
        val duration = str("duration")?.toIntOrNull()
        val parties = str("parties")?.toIntOrNull()
        ChatCallMeta(
            callId = callId,
            video = video,
            actor = actor,
            duration = duration,
            parties = parties
        )
    } catch (_: Exception) {
        null
    }
}

