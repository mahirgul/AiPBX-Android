package com.mhrgl.aipbx.ui

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.model.ExternalChannelInfo
import com.mhrgl.aipbx.model.ExternalTemplate
import com.mhrgl.aipbx.util.SearchUtils
import kotlinx.coroutines.launch

/**
 * External Inbox tab controller integrated directly into the Chat filter row.
 *
 * Visibility rule:
 *   - When `externalChannels` is empty (no external provider configured/assigned),
 *     `llChatFilterExternal` stays GONE and the Chat tab shows `All / Direct / Groups` identically to before.
 *   - When 1+ external providers exist:
 *     - The `External` pill appears beside `Groups` in the existing filter row (with an unread badge when > 0).
 *     - The `All` tab merges internal chats and open external threads sorted by last activity, tagging
 *       external conversations with their colored channel badge (WhatsApp, Telegram, Messenger, SMS).
 *     - Selecting `External` shows the dedicated status (All/Mine/Queue/Closed) and provider filter chips.
 */
internal fun DialerActivity.setupExternalChatTab() {
    externalThreadAdapter = ExternalThreadAdapter { thread ->
        ExternalThreadActivity.start(this, thread)
    }
    binding.rvExternalConversations.layoutManager = LinearLayoutManager(this)
    binding.rvExternalConversations.adapter = externalThreadAdapter

    binding.btnExtFilterAll.setOnClickListener { setExternalStatusFilter("all") }
    binding.btnExtFilterMine.setOnClickListener { setExternalStatusFilter("mine") }
    binding.btnExtFilterQueue.setOnClickListener { setExternalStatusFilter("unassigned") }
    binding.btnExtFilterClosed.setOnClickListener { setExternalStatusFilter("closed") }
}

internal fun DialerActivity.applyExternalChannels(channels: List<ExternalChannelInfo>) {
    externalChannels.clear()
    externalChannels.addAll(channels)
    if (externalChannels.isEmpty()) {
        binding.llChatFilterExternal.visibility = View.GONE
        allExternalThreads.clear()
        externalTotalUnread = 0
        updateExternalBadge()
        if (chatFilterMode == DialerActivity.ChatFilter.EXTERNAL) {
            setChatFilter(DialerActivity.ChatFilter.ALL)
        } else {
            updateExternalFilterChrome()
            filterConversations(binding.etChatSearch.text?.toString() ?: "")
        }
        refreshCombinedChatBadge()
        return
    }
    binding.llChatFilterExternal.visibility = View.VISIBLE
    rebuildExternalProviderChips()
    updateExternalFilterChrome()
    loadExternalThreads(silent = chatFilterMode != DialerActivity.ChatFilter.EXTERNAL)
}

internal fun DialerActivity.updateExternalFilterChrome() {
    val inExternal = chatFilterMode == DialerActivity.ChatFilter.EXTERNAL && externalChannels.isNotEmpty()
    binding.llExternalStatusBar.visibility = if (inExternal) View.VISIBLE else View.GONE
    binding.hsvExternalProviders.visibility =
        if (inExternal && externalChannels.size >= 2) View.VISIBLE else View.GONE

    if (inExternal) {
        binding.rvChatConversations.visibility = View.GONE
        val canCreate = !prefs.isReadOnlyAdmin && externalChannels.any { it.capabilities.contains("new_conversation") && it.accounts.isNotEmpty() }
        binding.btnChatCreate.visibility = if (canCreate) View.VISIBLE else View.GONE
        updateExternalStatusButtons()
    } else {
        binding.rvExternalConversations.visibility = View.GONE
        binding.btnChatCreate.visibility = View.VISIBLE
    }
}

private fun DialerActivity.setExternalStatusFilter(status: String) {
    externalStatusFilter = status
    updateExternalStatusButtons()
    filterExternalThreads(binding.etChatSearch.text?.toString() ?: "")
}

private fun DialerActivity.updateExternalStatusButtons() {
    val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
    val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.card_bg))
    val activeText = ContextCompat.getColor(this, android.R.color.white)
    val inactiveText = ContextCompat.getColor(this, R.color.text_secondary)

    val pairs = listOf(
        "all" to binding.btnExtFilterAll,
        "mine" to binding.btnExtFilterMine,
        "unassigned" to binding.btnExtFilterQueue,
        "closed" to binding.btnExtFilterClosed
    )
    for ((key, view) in pairs) {
        val active = externalStatusFilter == key
        view.backgroundTintList = if (active) activeBg else inactiveBg
        view.setTextColor(if (active) activeText else inactiveText)
    }
}

private fun DialerActivity.rebuildExternalProviderChips() {
    val container = binding.llExternalProviders
    container.removeAllViews()
    if (externalChannels.size < 2) return

    val density = resources.displayMetrics.density
    val padH = (12 * density).toInt()
    val heightPx = (32 * density).toInt()
    val marginEndPx = (6 * density).toInt()

    fun addChip(slug: String, label: String, colorInt: Int) {
        val active = externalProviderFilter == slug
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(padH, 0, padH, 0)
            setBackgroundResource(R.drawable.chip_tab_btn_bg)
            backgroundTintList = ColorStateList.valueOf(
                if (active) colorInt else ContextCompat.getColor(this@rebuildExternalProviderChips, R.color.card_bg_secondary)
            )
            setTextColor(
                if (active) 0xFFFFFFFF.toInt() else ContextCompat.getColor(this@rebuildExternalProviderChips, R.color.text_primary)
            )
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, heightPx).apply {
                marginEnd = marginEndPx
            }
            setOnClickListener {
                externalProviderFilter = slug
                rebuildExternalProviderChips()
                filterExternalThreads(binding.etChatSearch.text?.toString() ?: "")
            }
        }
        container.addView(tv)
    }

    addChip("all", getString(R.string.ui_all), ContextCompat.getColor(this, R.color.primary))
    for (ch in externalChannels) {
        addChip(ch.slug, ch.label, ExternalChannelUi.colorInt(ch.color, ch.icon))
    }
}

internal fun DialerActivity.loadExternalThreads(silent: Boolean = false) {
    val sUrl = prefs.serverUrl
    val token = prefs.token ?: return
    if (sUrl.isEmpty() || externalChannels.isEmpty()) return

    if (!silent && isExternalChatScope) {
        binding.pbChat.visibility = View.VISIBLE
    }
    lifecycleScope.launch {
        val res = apiClient.getExternalInbox(sUrl, token)
        if (!silent && isExternalChatScope) {
            binding.pbChat.visibility = View.GONE
        }
        res.onSuccess { data ->
            allExternalThreads.clear()
            allExternalThreads.addAll(data.threads)
            externalTotalUnread = data.totalUnread
            updateExternalBadge()
            val q = binding.etChatSearch.text?.toString() ?: ""
            if (chatFilterMode == DialerActivity.ChatFilter.EXTERNAL) {
                filterExternalThreads(q)
            } else if (chatFilterMode == DialerActivity.ChatFilter.ALL) {
                filterConversations(q)
            }
            refreshCombinedChatBadge()
        }
    }
}

internal fun DialerActivity.updateExternalBadge() {
    if (externalTotalUnread > 0 && externalChannels.isNotEmpty()) {
        binding.tvChatExternalBadge.visibility = View.VISIBLE
        binding.tvChatExternalBadge.text = if (externalTotalUnread > 99) "99+" else externalTotalUnread.toString()
    } else {
        binding.tvChatExternalBadge.visibility = View.GONE
    }
}

internal fun DialerActivity.filterExternalThreads(query: String) {
    if (!isExternalChatScope) return
    val q = query.trim()
    val myUid = prefs.userId

    val filtered = allExternalThreads.filter { t ->
        val channelOk = externalProviderFilter == "all" || t.channel == externalProviderFilter
        val statusOk = when (externalStatusFilter) {
            "mine" -> t.status == "assigned" && (myUid <= 0 || t.assignedUserId == myUid)
            "unassigned" -> t.status == "unassigned"
            "closed" -> t.status == "closed"
            else -> t.status != "closed"
        }
        val queryOk = q.isEmpty() ||
            SearchUtils.matches(t.peerName, q) ||
            SearchUtils.matches(t.peerId, q) ||
            SearchUtils.matches(t.lastPreview, q) ||
            SearchUtils.matches(t.channelLabel, q) ||
            SearchUtils.matches(t.accountLabel, q)
        channelOk && statusOk && queryOk
    }

    externalThreadAdapter.submitList(filtered)
    if (filtered.isEmpty()) {
        binding.rvExternalConversations.visibility = View.GONE
        binding.llChatEmptyState.visibility = View.VISIBLE
        binding.tvChatEmptyTitle.text = getString(R.string.ext_no_threads_title)
        binding.tvChatEmptySubtitle.text = getString(R.string.ext_no_threads_desc)
        binding.btnChatEmptyNewChat.visibility = View.GONE
        binding.btnChatEmptyNewGroup.visibility = View.GONE
    } else {
        binding.llChatEmptyState.visibility = View.GONE
        binding.rvExternalConversations.visibility = View.VISIBLE
    }
}

internal fun DialerActivity.showNewExternalConversationDialog() {
    if (prefs.isReadOnlyAdmin) return
    val creatable = externalChannels.filter { it.capabilities.contains("new_conversation") && it.accounts.isNotEmpty() }
    if (creatable.isEmpty()) return

    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(48, 24, 48, 12)
    }

    val channelSpinner = Spinner(this).apply {
        adapter = ArrayAdapter(
            this@showNewExternalConversationDialog,
            android.R.layout.simple_spinner_dropdown_item,
            creatable.map { it.label }
        )
    }
    container.addView(TextView(this).apply { text = getString(R.string.ext_channel_label); textSize = 12f })
    container.addView(channelSpinner)

    val accountSpinner = Spinner(this)
    container.addView(TextView(this).apply { text = getString(R.string.ext_account_label); textSize = 12f; setPadding(0, 16, 0, 0) })
    container.addView(accountSpinner)

    val peerInput = EditText(this).apply {
        hint = getString(R.string.ext_peer_hint)
        inputType = android.text.InputType.TYPE_CLASS_PHONE
    }
    container.addView(peerInput)

    val messageInput = EditText(this).apply {
        hint = getString(R.string.ext_message_hint)
    }
    container.addView(messageInput)

    val templateSpinner = Spinner(this).apply { visibility = View.GONE }
    container.addView(templateSpinner)

    val templatePreview = TextView(this).apply {
        textSize = 12f
        setPadding(0, 8, 0, 8)
        visibility = View.GONE
    }
    container.addView(templatePreview)

    val templateVarsContainer = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    container.addView(templateVarsContainer)

    val loadedTemplates = mutableListOf<ExternalTemplate>()
    val templateVarInputs = mutableListOf<EditText>()
    var templateFetchSeq = 0

    fun renderTemplateVariables() {
        templateVarsContainer.removeAllViews()
        templateVarInputs.clear()
        val tpl = loadedTemplates.getOrNull(templateSpinner.selectedItemPosition)
        if (tpl == null) {
            templatePreview.visibility = View.GONE
            templateVarsContainer.visibility = View.GONE
            return
        }
        if (tpl.body.isNotBlank()) {
            templatePreview.text = tpl.body
            templatePreview.visibility = View.VISIBLE
        } else {
            templatePreview.visibility = View.GONE
        }
        val count = ExternalChannelUi.countTemplatePlaceholders(tpl.body)
        if (count > 0) {
            templateVarsContainer.visibility = View.VISIBLE
            for (idx in 1..count) {
                val input = EditText(this@showNewExternalConversationDialog).apply {
                    hint = getString(R.string.ext_template_var_hint, idx)
                }
                templateVarInputs.add(input)
                templateVarsContainer.addView(input)
            }
        } else {
            templateVarsContainer.visibility = View.GONE
        }
    }

    fun loadTemplatesForSelectedAccount() {
        val ch = creatable.getOrNull(channelSpinner.selectedItemPosition) ?: return
        val needsTemplate = ch.capabilities.contains("templates")
        messageInput.visibility = if (needsTemplate) View.GONE else View.VISIBLE
        templateSpinner.visibility = if (needsTemplate) View.VISIBLE else View.GONE
        loadedTemplates.clear()
        renderTemplateVariables()
        if (!needsTemplate) return
        val acc = ch.accounts.getOrNull(accountSpinner.selectedItemPosition) ?: ch.accounts.firstOrNull() ?: return
        val token = prefs.token ?: return
        val seq = ++templateFetchSeq
        lifecycleScope.launch {
            val res = apiClient.getExternalTemplates(prefs.serverUrl, token, ch.slug, acc.id)
            if (seq != templateFetchSeq) return@launch
            res.onSuccess { data ->
                loadedTemplates.clear()
                loadedTemplates.addAll(data.templates)
                templateSpinner.adapter = ArrayAdapter(
                    this@showNewExternalConversationDialog,
                    android.R.layout.simple_spinner_dropdown_item,
                    if (loadedTemplates.isEmpty()) listOf(getString(R.string.ext_no_templates))
                    else loadedTemplates.map { "${it.name} (${it.language})" }
                )
                renderTemplateVariables()
            }
        }
    }

    fun refreshAccountsAndTemplates() {
        val ch = creatable.getOrNull(channelSpinner.selectedItemPosition) ?: return
        accountSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ch.accounts.map { it.label.ifBlank { it.address } }
        )
        loadTemplatesForSelectedAccount()
    }

    channelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = refreshAccountsAndTemplates()
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
    accountSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = loadTemplatesForSelectedAccount()
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
    templateSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = renderTemplateVariables()
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
    refreshAccountsAndTemplates()

    val scrollWrapper = android.widget.ScrollView(this).apply { addView(container) }
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ext_new_conversation))
        .setView(scrollWrapper)
        .setPositiveButton(getString(R.string.ui_send)) { _, _ ->
            val ch = creatable.getOrNull(channelSpinner.selectedItemPosition) ?: return@setPositiveButton
            val acc = ch.accounts.getOrNull(accountSpinner.selectedItemPosition) ?: return@setPositiveButton
            val peer = peerInput.text?.toString()?.trim() ?: ""
            if (peer.isEmpty()) return@setPositiveButton
            val token = prefs.token ?: return@setPositiveButton
            val needsTemplate = ch.capabilities.contains("templates")
            val tpl = if (needsTemplate) loadedTemplates.getOrNull(templateSpinner.selectedItemPosition) else null
            if (needsTemplate && tpl == null) {
                Toast.makeText(this, getString(R.string.ext_no_templates), Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            val vars = if (needsTemplate) templateVarInputs.map { it.text?.toString()?.trim() ?: "" } else emptyList()
            val text = if (needsTemplate) "" else (messageInput.text?.toString()?.trim() ?: "")
            if (!needsTemplate && text.isEmpty()) return@setPositiveButton

            lifecycleScope.launch {
                val res = apiClient.sendExternalMessage(
                    baseUrl = prefs.serverUrl,
                    token = token,
                    channel = ch.slug,
                    threadId = "",
                    requestId = ExternalChannelUi.newRequestNonce(),
                    text = text,
                    accountId = acc.id,
                    peer = peer,
                    template = tpl?.name,
                    language = tpl?.language,
                    variables = vars
                )
                res.onSuccess {
                    loadExternalThreads(silent = false)
                }.onFailure { err ->
                    Toast.makeText(this@showNewExternalConversationDialog, err.message, Toast.LENGTH_LONG).show()
                }
            }
        }
        .setNegativeButton(getString(R.string.btn_cancel), null)
        .show()
}
