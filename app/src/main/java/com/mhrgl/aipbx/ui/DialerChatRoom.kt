package com.mhrgl.aipbx.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ChatUploadPrep
import com.mhrgl.aipbx.data.ChatWebSocketManager
import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ChatCallEndedException
import com.mhrgl.aipbx.model.ChatCallMeta
import com.mhrgl.aipbx.model.ChatMessage
import com.mhrgl.aipbx.model.parseChatCallMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Embedded chat room, group call banner, typing state, and file upload helpers extracted from DialerActivity. */
internal fun DialerActivity.showChatPhotoSourceMenu(anchor: View) {
    val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
    popup.menu.add(0, 1, 0, getString(R.string.menu_take_photo))
    popup.menu.add(0, 2, 1, getString(R.string.menu_pick_gallery))
    popup.setOnMenuItemClickListener { item ->
        when (item.itemId) {
            1 -> {
                val granted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) takeChatPhotoLauncher.launch(ChatUploadPrep.cameraUri(this))
                else chatCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                true
            }
            2 -> { pickChatPhotoLauncher.launch("image/*"); true }
            else -> false
        }
    }
    popup.show()
}

internal fun DialerActivity.openChatRoom(convId: Int, targetExt: String = "", targetName: String? = null, isGroup: Boolean = false) {
    if (chatTypingSent && chatTypingConvId > 0 && chatTypingConvId != convId) {
        sendChatTypingState(false)
    }
    val knownConv = if (convId > 0) allConversations.firstOrNull { it.id == convId } else null
    val resolvedIsGroup = isGroup || knownConv?.type == "group"
    val resolvedExt = if (resolvedIsGroup) "" else targetExt.ifEmpty { knownConv?.targetExt.orEmpty() }
    val resolvedName = if (resolvedIsGroup) {
        knownConv?.title?.takeIf { it.isNotBlank() } ?: targetName ?: ""
    } else {
        targetName?.takeIf { it.isNotBlank() } ?: knownConv?.targetName?.takeIf { it.isNotBlank() } ?: resolvedExt
    }

    currentChatConvId = convId
    currentChatTargetExt = resolvedExt
    currentChatTargetName = resolvedName
    currentChatIsGroup = resolvedIsGroup
    currentChatGroupDetails = if (resolvedIsGroup) knownConv else null
    ChatKeys.activeConversationId = convId

    if (convId > 0) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        nm?.cancel(10000 + (convId % 1000))
    }

    binding.layoutChatList.visibility = View.GONE
    binding.layoutChatRoom.visibility = View.VISIBLE
    binding.bottomNav.visibility = View.GONE

    chatMessageAdapter.setIsGroup(resolvedIsGroup)
    chatMessageAdapter.setGroupCallState(null, emptySet())
    chatMessageAdapter.submitList(emptyList())
    activeGroupCall = null
    probedGroupCallId = 0L
    endedGroupCallIds.clear()
    updateChatActiveCallBanner()
    binding.etChatMessage.setText("")
    chatPendingUpload = null
    binding.llChatUploadPreview.visibility = View.GONE
    binding.tvChatTyping.visibility = View.GONE

    updateChatRoomHeader()
    ensureChatConversationAndLoadMessages()
}

internal fun DialerActivity.closeChatRoom() {
    sendChatTypingState(false)
    binding.layoutChatRoom.visibility = View.GONE
    binding.layoutChatList.visibility = View.VISIBLE
    binding.bottomNav.visibility = View.VISIBLE
    currentChatConvId = 0
    currentChatTargetExt = ""
    currentChatTargetName = ""
    currentChatIsGroup = false
    currentChatGroupDetails = null
    activeGroupCall = null
    endedGroupCallIds.clear()
    updateChatActiveCallBanner()
    ChatKeys.activeConversationId = 0

    loadConversations()
    updateChatUnreadBadge()
}

internal fun DialerActivity.updateChatRoomHeader() {
    if (currentChatIsGroup) {
        if (prefs.chatCallsEnabled) {
            binding.btnChatRoomCall.visibility = View.VISIBLE
            binding.btnChatRoomCall.contentDescription = getString(R.string.chat_call_audio)
            binding.btnChatRoomVideoCall.visibility = if (prefs.videoLimits != null) View.VISIBLE else View.GONE
        } else {
            binding.btnChatRoomCall.visibility = View.GONE
            binding.btnChatRoomVideoCall.visibility = View.GONE
        }
        binding.btnChatRoomGroupInfo.visibility = View.VISIBLE
        binding.vChatRoomOnlineDot.visibility = View.GONE
        binding.tvChatRoomAvatar.text = "👥"
        binding.tvChatRoomAvatar.backgroundTintList = ColorStateList.valueOf(0xFF4F46E5.toInt())
        binding.tvChatRoomTargetName.text = if (currentChatTargetName.isNotEmpty()) currentChatTargetName else getString(R.string.group_chat)
        val grp = currentChatGroupDetails
        binding.tvChatRoomTargetStatus.text = if (grp != null) {
            getString(R.string.group_members_online_grp, grp.memberCount.toString(), grp.onlineCount.toString())
        } else {
            getString(R.string.group_chat)
        }
    } else {
        binding.btnChatRoomCall.visibility = View.VISIBLE
        binding.btnChatRoomCall.contentDescription = getString(R.string.ui_call)
        binding.btnChatRoomVideoCall.visibility = View.GONE
        binding.btnChatRoomGroupInfo.visibility = View.GONE
        binding.vChatRoomOnlineDot.visibility = View.VISIBLE
        binding.tvChatRoomAvatar.text = currentChatTargetName.take(1).uppercase()
        binding.tvChatRoomAvatar.backgroundTintList = null
        binding.tvChatRoomTargetName.text = if (currentChatTargetName.isNotEmpty()) {
            "$currentChatTargetName (#$currentChatTargetExt)"
        } else {
            getString(R.string.chat_extension_title, currentChatTargetExt)
        }
        // The current state the socket knows instead of a fixed "Offline" — the presence
        // event does not come again while the other side is already connected.
        applyChatRoomPresence(ChatWebSocketManager.instance.isOnline(currentChatTargetExt))
    }
}

internal fun DialerActivity.applyChatRoomPresence(isOnline: Boolean) {
    binding.tvChatRoomTargetStatus.text = if (isOnline) getString(R.string.status_online) else getString(R.string.ui_offline)
    binding.tvChatRoomTargetStatus.setTextColor(if (isOnline) 0xFF10B981.toInt() else 0xFF64748B.toInt())
    binding.vChatRoomOnlineDot.backgroundTintList = ColorStateList.valueOf(
        if (isOnline) 0xFF10B981.toInt() else 0xFF9CA3AF.toInt()
    )
}

internal fun DialerActivity.ensureChatConversationAndLoadMessages() {
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        if (!currentChatIsGroup && currentChatConvId <= 0 && currentChatTargetExt.isNotEmpty()) {
            val requestedExt = currentChatTargetExt
            val createRes = apiClient.createDirectChat(sUrl, token, requestedExt)
            createRes.onSuccess { conv ->
                // The room was closed (or another one opened) while the request ran:
                // marking this conversation "on screen" would silence its notifications.
                if (!isChatRoomOpen() || currentChatTargetExt != requestedExt) return@onSuccess
                currentChatConvId = conv.id
                ChatKeys.activeConversationId = conv.id
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(10000 + (conv.id % 1000))
                loadChatRoomMessages()
            }.onFailure {
                Toast.makeText(this@ensureChatConversationAndLoadMessages, getString(R.string.err_chat_create, it.message), Toast.LENGTH_SHORT).show()
            }
        } else if (currentChatConvId > 0) {
            loadChatRoomMessages()
            loadChatRoomGroupDetails()
        }
    }
}

internal fun DialerActivity.loadChatRoomMessages() {
    if (currentChatConvId <= 0) return
    val convId = currentChatConvId
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        val res = apiClient.getChatMessages(sUrl, token, convId, 50)
        res.onSuccess { list ->
            if (currentChatConvId == convId && isChatRoomOpen()) {
                refreshGroupCallStateFromMessages(list)
                chatMessageAdapter.submitList(list)
                binding.rvChatMessages.scrollToPosition((list.size - 1).coerceAtLeast(0))
                ChatWebSocketManager.instance.sendMarkRead(convId, list.lastOrNull()?.id ?: 0L)
            }
        }
    }
}

internal fun DialerActivity.refreshGroupCallStateFromMessages(list: List<ChatMessage>) {
    if (!currentChatIsGroup) {
        activeGroupCall = null
        endedGroupCallIds.clear()
        chatMessageAdapter.setGroupCallState(null, emptySet())
        updateChatActiveCallBanner()
        return
    }
    var openCall: ChatCallMeta? = null
    val ended = mutableSetOf<Long>()
    for (m in list) {
        when (m.systemEvent) {
            "call_started" -> {
                val meta = parseChatCallMeta(m.systemMeta) ?: continue
                openCall = meta
                ended.remove(meta.callId)
            }
            "call_ended" -> {
                val meta = parseChatCallMeta(m.systemMeta) ?: continue
                ended.add(meta.callId)
                if (openCall?.callId == meta.callId) {
                    openCall = null
                }
            }
        }
    }
    // Keep seeded notification call if messages didn't explicitly end it
    val seeded = activeGroupCall
    if (openCall == null && seeded != null && !ended.contains(seeded.callId)) {
        openCall = seeded
    }
    activeGroupCall = openCall
    endedGroupCallIds.clear()
    endedGroupCallIds.addAll(ended)
    chatMessageAdapter.setGroupCallState(openCall?.callId, endedGroupCallIds)
    updateChatActiveCallBanner()
    openCall?.let { probeGroupCall(it.callId) }
}

/** The banner and the cards drop a call that is over. */
internal fun DialerActivity.markGroupCallEnded(callId: Long) {
    endedGroupCallIds.add(callId)
    if (activeGroupCall?.callId == callId) {
        activeGroupCall = null
    }
    if (isChatMessageAdapterReady()) {
        chatMessageAdapter.setGroupCallState(activeGroupCall?.callId, endedGroupCallIds)
    }
    updateChatActiveCallBanner()
}

/**
 * A call that looks open in the history is checked with the server once: when
 * Asterisk restarted during a call no "ended" message was ever written, and the
 * banner would offer Join for a call nobody can enter. The request only asks.
 */
internal fun DialerActivity.probeGroupCall(callId: Long) {
    if (callId <= 0L || probedGroupCallId == callId) return
    val sUrl = prefs.serverUrl ?: return
    val token = prefs.token ?: return
    probedGroupCallId = callId
    lifecycleScope.launch {
        apiClient.startOrJoinChatCall(baseUrl = sUrl, token = token, callId = callId).onFailure { err ->
            if (err is ChatCallEndedException) markGroupCallEnded(callId)
        }
    }
}

internal fun DialerActivity.updateChatActiveCallBanner() {
    val active = activeGroupCall
    val show = isChatRoomOpen() && currentChatIsGroup && prefs.chatCallsEnabled &&
        active != null && !endedGroupCallIds.contains(active.callId)
    if (show && active != null) {
        binding.bannerChatActiveCall.visibility = View.VISIBLE
        binding.ivChatBannerIcon.setImageResource(
            if (active.video) R.drawable.ic_videocam else R.drawable.ic_phone
        )
        binding.tvChatBannerText.text = getString(
            if (active.video) R.string.chat_call_banner_video else R.string.chat_call_banner_audio
        )
    } else {
        binding.bannerChatActiveCall.visibility = View.GONE
    }
}

internal fun DialerActivity.startOrJoinGroupChatCall(
    conversationId: Int? = null,
    video: Boolean = false,
    callId: Long? = null
) {
    if (isStartingOrJoiningChatCall) return
    // Already in a call (this one or another): show it, never dial a second one.
    val status = pbxService?.engine?.currentCallStatus
    if (status != null && status != CallStatus.IDLE && status != CallStatus.ENDED) {
        startActivity(Intent(this, CallActivity::class.java))
        return
    }
    val sUrl = prefs.serverUrl ?: return
    val token = prefs.token ?: return
    if (callId == null && (conversationId == null || conversationId <= 0)) return

    isStartingOrJoiningChatCall = true
    lifecycleScope.launch {
        try {
            val res = apiClient.startOrJoinChatCall(
                baseUrl = sUrl,
                token = token,
                conversationId = conversationId,
                video = video,
                callId = callId
            )
            res.onSuccess { payload ->
                val call = payload.call
                if (payload.success && call != null) {
                    if (isChatRoomOpen() && currentChatIsGroup && currentChatConvId == call.conversationId) {
                        val meta = ChatCallMeta(
                            callId = call.id,
                            video = call.video,
                            actor = call.startedBy
                        )
                        endedGroupCallIds.remove(call.id)
                        activeGroupCall = meta
                        if (isChatMessageAdapterReady()) {
                            chatMessageAdapter.setGroupCallState(call.id, endedGroupCallIds)
                        }
                        updateChatActiveCallBanner()
                        val title = currentChatTitleForCall()
                        initiateChatCall(call.dial, title, call.video)
                    }
                } else {
                    val errMsg = payload.error ?: ""
                    Toast.makeText(
                        this@startOrJoinGroupChatCall,
                        getString(R.string.chat_call_failed, errMsg),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                val msg = err.message ?: ""
                if (callId != null && err is ChatCallEndedException) {
                    markGroupCallEnded(callId)
                }
                Toast.makeText(
                    this@startOrJoinGroupChatCall,
                    getString(R.string.chat_call_failed, msg),
                    Toast.LENGTH_SHORT
                ).show()
            }
        } finally {
            isStartingOrJoiningChatCall = false
        }
    }
}

internal fun DialerActivity.currentChatTitleForCall(): String {
    val groupTitle = currentChatGroupDetails?.title?.takeIf { it.isNotBlank() }
    return groupTitle ?: currentChatTargetName.ifBlank { getString(R.string.group_chat) }
}

internal fun DialerActivity.loadChatRoomGroupDetails() {
    if (currentChatConvId <= 0) return
    val convId = currentChatConvId
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        val res = apiClient.getGroupDetails(sUrl, token, convId)
        res.onSuccess { conv ->
            if (conv.type == "group" && currentChatConvId == convId && isChatRoomOpen()) {
                currentChatGroupDetails = conv
                currentChatIsGroup = true
                currentChatTargetExt = ""
                if (!conv.title.isNullOrBlank()) {
                    currentChatTargetName = conv.title
                }
                runOnUiThread {
                    chatMessageAdapter.setIsGroup(true)
                    updateChatRoomHeader()
                }
            }
        }
    }
}

internal fun DialerActivity.sendChatMessage() {
    sendChatTypingState(false)
    val text = binding.etChatMessage.text.toString().trim()
    val upload = chatPendingUpload
    if (text.isEmpty() && upload == null) return
    if (currentChatConvId <= 0) return

    val msgType = upload?.msgType ?: "text"
    val attachUrl = upload?.attachmentUrl
    val fileName = upload?.fileName
    val fileSize = upload?.fileSize ?: 0L
    val mimeType = upload?.mimeType

    ChatWebSocketManager.instance.sendMessage(
        convId = currentChatConvId,
        msgType = msgType,
        message = text,
        attachmentUrl = attachUrl,
        fileName = fileName,
        fileSize = fileSize,
        mimeType = mimeType
    )

    binding.etChatMessage.setText("")
    chatPendingUpload = null
    binding.llChatUploadPreview.visibility = View.GONE
}

internal fun DialerActivity.sendChatTypingState(typing: Boolean) {
    val targetConvId = if (currentChatConvId > 0) currentChatConvId else chatTypingConvId
    if (targetConvId <= 0) return
    chatTypingHandler.removeCallbacks(stopChatTyping)
    if (typing) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!chatTypingSent || chatTypingConvId != targetConvId || now - chatTypingSentAt > 3000) {
            ChatWebSocketManager.instance.sendTyping(targetConvId, true)
            chatTypingSent = true
            chatTypingConvId = targetConvId
            chatTypingSentAt = now
        }
        chatTypingHandler.postDelayed(stopChatTyping, 4000)
    } else if (chatTypingSent) {
        ChatWebSocketManager.instance.sendTyping(targetConvId, false)
        chatTypingSent = false
        chatTypingConvId = 0
    }
}

/** Picture preview in the upload bar (null: the clip icon for other files). */
internal fun DialerActivity.showChatUploadThumb(bitmap: android.graphics.Bitmap?) {
    binding.ivChatUploadThumb.setImageBitmap(bitmap)
    binding.ivChatUploadThumb.visibility = if (bitmap != null) View.VISIBLE else View.GONE
    binding.ivChatUploadIcon.visibility = if (bitmap != null) View.GONE else View.VISIBLE
}

internal fun DialerActivity.handleChatPickedUri(uri: Uri, type: String) {
    lifecycleScope.launch {
        binding.llChatUploadPreview.visibility = View.VISIBLE
        binding.tvChatUploadFilename.text = getString(R.string.msg_uploading_file)
        showChatUploadThumb(withContext(Dispatchers.IO) { ChatUploadPrep.thumbnail(this@handleChatPickedUri, uri) })

        val sUrl = prefs.serverUrl ?: return@launch
        val token = prefs.token ?: return@launch

        val prepared = withContext(Dispatchers.IO) {
            ChatUploadPrep.prepare(this@handleChatPickedUri, uri, type)
        }

        if (prepared == null) {
            Toast.makeText(this@handleChatPickedUri, getString(R.string.err_file_read), Toast.LENGTH_SHORT).show()
            binding.llChatUploadPreview.visibility = View.GONE
            return@launch
        }

        val uploadRes = apiClient.uploadChatFile(sUrl, token, prepared.file, prepared.mimeType)
        prepared.cleanup()
        uploadRes.onSuccess { res ->
            chatPendingUpload = res
            binding.tvChatUploadFilename.text = res.fileName ?: prepared.file.name
        }.onFailure {
            Toast.makeText(this@handleChatPickedUri, getString(R.string.err_upload, it.message), Toast.LENGTH_LONG).show()
            binding.llChatUploadPreview.visibility = View.GONE
        }
    }
}
