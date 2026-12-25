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
 * External Inbox tab controller embedded inside the Chat tab.
 *
 * Visibility rule:
 *   - When `externalChannels` is empty (no external provider configured/assigned),
 *     `llChatScopeBar` stays GONE and the Chat tab looks 100% identical to internal-only chat.
 *   - When 1+ external providers exist, a compact `Internal | External` segmented switcher
 *     appears at the top of the Chat list; provider filter chips appear only when 2+ providers exist.
 */
internal fun DialerActivity.setupExternalChatTab() {
    externalThreadAdapter = ExternalThreadAdapter { thread ->
        ExternalThreadActivity.start(this, thread)
    }
    binding.rvExternalConversations.layoutManager = LinearLayoutManager(this)
    binding.rvExternalConversations.adapter = externalThreadAdapter

    binding.btnChatScopeInternal.setOnClickListener { setChatScopeExternal(false) }
    binding.btnChatScopeExternal.setOnClickListener { setChatScopeExternal(true) }

    binding.btnExtFilterAll.setOnClickListener { setExternalStatusFilter("all") }
    binding.btnExtFilterMine.setOnClickListener { setExternalStatusFilter("mine") }
    binding.btnExtFilterQueue.setOnClickListener { setExternalStatusFilter("unassigned") }
    binding.btnExtFilterClosed.setOnClickListener { setExternalStatusFilter("closed") }
}

internal fun DialerActivity.applyExternalChannels(channels: List<ExternalChannelInfo>) {
    externalChannels.clear()
    externalChannels.addAll(channels)
    if (externalChannels.isEmpty()) {
        binding.llChatScopeBar.visibility = View.GONE
        if (isExternalChatScope) {
            setChatScopeExternal(false)
        }
        externalTotalUnread = 0
        return
    }
    binding.llChatScopeBar.visibility = View.VISIBLE
    rebuildExternalProviderChips()
    updateExternalScopeChrome()
    loadExternalThreads(silent = !isExternalChatScope)
}

internal fun DialerActivity.setChatScopeExternal(external: Boolean) {
    val targetExternal = external && externalChannels.isNotEmpty()
    isExternalChatScope = targetExternal
    updateExternalScopeChrome()
    if (targetExternal) {
        loadExternalThreads(silent = false)
    } else {
        filterConversations(binding.etChatSearch.text?.toString() ?: "")
    }
}

private fun DialerActivity.updateExternalScopeChrome() {
    val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
    val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.card_bg_secondary))
    val activeText = ContextCompat.getColor(this, android.R.color.white)
    val inactiveText = ContextCompat.getColor(this, R.color.text_secondary)

    binding.btnChatScopeInternal.backgroundTintList = if (!isExternalChatScope) activeBg else inactiveBg
    binding.btnChatScopeInternal.setTextColor(if (!isExternalChatScope) activeText else inactiveText)
    binding.llChatScopeExternalBtn.backgroundTintList = if (isExternalChatScope) activeBg else inactiveBg
    binding.btnChatScopeExternal.setTextColor(if (isExternalChatScope) activeText else inactiveText)

    binding.llChatInternalFilters.visibility = if (isExternalChatScope) View.GONE else View.VISIBLE
    binding.llExternalStatusBar.visibility = if (isExternalChatScope) View.VISIBLE else View.GONE
    binding.hsvExternalProviders.visibility =
        if (isExternalChatScope && externalChannels.size >= 2) View.VISIBLE else View.GONE

    if (isExternalChatScope) {
        binding.rvChatConversations.visibility = View.GONE
        val canCreate = externalChannels.any { it.capabilities.contains("new_conversation") && it.accounts.isNotEmpty() }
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
            if (isExternalChatScope) {
                filterExternalThreads(binding.etChatSearch.text?.toString() ?: "")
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
    val loadedTemplates = mutableListOf<ExternalTemplate>()

    fun refreshAccountsAndTemplates() {
        val ch = creatable.getOrNull(channelSpinner.selectedItemPosition) ?: return
        accountSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ch.accounts.map { it.label.ifBlank { it.address } }
        )
        val needsTemplate = ch.capabilities.contains("templates")
        messageInput.visibility = if (needsTemplate) View.GONE else View.VISIBLE
        templateSpinner.visibility = if (needsTemplate) View.VISIBLE else View.GONE
        loadedTemplates.clear()
        if (needsTemplate) {
            val acc = ch.accounts.firstOrNull() ?: return
            val token = prefs.token ?: return
            lifecycleScope.launch {
                val res = apiClient.getExternalTemplates(prefs.serverUrl, token, ch.slug, acc.id)
                res.onSuccess { data ->
                    loadedTemplates.clear()
                    loadedTemplates.addAll(data.templates)
                    templateSpinner.adapter = ArrayAdapter(
                        this@showNewExternalConversationDialog,
                        android.R.layout.simple_spinner_dropdown_item,
                        if (loadedTemplates.isEmpty()) listOf(getString(R.string.ext_no_templates))
                        else loadedTemplates.map { "${it.name} (${it.language})" }
                    )
                }
            }
        }
    }

    channelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = refreshAccountsAndTemplates()
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
    refreshAccountsAndTemplates()

    AlertDialog.Builder(this)
        .setTitle(getString(R.string.ext_new_conversation))
        .setView(container)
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
                    language = tpl?.language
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
