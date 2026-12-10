package com.mhrgl.aipbx.ui

import androidx.lifecycle.lifecycleScope
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.model.AgentStatusResponse
import kotlinx.coroutines.launch

/** Call-center agent queue/pause panel helpers extracted from DialerActivity. */
internal fun DialerActivity.syncAgentStatus() {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl
    lifecycleScope.launch {
        apiClient.getAgentStatus(baseUrl, token).onSuccess { res ->
            renderAgentPanel(res)
        }
    }
}

internal fun DialerActivity.renderAgentPanel(res: AgentStatusResponse) {
    val visibleQueues = res.queues.filter { it.assigned || it.inQueue }
    val isAuthorized = res.canOperate || visibleQueues.isNotEmpty()
    binding.btnAgentHeader.visibility = if (isAuthorized) android.view.View.VISIBLE else android.view.View.GONE
    binding.cardAgentPanel.visibility = android.view.View.VISIBLE

    if (!isAuthorized) {
        binding.tvAgentStatus.text = getString(R.string.agent_status_offline)
        binding.llAgentActions.visibility = android.view.View.GONE
        binding.tvAgentEmpty.visibility = android.view.View.VISIBLE
        binding.llAgentQueues.removeAllViews()
        return
    }

    binding.llAgentActions.visibility = android.view.View.VISIBLE
    binding.tvAgentEmpty.visibility = if (visibleQueues.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

    binding.tvAgentStatus.text = when {
        res.isPaused -> getString(R.string.agent_status_paused, res.pauseReason ?: "Break")
        res.isLoggedIn -> getString(R.string.agent_status_ready)
        else -> getString(R.string.agent_status_offline)
    }

    binding.btnAgentQueueToggle.isEnabled = res.canOperate
    binding.btnAgentPauseToggle.isEnabled = res.canOperate && (res.isLoggedIn || res.isPaused)

    binding.btnAgentQueueToggle.text = getString(
        if (res.isLoggedIn) R.string.agent_logout else R.string.agent_login
    )
    binding.btnAgentQueueToggle.setOnClickListener {
        performAgentAction(if (res.isLoggedIn) "logout" else "login")
    }

    binding.btnAgentPauseToggle.text = getString(
        if (res.isPaused) R.string.agent_resume else R.string.agent_pause
    )
    binding.btnAgentPauseToggle.setOnClickListener {
        if (res.isPaused) {
            performAgentAction("unpause")
        } else {
            showAgentPauseReasonDialog(res)
        }
    }

    binding.llAgentQueues.removeAllViews()
    for (q in visibleQueues) {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val waitSuffix = if (q.waitingCount > 0) " · ${q.waitingCount}" else ""
        val label = android.widget.TextView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            text = if (q.isStatic) "${q.title} (${getString(R.string.agent_static_badge)})$waitSuffix" else "${q.title}$waitSuffix"
            textSize = 14f
        }
        val sw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            isChecked = q.inQueue
            isEnabled = res.canOperate && !q.isStatic
            setOnCheckedChangeListener { _, checked ->
                performAgentAction("toggle_queue", queueName = q.queueName, login = checked)
            }
        }
        row.addView(label)
        row.addView(sw)
        binding.llAgentQueues.addView(row)
    }
}

internal fun DialerActivity.showAgentPauseReasonDialog(res: AgentStatusResponse) {
    val reasons = if (res.reasons.isNotEmpty()) res.reasons else listOf("Break")
    val labels = reasons.map { r ->
        val icon = res.reasonIcons[r] ?: ""
        if (icon.isNotEmpty()) "$icon $r" else r
    }.toTypedArray()

    androidx.appcompat.app.AlertDialog.Builder(this)
        .setTitle(R.string.agent_pick_reason)
        .setItems(labels) { _, idx ->
            performAgentAction("pause", reason = reasons[idx])
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

internal fun DialerActivity.performAgentAction(
    action: String,
    reason: String? = null,
    queueName: String? = null,
    login: Boolean? = null
) {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl
    binding.btnAgentQueueToggle.isEnabled = false
    binding.btnAgentPauseToggle.isEnabled = false

    lifecycleScope.launch {
        apiClient.postAgentAction(baseUrl, token, action, reason, queueName, login)
            .onSuccess { res ->
                renderAgentPanel(res)
                res.message?.takeIf { it.isNotBlank() }?.let {
                    android.widget.Toast.makeText(this@performAgentAction, it, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .onFailure { err ->
                android.widget.Toast.makeText(
                    this@performAgentAction,
                    err.message ?: getString(R.string.api_settings_failed, "500"),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                syncAgentStatus()
            }
    }
}
