package com.mhrgl.aipbx.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.model.ChatConversation
import com.mhrgl.aipbx.model.ExternalThread

sealed class ChatListEntry {
    abstract val sortKey: String

    data class Internal(val conv: ChatConversation) : ChatListEntry() {
        override val sortKey: String get() = (conv.lastMessageAt ?: "").replace('T', ' ')
    }

    data class External(val thread: ExternalThread) : ChatListEntry() {
        override val sortKey: String get() = thread.lastMessageAt.replace('T', ' ')
    }
}

class ChatConversationAdapter(
    private val onConversationClick: (ChatConversation) -> Unit,
    private val onExternalThreadClick: (ExternalThread) -> Unit = {}
) : RecyclerView.Adapter<ChatConversationAdapter.ViewHolder>() {

    private val items = mutableListOf<ChatListEntry>()

    fun submitEntries(newList: List<ChatListEntry>) {
        items.clear()
        items.addAll(newList)
        notifyDataSetChanged()
    }

    fun submitList(newList: List<ChatConversation>) {
        submitEntries(newList.map { ChatListEntry.Internal(it) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_chat_conversation, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (val entry = items[position]) {
            is ChatListEntry.Internal -> holder.bindInternal(entry.conv)
            is ChatListEntry.External -> holder.bindExternal(entry.thread)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvAvatar)
        private val vOnlineDot: View = itemView.findViewById(R.id.vOnlineDot)
        private val tvTargetName: TextView = itemView.findViewById(R.id.tvTargetName)
        private val tvGroupTag: TextView = itemView.findViewById(R.id.tvGroupTag)
        private val tvTime: TextView = itemView.findViewById(R.id.tvTime)
        private val tvLastMessage: TextView = itemView.findViewById(R.id.tvLastMessage)
        private val tvUnreadBadge: TextView = itemView.findViewById(R.id.tvUnreadBadge)

        fun bindInternal(item: ChatConversation) {
            val isGroup = item.type == "group"

            if (isGroup) {
                val displayName = item.title ?: itemView.context.getString(R.string.group_chat)
                tvTargetName.text = displayName
                tvGroupTag.visibility = View.VISIBLE
                tvGroupTag.text = itemView.context.getString(R.string.ui_group)
                tvGroupTag.backgroundTintList = ColorStateList.valueOf(0xFFE0E7FF.toInt())
                tvGroupTag.setTextColor(0xFF4338CA.toInt())
                tvAvatar.text = "👥"
                tvAvatar.backgroundTintList = ColorStateList.valueOf(0xFF4F46E5.toInt())
                vOnlineDot.visibility = View.GONE
                val sysPreview = formatChatGroupSystemEvent(
                    itemView.context,
                    item.lastSystemEvent,
                    item.lastSystemMeta,
                    item.lastMessageText,
                    ""
                )
                tvLastMessage.text = sysPreview
                    ?: item.lastMessageText
                    ?: itemView.context.getString(R.string.group_members_count, item.memberCount.toString())
            } else {
                val displayName = item.targetName ?: item.targetExt
                    ?: itemView.context.getString(R.string.chat_user_fallback)
                tvTargetName.text = displayName
                tvGroupTag.visibility = View.GONE
                tvAvatar.text = displayName.take(1).uppercase()
                tvAvatar.backgroundTintList = null
                vOnlineDot.visibility = View.VISIBLE
                vOnlineDot.backgroundTintList = ColorStateList.valueOf(
                    if (item.targetOnline) 0xFF10B981.toInt() else 0xFF9CA3AF.toInt()
                )
                tvLastMessage.text = item.lastMessageText ?: itemView.context.getString(R.string.chat_started)
            }

            tvTime.text = formatChatTime(item.lastMessageAt)

            if (item.unreadCount > 0) {
                tvUnreadBadge.visibility = View.VISIBLE
                tvUnreadBadge.text = item.unreadCount.toString()
                tvUnreadBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(itemView.context, R.color.primary)
                )
            } else {
                tvUnreadBadge.visibility = View.GONE
            }

            itemView.setOnClickListener {
                onConversationClick(item)
            }
        }

        fun bindExternal(thread: ExternalThread) {
            val chColor = ExternalChannelUi.colorInt(thread.channelColor, thread.channelIcon)
            val displayName = thread.peerName.ifBlank { thread.peerId }
            val channelLabel = thread.channelLabel.ifBlank { thread.channel }

            tvTargetName.text = displayName
            tvGroupTag.visibility = View.VISIBLE
            tvGroupTag.text = channelLabel
            tvGroupTag.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(chColor, 36))
            tvGroupTag.setTextColor(chColor)

            tvAvatar.text = displayName.take(1).uppercase().ifBlank { "?" }
            tvAvatar.backgroundTintList = ColorStateList.valueOf(chColor)
            vOnlineDot.visibility = View.GONE

            tvLastMessage.text = thread.lastPreview.ifBlank {
                itemView.context.getString(R.string.chat_started)
            }
            tvTime.text = ExternalChannelUi.shortTimestamp(thread.lastMessageAt)

            if (thread.unreadCount > 0) {
                tvUnreadBadge.visibility = View.VISIBLE
                tvUnreadBadge.text = if (thread.unreadCount > 99) "99+" else thread.unreadCount.toString()
                tvUnreadBadge.backgroundTintList = ColorStateList.valueOf(chColor)
            } else {
                tvUnreadBadge.visibility = View.GONE
            }

            itemView.setOnClickListener {
                onExternalThreadClick(thread)
            }
        }

        private fun formatChatTime(dateStr: String?): String {
            if (dateStr.isNullOrEmpty()) return ""
            return try {
                if (dateStr.length >= 16) {
                    dateStr.substring(11, 16) // HH:mm
                } else {
                    dateStr
                }
            } catch (e: Exception) {
                dateStr
            }
        }
    }
}

internal fun formatChatGroupSystemEvent(
    context: android.content.Context,
    event: String?,
    metaRaw: String?,
    fallbackText: String?,
    fallbackActor: String
): String? {
    if (event.isNullOrBlank()) return null
    val meta = runCatching {
        if (metaRaw.isNullOrBlank()) null else org.json.JSONObject(metaRaw)
    }.getOrNull()
    val actor = meta?.optString("actor_name")?.trim().orEmpty()
        .ifEmpty { fallbackActor.trim() }
        .ifEmpty { meta?.optString("actor")?.trim().orEmpty() }
    val target = meta?.optString("target_name")?.trim().orEmpty()
        .ifEmpty { meta?.optString("target")?.trim().orEmpty() }
    val value = meta?.optString("value")?.trim().orEmpty()
    return when (event) {
        "group_created" -> if (actor.isNotEmpty() && value.isNotEmpty()) {
            context.getString(R.string.chat_sys_group_created, actor, value)
        } else {
            fallbackText
        }
        "member_added" -> if (actor.isNotEmpty() && target.isNotEmpty()) {
            context.getString(R.string.chat_sys_member_added, actor, target)
        } else {
            fallbackText
        }
        "member_removed" -> if (actor.isNotEmpty() && target.isNotEmpty()) {
            context.getString(R.string.chat_sys_member_removed, actor, target)
        } else {
            fallbackText
        }
        "member_left" -> if (actor.isNotEmpty()) {
            context.getString(R.string.chat_sys_member_left, actor)
        } else {
            fallbackText
        }
        "group_updated" -> if (actor.isNotEmpty()) {
            context.getString(R.string.chat_sys_group_updated, actor)
        } else {
            fallbackText
        }
        "call_started" -> if (actor.isNotEmpty()) {
            val isVideo = meta?.optString("video")?.trim() == "1"
            context.getString(
                if (isVideo) R.string.chat_call_started_video else R.string.chat_call_started_audio,
                actor
            )
        } else {
            fallbackText
        }
        "call_ended" -> {
            val dur = meta?.optString("duration")?.trim()?.toIntOrNull()
            val parties = meta?.optString("parties")?.trim()?.toIntOrNull()
            if (dur != null && parties != null && parties > 0) {
                val formatted = String.format(java.util.Locale.US, "%d:%02d", dur / 60, dur % 60)
                context.getString(R.string.chat_call_ended_summary, formatted, parties)
            } else {
                context.getString(R.string.chat_call_ended)
            }
        }
        else -> null
    }
}
