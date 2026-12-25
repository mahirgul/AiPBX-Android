package com.mhrgl.aipbx.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.ChatUploadPrep
import com.mhrgl.aipbx.databinding.ActivityExternalThreadBinding
import com.mhrgl.aipbx.databinding.ItemExternalMessageBinding
import com.mhrgl.aipbx.model.ExternalChannelInfo
import com.mhrgl.aipbx.model.ExternalEvent
import com.mhrgl.aipbx.model.ExternalMessage
import com.mhrgl.aipbx.model.ExternalTemplate
import com.mhrgl.aipbx.model.ExternalThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Unified External Inbox thread screen (WhatsApp, Telegram, Messenger, SMS, or
 * any future plugin declaring `hooks.mobile_inbox: true`).
 */
class ExternalThreadActivity : BaseActivity() {

    companion object {
        private const val EXTRA_CHANNEL = "extra_channel"
        private const val EXTRA_THREAD_ID = "extra_thread_id"
        private const val EXTRA_PEER_NAME = "extra_peer_name"
        private const val EXTRA_CHANNEL_LABEL = "extra_channel_label"
        private const val EXTRA_CHANNEL_ICON = "extra_channel_icon"
        private const val EXTRA_CHANNEL_COLOR = "extra_channel_color"

        fun start(context: Context, thread: ExternalThread) {
            val intent = Intent(context, ExternalThreadActivity::class.java).apply {
                putExtra(EXTRA_CHANNEL, thread.channel)
                putExtra(EXTRA_THREAD_ID, thread.threadId)
                putExtra(EXTRA_PEER_NAME, thread.peerName.ifBlank { thread.peerId })
                putExtra(EXTRA_CHANNEL_LABEL, thread.channelLabel)
                putExtra(EXTRA_CHANNEL_ICON, thread.channelIcon)
                putExtra(EXTRA_CHANNEL_COLOR, thread.channelColor)
            }
            context.startActivity(intent)
        }
    }

    private sealed class TimelineItem(val createdAt: String, val sortKey: String) {
        class Msg(val msg: ExternalMessage) : TimelineItem(msg.createdAt, "1:${msg.id.padStart(12, '0')}")
        class Evt(val evt: ExternalEvent) : TimelineItem(evt.createdAt, "0:${evt.id.padStart(12, '0')}")
    }

    private lateinit var binding: ActivityExternalThreadBinding
    private lateinit var prefs: AppPreferences
    private val apiClient by lazy { ApiClient { prefs } }

    private var channelSlug: String = ""
    private var threadId: String = ""
    private var channelInfo: ExternalChannelInfo? = null
    private var currentThread: ExternalThread? = null
    private var pendingUpload: ChatUploadPrep.Prepared? = null
    private var sendNonce: String = ExternalChannelUi.newRequestNonce()
    private var pollJob: Job? = null
    private val items = mutableListOf<TimelineItem>()
    private val adapter = TimelineAdapter()

    private val pickAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                val mime = contentResolver.getType(uri) ?: ""
                val uploadType = if (mime.startsWith("image/")) "image" else "file"
                ChatUploadPrep.prepare(this@ExternalThreadActivity, uri, uploadType)
            }
            if (prepared == null) {
                Toast.makeText(this@ExternalThreadActivity, getString(R.string.err_generic, "File could not be read"), Toast.LENGTH_SHORT).show()
                return@launch
            }
            pendingUpload?.cleanup()
            pendingUpload = prepared
            binding.tvExtUploadName.text = prepared.file.name
            binding.llExtUploadPreview.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPreferences.getInstance(this)
        binding = ActivityExternalThreadBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets(binding.root, consumeIme = true)

        channelSlug = intent.getStringExtra(EXTRA_CHANNEL) ?: ""
        threadId = intent.getStringExtra(EXTRA_THREAD_ID) ?: ""
        if (channelSlug.isBlank() || threadId.isBlank()) {
            finish()
            return
        }

        val initialName = intent.getStringExtra(EXTRA_PEER_NAME) ?: ""
        val initialLabel = intent.getStringExtra(EXTRA_CHANNEL_LABEL) ?: channelSlug
        val initialIcon = intent.getStringExtra(EXTRA_CHANNEL_ICON) ?: "chat"
        val initialColor = intent.getStringExtra(EXTRA_CHANNEL_COLOR) ?: "#2563EB"

        binding.tvExtHeaderTitle.text = initialName
        binding.tvExtHeaderSubtitle.text = initialLabel
        applyHeaderIcon(initialIcon, initialColor)

        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvExtTimeline.layoutManager = lm
        binding.rvExtTimeline.adapter = adapter

        binding.btnExtBack.setOnClickListener { finish() }
        binding.btnExtRefresh.setOnClickListener { loadThread(showSpinner = true) }
        binding.btnExtActions.setOnClickListener { showActionsMenu(it) }
        binding.btnExtAttach.setOnClickListener { pickAttachmentLauncher.launch("*/*") }
        binding.btnExtCancelUpload.setOnClickListener {
            pendingUpload?.cleanup()
            pendingUpload = null
            binding.llExtUploadPreview.visibility = View.GONE
        }
        binding.btnExtTemplate.setOnClickListener { openTemplatePicker() }
        binding.btnExtSend.setOnClickListener { sendMessage() }

        loadThread(showSpinner = true)
    }

    override fun onResume() {
        super.onResume()
        startPolling()
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
        pollJob = null
    }

    override fun onDestroy() {
        super.onDestroy()
        pendingUpload?.cleanup()
        pendingUpload = null
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive) {
                delay(4000)
                loadThread(showSpinner = false)
            }
        }
    }

    private fun applyHeaderIcon(icon: String, hexColor: String) {
        binding.flExtHeaderIcon.backgroundTintList =
            ColorStateList.valueOf(ExternalChannelUi.colorInt(hexColor, icon))
        binding.ivExtHeaderIcon.setImageResource(ExternalChannelUi.iconRes(icon))
    }

    private fun hasCap(cap: String): Boolean = channelInfo?.capabilities?.contains(cap) == true

    private fun loadThread(showSpinner: Boolean) {
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return
        if (sUrl.isEmpty()) return
        if (showSpinner && items.isEmpty()) binding.pbExtLoading.visibility = View.VISIBLE

        lifecycleScope.launch {
            val res = apiClient.getExternalThread(sUrl, token, channelSlug, threadId)
            binding.pbExtLoading.visibility = View.GONE
            res.onSuccess { data ->
                if (data.channel != null) channelInfo = data.channel
                if (data.thread != null) currentThread = data.thread
                updateThreadChrome()

                val merged = mutableListOf<TimelineItem>()
                data.messages.forEach { merged.add(TimelineItem.Msg(it)) }
                data.events.forEach { merged.add(TimelineItem.Evt(it)) }
                merged.sortWith(compareBy<TimelineItem> { it.createdAt }.thenBy { it.sortKey })

                val wasAtBottom = items.isEmpty() || !binding.rvExtTimeline.canScrollVertically(1)
                val sizeChanged = merged.size != items.size
                items.clear()
                items.addAll(merged)
                adapter.notifyDataSetChanged()
                if ((wasAtBottom || showSpinner) && items.isNotEmpty() && (sizeChanged || showSpinner)) {
                    binding.rvExtTimeline.scrollToPosition(items.size - 1)
                }
            }.onFailure { err ->
                if (showSpinner) {
                    Toast.makeText(this@ExternalThreadActivity, err.message ?: "Error", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateThreadChrome() {
        val t = currentThread ?: return
        val ch = channelInfo
        binding.tvExtHeaderTitle.text = t.peerName.ifBlank { t.peerId }
        val sub = buildString {
            append(ch?.label ?: t.channelLabel)
            if (t.accountLabel.isNotBlank()) append(" · ").append(t.accountLabel)
        }
        binding.tvExtHeaderSubtitle.text = sub
        applyHeaderIcon(ch?.icon ?: t.channelIcon, ch?.color ?: t.channelColor)

        val myUid = prefs.userId
        val supportsQueue = hasCap("claim") || hasCap("transfer") || hasCap("release") || hasCap("close")
        val isMine = !supportsQueue || (t.status == "assigned" && (myUid <= 0 || t.assignedUserId == myUid))
        val isUnassigned = supportsQueue && t.status == "unassigned"
        val isClosed = supportsQueue && t.status == "closed"
        val windowClosed = !t.windowOpen

        // Actions menu button
        val canShowMenu = (isUnassigned && hasCap("claim")) ||
            (isMine && (hasCap("transfer") || hasCap("release") || hasCap("close")))
        binding.btnExtActions.visibility = if (canShowMenu) View.VISIBLE else View.GONE

        // Banner state
        when {
            isUnassigned && hasCap("claim") -> {
                binding.llExtBanner.visibility = View.VISIBLE
                binding.tvExtBanner.text = getString(R.string.ext_claim_prompt)
                binding.btnExtBannerAction.visibility = View.VISIBLE
                binding.btnExtBannerAction.text = getString(R.string.ext_action_claim)
                binding.btnExtBannerAction.setOnClickListener { performAction("claim") }
            }
            isClosed -> {
                binding.llExtBanner.visibility = View.VISIBLE
                binding.tvExtBanner.text = getString(R.string.ext_status_closed)
                binding.btnExtBannerAction.visibility = if (hasCap("templates")) View.VISIBLE else View.GONE
                binding.btnExtBannerAction.text = getString(R.string.ext_send_template)
                binding.btnExtBannerAction.setOnClickListener { openTemplatePicker() }
            }
            supportsQueue && !isMine -> {
                binding.llExtBanner.visibility = View.VISIBLE
                binding.tvExtBanner.text = getString(R.string.ext_assigned_other)
                binding.btnExtBannerAction.visibility = View.GONE
            }
            windowClosed && hasCap("templates") -> {
                binding.llExtBanner.visibility = View.VISIBLE
                binding.tvExtBanner.text = getString(R.string.ext_window_closed)
                binding.btnExtBannerAction.visibility = View.VISIBLE
                binding.btnExtBannerAction.text = getString(R.string.ext_send_template)
                binding.btnExtBannerAction.setOnClickListener { openTemplatePicker() }
            }
            else -> {
                binding.llExtBanner.visibility = View.GONE
            }
        }

        // Composer visibility/enablement
        val canType = isMine && !isClosed && !windowClosed
        binding.llExtComposer.visibility = if (isMine && !isClosed) View.VISIBLE else View.GONE
        binding.etExtMessage.isEnabled = canType
        binding.btnExtSend.isEnabled = canType
        binding.btnExtAttach.visibility = if (hasCap("attachments") && canType) View.VISIBLE else View.GONE
        binding.btnExtTemplate.visibility = if (hasCap("templates") && isMine) View.VISIBLE else View.GONE
    }

    private fun showActionsMenu(anchor: View) {
        val t = currentThread ?: return
        val popup = PopupMenu(this, anchor)
        if (t.status == "unassigned" && hasCap("claim")) {
            popup.menu.add(0, 1, 0, getString(R.string.ext_action_claim))
        }
        if (t.status == "assigned") {
            if (hasCap("transfer")) popup.menu.add(0, 2, 1, getString(R.string.ext_action_transfer))
            if (hasCap("release")) popup.menu.add(0, 3, 2, getString(R.string.ext_action_release))
            if (hasCap("close")) popup.menu.add(0, 4, 3, getString(R.string.ext_action_close))
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { performAction("claim"); true }
                2 -> { showTransferDialog(); true }
                3 -> { performAction("release"); true }
                4 -> { performAction("close"); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun showTransferDialog() {
        val agents = currentThread?.agents?.filter { it.id != prefs.userId } ?: emptyList()
        if (agents.isEmpty()) {
            Toast.makeText(this, getString(R.string.ext_no_other_agents), Toast.LENGTH_SHORT).show()
            return
        }
        val names = agents.map { it.name }.toTypedArray()
        var selectedIdx = 0
        val noteInput = EditText(this).apply {
            hint = getString(R.string.ext_transfer_note_hint)
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ext_transfer_to))
            .setSingleChoiceItems(names, 0) { _, which -> selectedIdx = which }
            .setView(noteInput)
            .setPositiveButton(getString(R.string.ext_action_transfer)) { _, _ ->
                val target = agents.getOrNull(selectedIdx) ?: return@setPositiveButton
                performAction("transfer", target.id, noteInput.text?.toString()?.trim() ?: "")
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun performAction(action: String, targetUserId: Int = 0, note: String = "") {
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return
        lifecycleScope.launch {
            val res = apiClient.externalThreadAction(sUrl, token, channelSlug, threadId, action, targetUserId, note)
            res.onSuccess {
                loadThread(showSpinner = false)
            }.onFailure { err ->
                Toast.makeText(this@ExternalThreadActivity, err.message ?: "Action failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun sendMessage() {
        val text = binding.etExtMessage.text?.toString()?.trim() ?: ""
        val upload = pendingUpload
        if (text.isEmpty() && upload == null) return
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return

        binding.btnExtSend.isEnabled = false
        lifecycleScope.launch {
            val res = apiClient.sendExternalMessage(
                baseUrl = sUrl,
                token = token,
                channel = channelSlug,
                threadId = threadId,
                requestId = sendNonce,
                text = text,
                attachmentFile = upload?.file,
                attachmentMime = upload?.mimeType
            )
            binding.btnExtSend.isEnabled = true
            res.onSuccess {
                sendNonce = ExternalChannelUi.newRequestNonce()
                binding.etExtMessage.setText("")
                pendingUpload?.cleanup()
                pendingUpload = null
                binding.llExtUploadPreview.visibility = View.GONE
                loadThread(showSpinner = false)
            }.onFailure { err ->
                Toast.makeText(this@ExternalThreadActivity, err.message ?: "Send failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openTemplatePicker() {
        val accountId = currentThread?.accountId ?: return
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return
        lifecycleScope.launch {
            val res = apiClient.getExternalTemplates(sUrl, token, channelSlug, accountId)
            res.onSuccess { data ->
                val templates = data.templates
                if (templates.isEmpty()) {
                    Toast.makeText(this@ExternalThreadActivity, getString(R.string.ext_no_templates), Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }
                val labels = templates.map { "${it.name} (${it.language})" }.toTypedArray()
                AlertDialog.Builder(this@ExternalThreadActivity)
                    .setTitle(getString(R.string.ext_select_template))
                    .setItems(labels) { _, which ->
                        val tpl = templates[which]
                        confirmAndSendTemplate(tpl)
                    }
                    .setNegativeButton(getString(R.string.btn_cancel), null)
                    .show()
            }.onFailure { err ->
                Toast.makeText(this@ExternalThreadActivity, err.message ?: "Templates failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmAndSendTemplate(tpl: ExternalTemplate) {
        val count = ExternalChannelUi.countTemplatePlaceholders(tpl.body)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val preview = android.widget.TextView(this).apply {
            text = tpl.body
            textSize = 13f
            setPadding(0, 0, 0, 16)
        }
        container.addView(preview)
        val inputs = (1..count).map { idx ->
            EditText(this).apply {
                hint = getString(R.string.ext_template_var_hint, idx)
            }.also { container.addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle("${tpl.name} (${tpl.language})")
            .setView(container)
            .setPositiveButton(getString(R.string.ui_send)) { _, _ ->
                val vars = inputs.map { it.text?.toString()?.trim() ?: "" }
                val sUrl = prefs.serverUrl
                val token = prefs.token ?: return@setPositiveButton
                lifecycleScope.launch {
                    val res = apiClient.sendExternalMessage(
                        baseUrl = sUrl,
                        token = token,
                        channel = channelSlug,
                        threadId = threadId,
                        requestId = ExternalChannelUi.newRequestNonce(),
                        text = "",
                        accountId = currentThread?.accountId,
                        template = tpl.name,
                        language = tpl.language,
                        variables = vars
                    )
                    res.onSuccess { loadThread(showSpinner = false) }
                        .onFailure { Toast.makeText(this@ExternalThreadActivity, it.message, Toast.LENGTH_LONG).show() }
                }
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun openAttachment(msg: ExternalMessage) {
        val mediaId = msg.mediaId.ifBlank { msg.id }
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return
        lifecycleScope.launch {
            val res = apiClient.downloadExternalAttachment(sUrl, token, channelSlug, mediaId)
            res.onSuccess { att ->
                if (att.mime.startsWith("image/")) {
                    val bmp = withContext(Dispatchers.Default) {
                        BitmapFactory.decodeByteArray(att.bytes, 0, att.bytes.size)
                    }
                    if (bmp != null) {
                        ImageViewerDialog.showBitmap(this@ExternalThreadActivity, bmp)
                        return@onSuccess
                    }
                }
                val file = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "ext_media").apply { mkdirs() }
                    val safeName = att.filename.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "attachment" }
                    File(dir, safeName).apply { writeBytes(att.bytes) }
                }
                val uri = FileProvider.getUriForFile(
                    this@ExternalThreadActivity,
                    "${packageName}.fileprovider",
                    file
                )
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, att.mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { startActivity(viewIntent) }.onFailure {
                    Toast.makeText(this@ExternalThreadActivity, att.filename, Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                Toast.makeText(this@ExternalThreadActivity, err.message ?: "Download failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class TimelineAdapter : RecyclerView.Adapter<TimelineAdapter.VH>() {

        inner class VH(val binding: ItemExternalMessageBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemExternalMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = holder.binding
            when (val entry = items[position]) {
                is TimelineItem.Evt -> {
                    b.tvExtEvent.visibility = View.VISIBLE
                    b.llExtMsgRow.visibility = View.GONE
                    val e = entry.evt
                    val base = when (e.eventType) {
                        "claimed" -> getString(R.string.ext_event_claimed, e.actor.ifBlank { "Agent" })
                        "transferred" -> getString(R.string.ext_event_transferred, e.actor.ifBlank { "Agent" }, e.target.ifBlank { "Agent" })
                        "released" -> getString(R.string.ext_event_released, e.actor.ifBlank { "Agent" })
                        "closed" -> getString(R.string.ext_event_closed, e.actor.ifBlank { "Agent" })
                        else -> getString(R.string.ext_event_reopened)
                    }
                    b.tvExtEvent.text = if (e.note.isNotBlank()) "$base — ${e.note}" else base
                }
                is TimelineItem.Msg -> {
                    b.tvExtEvent.visibility = View.GONE
                    b.llExtMsgRow.visibility = View.VISIBLE
                    val m = entry.msg
                    val isOut = m.direction == "out"
                    b.llExtMsgRow.gravity = if (isOut) Gravity.END else Gravity.START
                    b.llExtMsgBubble.setBackgroundResource(
                        if (isOut) R.drawable.bg_chat_bubble_me else R.drawable.bg_chat_bubble_other
                    )
                    val primaryText = if (isOut) 0xFFFFFFFF.toInt() else ContextCompat.getColor(this@ExternalThreadActivity, R.color.text_primary)
                    val subText = if (isOut) 0xFFE2E8F0.toInt() else ContextCompat.getColor(this@ExternalThreadActivity, R.color.text_secondary)

                    if (m.sender.isNotBlank()) {
                        b.tvExtMsgSender.visibility = View.VISIBLE
                        b.tvExtMsgSender.text = m.sender
                        b.tvExtMsgSender.setTextColor(subText)
                    } else {
                        b.tvExtMsgSender.visibility = View.GONE
                    }

                    if (m.hasMedia) {
                        b.tvExtMsgAttachment.visibility = View.VISIBLE
                        val label = m.filename.ifBlank { getString(R.string.ext_attachment_label) }
                        b.tvExtMsgAttachment.text = "📎 $label"
                        b.tvExtMsgAttachment.setTextColor(primaryText)
                        b.tvExtMsgAttachment.setOnClickListener { openAttachment(m) }
                    } else {
                        b.tvExtMsgAttachment.visibility = View.GONE
                        b.tvExtMsgAttachment.setOnClickListener(null)
                    }

                    if (m.body.isNotBlank()) {
                        b.tvExtMsgBody.visibility = View.VISIBLE
                        b.tvExtMsgBody.text = m.body
                        b.tvExtMsgBody.setTextColor(primaryText)
                    } else {
                        b.tvExtMsgBody.visibility = View.GONE
                    }

                    if (m.errorDetail.isNotBlank()) {
                        b.tvExtMsgError.visibility = View.VISIBLE
                        b.tvExtMsgError.text = m.errorDetail
                    } else {
                        b.tvExtMsgError.visibility = View.GONE
                    }

                    val tick = if (isOut) when (m.status) {
                        "read" -> " ✓✓"
                        "delivered" -> " ✓✓"
                        "sent" -> " ✓"
                        "failed", "unconfirmed" -> " !"
                        else -> " …"
                    } else ""
                    b.tvExtMsgMeta.text = ExternalChannelUi.shortTimestamp(m.createdAt) + tick
                    b.tvExtMsgMeta.setTextColor(subText)
                }
            }
        }
    }
}
