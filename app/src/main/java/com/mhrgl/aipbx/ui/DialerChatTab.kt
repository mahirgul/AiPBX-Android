package com.mhrgl.aipbx.ui

import android.content.res.ColorStateList
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.databinding.DialogNewChatBinding
import com.mhrgl.aipbx.databinding.DialogNewGroupBinding
import com.mhrgl.aipbx.model.ChatConversation
import com.mhrgl.aipbx.model.ChatMessage
import com.mhrgl.aipbx.util.SearchUtils
import kotlinx.coroutines.launch

/** Chat conversation list, filters, and new chat/group dialogs extracted from DialerActivity. */
internal fun DialerActivity.confirmDeleteChatMessage(msg: ChatMessage) {
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.chat_delete_message))
        .setMessage(getString(R.string.chat_delete_message_confirm))
        .setPositiveButton(getString(R.string.ui_delete)) { _, _ ->
            val url = prefs.serverUrl
            val token = prefs.token ?: return@setPositiveButton
            lifecycleScope.launch {
                apiClient.deleteChatMessage(url, token, msg.id)
                    .onSuccess { chatMessageAdapter.markDeleted(msg.id) }
                    .onFailure {
                        Toast.makeText(this@confirmDeleteChatMessage, it.message, Toast.LENGTH_LONG).show()
                    }
            }
        }
        .setNegativeButton(getString(R.string.btn_dismiss), null)
        .show()
}

internal fun DialerActivity.setupChatTab() {
    chatAdapter = ChatConversationAdapter(
        onConversationClick = { conv ->
            val isGroup = conv.type == "group"
            val targetExt = if (isGroup) "" else (conv.targetExt ?: "")
            val displayName = if (isGroup) (conv.title ?: getString(R.string.group_chat)) else (conv.targetName ?: conv.targetExt ?: "")
            openChatRoom(conv.id, targetExt, displayName, isGroup)
        },
        onExternalThreadClick = { thread ->
            ExternalThreadActivity.start(this, thread)
        }
    )
    binding.rvChatConversations.layoutManager = LinearLayoutManager(this)
    binding.rvChatConversations.adapter = chatAdapter

    // Embedded Chat Room setup
    val myExt = prefs.extension ?: ""
    val baseUrl = prefs.serverUrl ?: ""
    // Named: a trailing lambda would bind to the long-press handler, leaving the
    // token empty (images answered 401) and long press without effect.
    chatMessageAdapter = ChatMessageAdapter(
        myExt, baseUrl, false,
        tokenProvider = { prefs.token },
        onOwnMessageLongPress = { msg -> confirmDeleteChatMessage(msg) },
        onJoinCallClick = { callId, _ -> startOrJoinGroupChatCall(callId = callId) }
    )
    val msgLm = LinearLayoutManager(this).apply {
        stackFromEnd = true
    }
    binding.rvChatMessages.layoutManager = msgLm
    binding.rvChatMessages.adapter = chatMessageAdapter

    binding.rvChatMessages.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
        if (bottom < oldBottom && isChatMessageAdapterReady() && chatMessageAdapter.itemCount > 0) {
            binding.rvChatMessages.post {
                binding.rvChatMessages.scrollToPosition(chatMessageAdapter.itemCount - 1)
            }
        }
    }

    binding.etChatMessage.setOnFocusChangeListener { _, hasFocus ->
        if (hasFocus && isChatMessageAdapterReady() && chatMessageAdapter.itemCount > 0) {
            binding.rvChatMessages.postDelayed({
                binding.rvChatMessages.scrollToPosition(chatMessageAdapter.itemCount - 1)
            }, 150)
        }
    }

    binding.etChatMessage.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) {
            sendChatTypingState(!s.isNullOrEmpty())
        }
    })

    binding.btnChatRoomBack.setOnClickListener {
        closeChatRoom()
    }

    binding.btnChatSend.setOnClickListener {
        sendChatMessage()
    }

    binding.btnChatAttach.setOnClickListener {
        pickChatDocumentLauncher.launch("*/*")
    }

    binding.btnChatCamera.setOnClickListener { anchor ->
        showChatPhotoSourceMenu(anchor)
    }

    binding.btnChatCancelUpload.setOnClickListener {
        chatPendingUpload = null
        binding.llChatUploadPreview.visibility = View.GONE
    }

    binding.btnChatRoomCall.setOnClickListener {
        if (currentChatIsGroup) {
            startOrJoinGroupChatCall(conversationId = currentChatConvId, video = false)
        } else if (currentChatTargetExt.isNotEmpty()) {
            switchTab(DialerActivity.Tab.DIALER)
            initiateCall(currentChatTargetExt, currentChatTargetName)
        }
    }

    binding.btnChatRoomVideoCall.setOnClickListener {
        if (currentChatIsGroup) {
            startOrJoinGroupChatCall(conversationId = currentChatConvId, video = true)
        }
    }

    binding.btnChatBannerJoin.setOnClickListener {
        val active = activeGroupCall ?: return@setOnClickListener
        startOrJoinGroupChatCall(callId = active.callId)
    }

    binding.btnChatRoomGroupInfo.setOnClickListener {
        showChatRoomGroupInfoDialog()
    }

    binding.llChatRoomHeaderInfo.setOnClickListener {
        if (currentChatIsGroup) {
            showChatRoomGroupInfoDialog()
        }
    }

    binding.btnChatCreate.setOnClickListener { anchor ->
        if (chatFilterMode == DialerActivity.ChatFilter.EXTERNAL) {
            showNewExternalConversationDialog()
            return@setOnClickListener
        }
        val canCreateExternal = externalChannels.any {
            it.capabilities.contains("new_conversation") && it.accounts.isNotEmpty()
        }
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, getString(R.string.menu_direct_chat))
        popup.menu.add(0, 2, 1, getString(R.string.menu_new_group))
        if (canCreateExternal) {
            popup.menu.add(0, 3, 2, getString(R.string.ext_new_conversation))
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { showNewChatDialog(); true }
                2 -> { showNewGroupDialog(); true }
                3 -> { showNewExternalConversationDialog(); true }
                else -> false
            }
        }
        popup.show()
    }

    binding.btnChatEmptyNewChat.setOnClickListener {
        showNewChatDialog()
    }

    binding.btnChatEmptyNewGroup.setOnClickListener {
        showNewGroupDialog()
    }

    binding.btnChatFilterAll.setOnClickListener {
        setChatFilter(DialerActivity.ChatFilter.ALL)
    }

    binding.btnChatFilterDirect.setOnClickListener {
        setChatFilter(DialerActivity.ChatFilter.DIRECT)
    }

    binding.btnChatFilterGroups.setOnClickListener {
        setChatFilter(DialerActivity.ChatFilter.GROUP)
    }

    binding.llChatFilterExternal.setOnClickListener {
        if (externalChannels.isNotEmpty()) {
            setChatFilter(DialerActivity.ChatFilter.EXTERNAL)
        }
    }

    binding.etChatSearch.doAfterTextChanged { text ->
        val q = text?.toString() ?: ""
        if (chatFilterMode == DialerActivity.ChatFilter.EXTERNAL) {
            filterExternalThreads(q)
        } else {
            filterConversations(q)
        }
    }

    setupExternalChatTab()
}

internal fun DialerActivity.setChatFilter(filter: DialerActivity.ChatFilter) {
    val effective = if (filter == DialerActivity.ChatFilter.EXTERNAL && externalChannels.isEmpty()) {
        DialerActivity.ChatFilter.ALL
    } else {
        filter
    }
    chatFilterMode = effective
    val colorActiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
    val colorInactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.card_bg))
    val colorActiveText = ContextCompat.getColor(this, android.R.color.white)
    val colorInactiveText = ContextCompat.getColor(this, R.color.text_secondary)

    binding.btnChatFilterAll.backgroundTintList = if (effective == DialerActivity.ChatFilter.ALL) colorActiveBg else colorInactiveBg
    binding.btnChatFilterAll.setTextColor(if (effective == DialerActivity.ChatFilter.ALL) colorActiveText else colorInactiveText)

    binding.btnChatFilterDirect.backgroundTintList = if (effective == DialerActivity.ChatFilter.DIRECT) colorActiveBg else colorInactiveBg
    binding.btnChatFilterDirect.setTextColor(if (effective == DialerActivity.ChatFilter.DIRECT) colorActiveText else colorInactiveText)

    binding.btnChatFilterGroups.backgroundTintList = if (effective == DialerActivity.ChatFilter.GROUP) colorActiveBg else colorInactiveBg
    binding.btnChatFilterGroups.setTextColor(if (effective == DialerActivity.ChatFilter.GROUP) colorActiveText else colorInactiveText)

    binding.llChatFilterExternal.backgroundTintList = if (effective == DialerActivity.ChatFilter.EXTERNAL) colorActiveBg else colorInactiveBg
    binding.btnChatFilterExternal.setTextColor(if (effective == DialerActivity.ChatFilter.EXTERNAL) colorActiveText else colorInactiveText)

    updateExternalFilterChrome()

    val q = binding.etChatSearch.text?.toString() ?: ""
    if (effective == DialerActivity.ChatFilter.EXTERNAL) {
        loadExternalThreads(silent = allExternalThreads.isNotEmpty())
        filterExternalThreads(q)
    } else {
        filterConversations(q)
    }
}

internal fun DialerActivity.loadConversations() {
    val sUrl = prefs.serverUrl
    if (sUrl.isEmpty()) return
    val token = prefs.token ?: return

    if (externalChannels.isNotEmpty()) {
        loadExternalThreads(silent = !isExternalChatScope)
    }
    if (isExternalChatScope) return

    binding.pbChat.visibility = View.VISIBLE

    lifecycleScope.launch {
        val convRes = apiClient.getChatConversations(sUrl, token)
        binding.pbChat.visibility = View.GONE

        convRes.onSuccess { list ->
            allConversations.clear()
            allConversations.addAll(list)
            filterConversations(binding.etChatSearch.text?.toString() ?: "")
            updateChatUnreadBadge()
        }

        val contactsRes = apiClient.getContacts(sUrl, token)
        contactsRes.onSuccess { response ->
            chatCorporateContacts.clear()
            chatCorporateContacts.addAll(response.contacts ?: emptyList())
            filterConversations(binding.etChatSearch.text?.toString() ?: "")
        }
    }
}

internal fun DialerActivity.filterConversations(query: String) {
    if (chatFilterMode == DialerActivity.ChatFilter.EXTERNAL) {
        filterExternalThreads(query)
        return
    }
    val q = query.trim()
    val myExt = prefs.extension ?: ""
    val displayEntries = mutableListOf<ChatListEntry>()

    val baseList = when (chatFilterMode) {
        DialerActivity.ChatFilter.ALL -> allConversations
        DialerActivity.ChatFilter.DIRECT -> allConversations.filter { it.type != "group" }
        DialerActivity.ChatFilter.GROUP -> allConversations.filter { it.type == "group" }
        DialerActivity.ChatFilter.EXTERNAL -> emptyList()
    }

    if (q.isEmpty()) {
        displayEntries.addAll(baseList.map { ChatListEntry.Internal(it) })
        if (chatFilterMode == DialerActivity.ChatFilter.ALL && externalChannels.isNotEmpty()) {
            allExternalThreads
                .filter { it.status != "closed" }
                .forEach { displayEntries.add(ChatListEntry.External(it)) }
            displayEntries.sortByDescending { it.sortKey }
        }
    } else {
        val matchedConversations = baseList.filter {
            (it.type == "group" && SearchUtils.matches(it.title, q)) ||
            SearchUtils.matches(it.targetName, q) ||
            SearchUtils.matches(it.targetExt, q) ||
            SearchUtils.matches(it.lastMessageText, q)
        }
        displayEntries.addAll(matchedConversations.map { ChatListEntry.Internal(it) })

        if (chatFilterMode == DialerActivity.ChatFilter.ALL && externalChannels.isNotEmpty()) {
            allExternalThreads
                .filter { t ->
                    t.status != "closed" && (
                        SearchUtils.matches(t.peerName, q) ||
                        SearchUtils.matches(t.peerId, q) ||
                        SearchUtils.matches(t.lastPreview, q) ||
                        SearchUtils.matches(t.channelLabel, q) ||
                        SearchUtils.matches(t.accountLabel, q)
                    )
                }
                .forEach { displayEntries.add(ChatListEntry.External(it)) }
            displayEntries.sortByDescending { it.sortKey }
        }

        if (chatFilterMode != DialerActivity.ChatFilter.GROUP) {
            val matchedContacts = chatCorporateContacts.filter { contact ->
                contact.extension != myExt && (
                    SearchUtils.matches(contact.name, q) ||
                    SearchUtils.matches(contact.extension, q) ||
                    SearchUtils.matches(contact.role, q)
                )
            }

            for (contact in matchedContacts) {
                val alreadyInList = matchedConversations.any { it.targetExt == contact.extension }
                if (!alreadyInList) {
                    val isOnline = contact.status.equals("online", true) ||
                            contact.sipStatus.equals("online", true) ||
                            contact.webrtcStatus.equals("online", true)
                    displayEntries.add(
                        ChatListEntry.Internal(
                            ChatConversation(
                                id = 0,
                                type = "direct",
                                directKey = null,
                                title = null,
                                createdBy = "",
                                lastMessageText = getString(R.string.chat_start_with_contact, contact.extension),
                                lastMessageAt = null,
                                unreadCount = 0,
                                targetExt = contact.extension,
                                targetName = contact.name,
                                targetOnline = isOnline
                            )
                        )
                    )
                }
            }
        }
    }

    chatAdapter.submitEntries(displayEntries)
    if (displayEntries.isEmpty()) {
        binding.llChatEmptyState.visibility = View.VISIBLE
        binding.rvChatConversations.visibility = View.GONE

        if (chatFilterMode == DialerActivity.ChatFilter.GROUP) {
            binding.tvChatEmptyTitle.text = getString(R.string.chat_no_groups)
            binding.tvChatEmptySubtitle.text = getString(R.string.chat_no_groups_desc)
            binding.btnChatEmptyNewChat.visibility = View.GONE
            binding.btnChatEmptyNewGroup.visibility = View.VISIBLE
        } else {
            binding.tvChatEmptyTitle.text = getString(R.string.ui_no_chats_yet)
            binding.tvChatEmptySubtitle.text = getString(R.string.ui_no_chats_desc)
            binding.btnChatEmptyNewChat.visibility = View.VISIBLE
            binding.btnChatEmptyNewGroup.visibility = View.VISIBLE
        }
    } else {
        binding.llChatEmptyState.visibility = View.GONE
        binding.rvChatConversations.visibility = View.VISIBLE
    }
}

internal fun DialerActivity.showNewGroupDialog() {
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl
        if (sUrl.isEmpty()) return@launch
        val token = prefs.token ?: return@launch

        val contacts = if (chatCorporateContacts.isNotEmpty()) {
            chatCorporateContacts
        } else {
            val res = apiClient.getContacts(sUrl, token)
            val fetched = res.getOrNull()?.contacts ?: emptyList()
            chatCorporateContacts.clear()
            chatCorporateContacts.addAll(fetched)
            fetched
        }

        val myExt = prefs.extension ?: ""
        val otherContacts = contacts.filter { it.extension != myExt }

        if (otherContacts.isEmpty()) {
            AlertDialog.Builder(this@showNewGroupDialog)
                .setTitle(getString(R.string.menu_new_group))
                .setMessage(getString(R.string.group_no_more_extensions))
                .setPositiveButton(getString(R.string.btn_ok), null)
                .show()
            return@launch
        }

        val dialogBinding = DialogNewGroupBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(this@showNewGroupDialog)
            .setView(dialogBinding.root)
            .create()

        val selectionAdapter = ContactSelectionAdapter { selected ->
            dialogBinding.tvSelectedCount.text = getString(R.string.select_members_count, selected.size.toString())
        }

        dialogBinding.rvGroupMembers.layoutManager = LinearLayoutManager(this@showNewGroupDialog)
        dialogBinding.rvGroupMembers.adapter = selectionAdapter
        selectionAdapter.submitList(otherContacts)

        dialogBinding.etSearchMember.doAfterTextChanged { s ->
            selectionAdapter.filter(s?.toString() ?: "")
        }

        dialogBinding.btnCancelNewGroup.setOnClickListener {
            dialog.dismiss()
        }

        dialogBinding.btnSubmitNewGroup.setOnClickListener {
            val title = dialogBinding.etGroupTitle.text?.toString()?.trim() ?: ""
            val desc = dialogBinding.etGroupDesc.text?.toString()?.trim()
            val selectedMembers = selectionAdapter.getSelectedExtensions().toList()

            if (title.isEmpty()) {
                Toast.makeText(this@showNewGroupDialog, getString(R.string.err_group_name_required), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (selectedMembers.isEmpty()) {
                Toast.makeText(this@showNewGroupDialog, getString(R.string.err_select_one_member), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            dialogBinding.btnSubmitNewGroup.isEnabled = false
            dialogBinding.btnSubmitNewGroup.text = getString(R.string.msg_creating)

            lifecycleScope.launch {
                val createRes = apiClient.createGroupChat(
                    baseUrl = sUrl,
                    token = token,
                    title = title,
                    description = if (desc.isNullOrEmpty()) null else desc,
                    avatarUrl = null,
                    members = selectedMembers
                )
                createRes.onSuccess { newConv ->
                    dialog.dismiss()
                    loadConversations()
                    openChatRoom(
                        convId = newConv.id,
                        targetExt = "",
                        targetName = newConv.title,
                        isGroup = true
                    )
                }.onFailure { err ->
                    dialogBinding.btnSubmitNewGroup.isEnabled = true
                    dialogBinding.btnSubmitNewGroup.text = getString(R.string.ui_create_group)
                    Toast.makeText(this@showNewGroupDialog, getString(R.string.err_generic, err.message), Toast.LENGTH_LONG).show()
                }
            }
        }

        dialog.show()
    }
}

internal fun DialerActivity.showNewChatDialog() {
    lifecycleScope.launch {
        val sUrl = prefs.serverUrl
        if (sUrl.isEmpty()) return@launch
        val token = prefs.token ?: return@launch

        val contacts = if (chatCorporateContacts.isNotEmpty()) {
            chatCorporateContacts
        } else {
            val res = apiClient.getContacts(sUrl, token)
            val fetched = res.getOrNull()?.contacts ?: emptyList()
            chatCorporateContacts.clear()
            chatCorporateContacts.addAll(fetched)
            fetched
        }

        val myExt = prefs.extension ?: ""
        val otherContacts = contacts.filter { it.extension != myExt }

        if (otherContacts.isEmpty()) {
            AlertDialog.Builder(this@showNewChatDialog)
                .setTitle(getString(R.string.internal_directory_title))
                .setMessage(getString(R.string.no_extensions_to_chat))
                .setPositiveButton(getString(R.string.btn_ok), null)
                .show()
            return@launch
        }

        val dialogBinding = DialogNewChatBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(this@showNewChatDialog)
            .setView(dialogBinding.root)
            .create()

        val pickerAdapter = ChatContactPickerAdapter { selected ->
            dialog.dismiss()
            openChatRoom(0, selected.extension, selected.name, false)
        }

        dialogBinding.rvNewChatContacts.layoutManager = LinearLayoutManager(this@showNewChatDialog)
        dialogBinding.rvNewChatContacts.adapter = pickerAdapter
        pickerAdapter.submitList(otherContacts)

        dialogBinding.etSearchContact.doAfterTextChanged { s ->
            val q = s?.toString() ?: ""
            pickerAdapter.filter(q)
            if (pickerAdapter.itemCount == 0) {
                dialogBinding.tvEmptyNewChat.visibility = View.VISIBLE
                dialogBinding.rvNewChatContacts.visibility = View.GONE
            } else {
                dialogBinding.tvEmptyNewChat.visibility = View.GONE
                dialogBinding.rvNewChatContacts.visibility = View.VISIBLE
            }
        }

        dialogBinding.btnCancelNewChat.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }
}
