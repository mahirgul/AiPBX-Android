package com.mhrgl.aipbx.ui

import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.mhrgl.aipbx.R
import kotlinx.coroutines.launch

/** Call history tab setup, filtering, swipe-to-hide, and loading extracted from DialerActivity. */
internal fun DialerActivity.setupHistoryTab() {
    historyAdapter = CallHistoryAdapter(
        onCallClick = { targetNumber, partyName -> initiateCall(targetNumber, partyName) },
        onVideoCallClick = { targetNumber, partyName -> initiateCall(targetNumber, partyName, withVideo = true) },
        onChatClick = { targetExt, partyName ->
            switchTab(DialerActivity.Tab.CHAT)
            openChatRoom(0, targetExt, partyName ?: targetExt, false)
        }
    )
    binding.rvCallHistory.layoutManager = LinearLayoutManager(this)
    binding.rvCallHistory.adapter = historyAdapter

    binding.btnRefreshHistory.setOnClickListener {
        loadCallHistory(currentFilter)
    }

    // #10: swipe a call away / clear the list. Only the user's own list
    // changes; the server keeps the call records. Older servers send no
    // call_key: then rows cannot be swiped and the button stays hidden.
    ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false

        override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
            if (historyAdapter.itemAt(vh.adapterPosition)?.callKey.isNullOrEmpty()) 0
            else super.getSwipeDirs(rv, vh)

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
            val pos = vh.adapterPosition
            val item = historyAdapter.removeAt(pos) ?: return
            val key = item.callKey ?: return
            if (historyAdapter.itemCount == 0) binding.tvEmptyHistory.visibility = View.VISIBLE
            Snackbar.make(binding.rvCallHistory, getString(R.string.history_removed), Snackbar.LENGTH_LONG)
                .setAction(getString(R.string.history_undo)) {
                    historyAdapter.insertAt(pos, item)
                    binding.tvEmptyHistory.visibility = View.GONE
                }
                .addCallback(object : Snackbar.Callback() {
                    override fun onDismissed(bar: Snackbar?, event: Int) {
                        if (event == DISMISS_EVENT_ACTION) return
                        hideCallsOnServer(listOf(key))
                    }
                })
                .show()
        }
    }).attachToRecyclerView(binding.rvCallHistory)

    binding.btnClearHistory.setOnClickListener {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.history_clear))
            .setMessage(getString(R.string.history_clear_msg))
            .setPositiveButton(getString(R.string.history_clear_btn)) { _, _ -> hideCallsOnServer(null) }
            .setNegativeButton(getString(R.string.ui_cancel), null)
            .show()
    }

    binding.btnFilterAll.setOnClickListener { setHistoryFilter("all") }
    binding.btnFilterMissed.setOnClickListener { setHistoryFilter("missed") }
    binding.btnFilterIn.setOnClickListener { setHistoryFilter("in") }
    binding.btnFilterOut.setOnClickListener { setHistoryFilter("out") }
}

internal fun DialerActivity.setHistoryFilter(filter: String) {
    currentFilter = filter

    val colorWhite = ContextCompat.getColor(this, R.color.card_bg)
    val colorSecondaryText = ContextCompat.getColor(this, R.color.text_secondary)

    listOf(binding.btnFilterAll, binding.btnFilterMissed, binding.btnFilterIn, binding.btnFilterOut).forEach { btn ->
        btn.backgroundTintList = ContextCompat.getColorStateList(this, R.color.dialpad_btn_bg)
        btn.setTextColor(colorSecondaryText)
    }

    val activeBtn = when (filter) {
        "missed" -> binding.btnFilterMissed
        "in" -> binding.btnFilterIn
        "out" -> binding.btnFilterOut
        else -> binding.btnFilterAll
    }
    activeBtn.backgroundTintList = ContextCompat.getColorStateList(this, R.color.primary)
    activeBtn.setTextColor(colorWhite)

    loadCallHistory(filter)
}

/** [callKeys] = null clears the whole history. */
internal fun DialerActivity.hideCallsOnServer(callKeys: List<String>?) {
    val token = prefs.token ?: return
    lifecycleScope.launch {
        apiClient.hideCalls(prefs.serverUrl, token, callKeys)
            .onSuccess {
                if (callKeys == null) {
                    Toast.makeText(this@hideCallsOnServer, getString(R.string.history_cleared), Toast.LENGTH_SHORT).show()
                }
                loadCallHistory(currentFilter)
            }
            .onFailure { err ->
                Toast.makeText(this@hideCallsOnServer, getString(R.string.history_remove_failed, err.message ?: ""), Toast.LENGTH_SHORT).show()
                loadCallHistory(currentFilter)
            }
    }
}

/** Which history rows get the chat button: colleagues from the company directory, loaded once if needed. */
internal fun DialerActivity.updateHistoryChatExtensions() {
    val own = prefs.extension ?: ""
    fun apply() {
        historyAdapter.chatExtensions = corporateContactsList.map { it.extension }.filter { it.isNotEmpty() && it != own }.toSet()
    }
    if (corporateContactsList.isNotEmpty()) {
        apply()
        return
    }
    val token = prefs.token ?: return
    lifecycleScope.launch {
        apiClient.getContacts(prefs.serverUrl, token).onSuccess { response ->
            if (corporateContactsList.isEmpty()) corporateContactsList = response.contacts ?: emptyList()
            apply()
        }
    }
}

internal fun DialerActivity.loadCallHistory(filter: String) {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl

    binding.pbHistory.visibility = View.VISIBLE
    binding.tvEmptyHistory.visibility = View.GONE

    lifecycleScope.launch {
        val result = apiClient.getCallHistory(baseUrl, token, filter = filter)
        binding.pbHistory.visibility = View.GONE

        result.onSuccess { response ->
            val list = response.calls ?: emptyList()
            historyAdapter.submitList(list)
            updateHistoryChatExtensions()
            // Hiding needs server 1.5.3+ (call_key); the filter view may be empty, so keep it once known.
            if (list.any { !it.callKey.isNullOrEmpty() }) {
                binding.btnClearHistory.visibility = View.VISIBLE
            }

            if (list.isEmpty()) {
                binding.tvEmptyHistory.visibility = View.VISIBLE
            } else {
                binding.tvEmptyHistory.visibility = View.GONE
            }

            response.stats?.let { s ->
                val mins = s.totalBillsec / 60
                binding.tvHistoryStats.text = getString(R.string.history_stats, s.totalCalls.toString(), s.missedCalls.toString(), mins.toString())
            }
        }.onFailure { err ->
            // Signed out meanwhile (session rejected): the sign-in screen explains it.
            if (!prefs.isLoggedIn) return@onFailure
            Toast.makeText(this@loadCallHistory, getString(R.string.err_history_load, err.message), Toast.LENGTH_SHORT).show()
            binding.tvEmptyHistory.visibility = View.VISIBLE
        }
    }
}
