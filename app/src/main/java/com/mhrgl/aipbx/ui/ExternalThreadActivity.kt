package com.mhrgl.aipbx.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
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
import kotlin.math.max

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
        private const val MAX_INLINE_IMAGE_DIM = 800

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

        fun startById(context: Context, channel: String, threadId: String, title: String = "") {
            val cleanChannel = channel.trim()
            val cleanThreadId = threadId.trim()
            if (cleanChannel.isEmpty() || cleanThreadId.isEmpty()) return
            val intent = Intent(context, ExternalThreadActivity::class.java).apply {
                putExtra(EXTRA_CHANNEL, cleanChannel)
                putExtra(EXTRA_THREAD_ID, cleanThreadId)
                putExtra(EXTRA_PEER_NAME, title.ifBlank { cleanThreadId })
                putExtra(EXTRA_CHANNEL_LABEL, cleanChannel.replaceFirstChar { it.uppercase() })
                putExtra(EXTRA_CHANNEL_ICON, cleanChannel.lowercase())
                putExtra(EXTRA_CHANNEL_COLOR, "#2563EB")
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

    // Inline image thumbnail cache (12 MiB cap) + in-flight dedup
    private val imageCache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = max(1, value.byteCount / 1024)
    }
    private val inFlightImages = mutableSetOf<String>()
    private val failedImages = mutableSetOf<String>()

    // Inline audio playback state
    private var mediaPlayer: MediaPlayer? = null
    private var playingMediaKey: String? = null
    private var loadingAudioKey: String? = null

    // Live voice note recorder state
    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var isRecording: Boolean = false
    private var recordStartMs: Long = 0L
    private var recordTimerJob: Job? = null

    private val pickAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) stageUriAttachment(uri, forceImage = false)
    }

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) stageUriAttachment(uri, forceImage = false)
    }

    private val takePhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success: Boolean ->
        if (success) {
            stageUriAttachment(ChatUploadPrep.cameraUri(this), forceImage = true)
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            takePhotoLauncher.launch(ChatUploadPrep.cameraUri(this))
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            startVoiceRecording()
        } else {
            Toast.makeText(this, getString(R.string.ext_record_permission), Toast.LENGTH_SHORT).show()
        }
    }

    private fun stageUriAttachment(uri: Uri, forceImage: Boolean) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val mime = contentResolver.getType(uri) ?: ""
                val uploadType = if (forceImage || mime.startsWith("image/")) "image" else "file"
                val prepared = ChatUploadPrep.prepare(this@ExternalThreadActivity, uri, uploadType)
                val thumb = if (prepared != null && uploadType == "image") {
                    ChatUploadPrep.thumbnail(this@ExternalThreadActivity, uri, 160)
                } else null
                Pair(prepared, thumb)
            }
            val prepared = result.first
            if (prepared == null) {
                Toast.makeText(this@ExternalThreadActivity, getString(R.string.err_generic, "File could not be read"), Toast.LENGTH_SHORT).show()
                return@launch
            }
            pendingUpload?.cleanup()
            pendingUpload = prepared
            binding.tvExtUploadName.text = prepared.file.name
            val thumb = result.second
            if (thumb != null) {
                binding.ivExtUploadThumb.setImageBitmap(thumb)
                binding.ivExtUploadThumb.clipToOutline = true
                binding.ivExtUploadThumb.visibility = View.VISIBLE
            } else {
                binding.ivExtUploadThumb.setImageDrawable(null)
                binding.ivExtUploadThumb.visibility = View.GONE
            }
            binding.llExtUploadPreview.visibility = View.VISIBLE
        }
    }

    private fun clearPendingUpload() {
        pendingUpload?.cleanup()
        pendingUpload = null
        binding.ivExtUploadThumb.setImageDrawable(null)
        binding.ivExtUploadThumb.visibility = View.GONE
        binding.llExtUploadPreview.visibility = View.GONE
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
        binding.btnExtAttach.setOnClickListener { showAttachmentMenu(it) }
        binding.btnExtCancelUpload.setOnClickListener { clearPendingUpload() }
        binding.btnExtTemplate.setOnClickListener { openTemplatePicker() }
        binding.btnExtSend.setOnClickListener { sendMessage() }
        binding.btnExtMic.setOnClickListener { requestOrStartVoiceRecording() }
        binding.btnExtRecordCancel.setOnClickListener { cancelVoiceRecording() }
        binding.btnExtRecordSend.setOnClickListener { finishAndSendVoiceRecording() }

        loadThread(showSpinner = true)
    }

    override fun onResume() {
        super.onResume()
        val key = ChatKeys.canonicalExternalKey(channelSlug, threadId)
        ChatKeys.activeExternalThreadKey = key
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        nm?.cancel(com.mhrgl.aipbx.service.ChatNotifications.externalNotificationId(channelSlug, threadId))
        startPolling()
    }

    override fun onPause() {
        super.onPause()
        val key = ChatKeys.canonicalExternalKey(channelSlug, threadId)
        if (ChatKeys.activeExternalThreadKey == key) {
            ChatKeys.activeExternalThreadKey = null
        }
        pollJob?.cancel()
        pollJob = null
    }

    override fun onStop() {
        super.onStop()
        stopAudioPlayback()
        if (isRecording) cancelVoiceRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAudioPlayback()
        if (isRecording) cancelVoiceRecording()
        clearPendingUpload()
        imageCache.evictAll()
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

    private fun showAttachmentMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, getString(R.string.menu_take_photo))
        popup.menu.add(0, 2, 1, getString(R.string.ext_menu_photo_video))
        popup.menu.add(0, 3, 2, getString(R.string.ext_menu_attach_file))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    val granted = ContextCompat.checkSelfPermission(
                        this, Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) takePhotoLauncher.launch(ChatUploadPrep.cameraUri(this))
                    else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    true
                }
                2 -> {
                    pickMediaLauncher.launch(arrayOf("image/*", "video/*"))
                    true
                }
                3 -> {
                    pickAttachmentLauncher.launch("*/*")
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    // --- Live Voice Note Recording (AAC .m4a -> audio/mp4, supported by WhatsApp & Telegram) ---

    private fun requestOrStartVoiceRecording() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startVoiceRecording()
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoiceRecording() {
        if (isRecording) return
        stopAudioPlayback()
        val outDir = File(cacheDir, "voice_rec").apply { mkdirs() }
        val outFile = File(outDir, "voice_${System.currentTimeMillis()}.m4a")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioChannels(1)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()
        } catch (_: Exception) {
            runCatching { recorder.release() }
            runCatching { outFile.delete() }
            Toast.makeText(this, getString(R.string.ext_record_failed), Toast.LENGTH_SHORT).show()
            return
        }

        mediaRecorder = recorder
        recordingFile = outFile
        isRecording = true
        recordStartMs = System.currentTimeMillis()
        binding.llExtComposer.visibility = View.GONE
        binding.llExtRecording.visibility = View.VISIBLE
        binding.tvExtRecordTimer.text = getString(
            R.string.ext_recording_hint,
            ExternalChannelUi.formatRecordingDuration(0)
        )
        recordTimerJob?.cancel()
        recordTimerJob = lifecycleScope.launch {
            while (isActive && isRecording) {
                val secs = ((System.currentTimeMillis() - recordStartMs) / 1000L).toInt()
                binding.tvExtRecordTimer.text = getString(
                    R.string.ext_recording_hint,
                    ExternalChannelUi.formatRecordingDuration(secs)
                )
                delay(500)
            }
        }
    }

    private fun releaseRecorder(keepFile: Boolean): File? {
        recordTimerJob?.cancel()
        recordTimerJob = null
        val rec = mediaRecorder
        mediaRecorder = null
        val file = recordingFile
        recordingFile = null
        isRecording = false
        binding.llExtRecording.visibility = View.GONE
        updateThreadChrome()

        var stoppedOk = false
        if (rec != null) {
            stoppedOk = runCatching { rec.stop(); true }.getOrDefault(false)
            runCatching { rec.release() }
        }
        if (!keepFile || !stoppedOk || file == null || !file.exists() || file.length() < 512L) {
            runCatching { file?.delete() }
            return null
        }
        return file
    }

    private fun cancelVoiceRecording() {
        releaseRecorder(keepFile = false)
    }

    private fun finishAndSendVoiceRecording() {
        val elapsedMs = System.currentTimeMillis() - recordStartMs
        val file = releaseRecorder(keepFile = elapsedMs >= 400L)
        if (file == null) {
            Toast.makeText(this, getString(R.string.ext_record_failed), Toast.LENGTH_SHORT).show()
            return
        }
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: run {
            runCatching { file.delete() }
            return
        }
        binding.btnExtSend.isEnabled = false
        binding.btnExtMic.isEnabled = false
        lifecycleScope.launch {
            // WhatsApp Cloud API does not allow text captions on audio messages; send empty text.
            val res = apiClient.sendExternalMessage(
                baseUrl = sUrl,
                token = token,
                channel = channelSlug,
                threadId = threadId,
                requestId = ExternalChannelUi.newRequestNonce(),
                text = "",
                attachmentFile = file,
                attachmentMime = "audio/mp4"
            )
            withContext(Dispatchers.IO) { runCatching { file.delete() } }
            binding.btnExtSend.isEnabled = true
            binding.btnExtMic.isEnabled = true
            res.onSuccess {
                loadThread(showSpinner = false)
            }.onFailure { err ->
                Toast.makeText(this@ExternalThreadActivity, err.message ?: "Send failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    // --- Inline Audio Playback ---

    private fun stopAudioPlayback() {
        val wasPlaying = playingMediaKey != null || loadingAudioKey != null
        playingMediaKey = null
        loadingAudioKey = null
        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
        if (wasPlaying) adapter.notifyDataSetChanged()
    }

    private fun toggleAudioPlayback(msg: ExternalMessage) {
        val mediaId = msg.mediaId.ifBlank { msg.id }
        val key = "$channelSlug:$mediaId"
        if (playingMediaKey == key) {
            stopAudioPlayback()
            return
        }
        stopAudioPlayback()
        loadingAudioKey = key
        adapter.notifyDataSetChanged()

        val sUrl = prefs.serverUrl
        val token = prefs.token ?: run {
            stopAudioPlayback()
            return
        }

        lifecycleScope.launch {
            val audioFile: File? = withContext(Dispatchers.IO) {
                val dir = File(cacheDir, "ext_media").apply { mkdirs() }
                val ext = msg.filename.substringAfterLast('.', "").lowercase()
                    .replace(Regex("[^a-z0-9]"), "")
                    .ifBlank { "m4a" }
                val safeId = mediaId.replace(Regex("[^A-Za-z0-9_-]"), "_")
                val cached = File(dir, "${channelSlug}_${safeId}.$ext")
                if (cached.exists() && cached.length() > 0L) return@withContext cached
                val res = apiClient.downloadExternalAttachment(sUrl, token, channelSlug, mediaId)
                val att = res.getOrNull() ?: return@withContext null
                cached.apply { writeBytes(att.bytes) }
            }
            if (loadingAudioKey != key) return@launch
            if (audioFile == null) {
                stopAudioPlayback()
                Toast.makeText(this@ExternalThreadActivity, getString(R.string.ext_attachment_label), Toast.LENGTH_SHORT).show()
                return@launch
            }
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(audioFile.absolutePath)
                    setOnPreparedListener { player ->
                        if (loadingAudioKey == key || playingMediaKey == key) {
                            loadingAudioKey = null
                            playingMediaKey = key
                            player.start()
                            adapter.notifyDataSetChanged()
                        } else {
                            runCatching { player.release() }
                        }
                    }
                    setOnCompletionListener {
                        stopAudioPlayback()
                    }
                    setOnErrorListener { _, _, _ ->
                        stopAudioPlayback()
                        true
                    }
                    prepareAsync()
                }
                mediaPlayer = mp
            } catch (_: Exception) {
                stopAudioPlayback()
            }
        }
    }

    // --- Inline Image Loading ---

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    private fun requestInlineImage(msg: ExternalMessage) {
        val mediaId = msg.mediaId.ifBlank { msg.id }
        val key = "$channelSlug:$mediaId"
        if (imageCache.get(key) != null || key in inFlightImages || key in failedImages) return
        val sUrl = prefs.serverUrl
        val token = prefs.token ?: return
        inFlightImages.add(key)

        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val att = apiClient.downloadExternalAttachment(sUrl, token, channelSlug, mediaId).getOrNull()
                    ?: return@withContext null
                decodeBoundedBitmap(att.bytes, MAX_INLINE_IMAGE_DIM)
            }
            inFlightImages.remove(key)
            if (bmp != null) {
                imageCache.put(key, bmp)
                adapter.notifyDataSetChanged()
            } else {
                failedImages.add(key)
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

        val isReadOnly = prefs.isReadOnlyAdmin
        val myUid = prefs.userId
        val supportsQueue = hasCap("claim") || hasCap("transfer") || hasCap("release") || hasCap("close")
        val isMine = !supportsQueue || (t.status == "assigned" && (myUid <= 0 || t.assignedUserId == myUid))
        val isUnassigned = supportsQueue && t.status == "unassigned"
        val isClosed = supportsQueue && t.status == "closed"
        val windowClosed = !t.windowOpen

        // Actions menu button
        val canShowMenu = !isReadOnly && (
            (isUnassigned && hasCap("claim")) ||
            (isMine && (hasCap("transfer") || hasCap("release") || hasCap("close")))
        )
        binding.btnExtActions.visibility = if (canShowMenu) View.VISIBLE else View.GONE

        // Banner state
        when {
            isReadOnly -> {
                binding.llExtBanner.visibility = View.GONE
            }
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

        // Composer visibility/enablement (keep hidden while live voice recording bar is active or read-only)
        val canType = !isReadOnly && isMine && !isClosed && !windowClosed
        binding.llExtComposer.visibility = if (!isReadOnly && !isRecording && isMine && !isClosed) View.VISIBLE else View.GONE
        binding.etExtMessage.isEnabled = canType
        binding.btnExtSend.isEnabled = canType
        binding.btnExtAttach.visibility = if (hasCap("attachments") && canType) View.VISIBLE else View.GONE
        binding.btnExtMic.visibility = if (hasCap("attachments") && canType) View.VISIBLE else View.GONE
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
            val effectiveText = if (upload != null && upload.mimeType.startsWith("audio/")) "" else text
            val res = apiClient.sendExternalMessage(
                baseUrl = sUrl,
                token = token,
                channel = channelSlug,
                threadId = threadId,
                requestId = sendNonce,
                text = effectiveText,
                attachmentFile = upload?.file,
                attachmentMime = upload?.mimeType
            )
            binding.btnExtSend.isEnabled = true
            res.onSuccess {
                sendNonce = ExternalChannelUi.newRequestNonce()
                binding.etExtMessage.setText("")
                clearPendingUpload()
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
        val key = "$channelSlug:$mediaId"
        imageCache.get(key)?.let { cachedBmp ->
            ImageViewerDialog.showBitmap(this, cachedBmp)
            return
        }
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
                    val safeId = msg.id.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "msg" }
                    val safeName = att.filename
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .trimStart('.')
                        .ifBlank { "attachment" }
                    File(dir, "${safeId}_${safeName}").apply { writeBytes(att.bytes) }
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
                    b.tvExtEvent.text = base
                    val noteText = e.note.trim()
                    if (noteText.isNotEmpty()) {
                        b.tvExtEventNote.visibility = View.VISIBLE
                        b.tvExtEventNote.text = noteText
                    } else {
                        b.tvExtEventNote.visibility = View.GONE
                    }
                }
                is TimelineItem.Msg -> {
                    b.tvExtEvent.visibility = View.GONE
                    b.tvExtEventNote.visibility = View.GONE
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

                    // Reset all media views before binding
                    b.ivExtMsgImage.visibility = View.GONE
                    b.ivExtMsgImage.setOnClickListener(null)
                    b.llExtMsgAudio.visibility = View.GONE
                    b.btnExtAudioPlay.setOnClickListener(null)
                    b.tvExtMsgAttachment.visibility = View.GONE
                    b.tvExtMsgAttachment.setOnClickListener(null)

                    if (m.hasMedia) {
                        val mediaId = m.mediaId.ifBlank { m.id }
                        val cacheKey = "$channelSlug:$mediaId"
                        when {
                            ExternalChannelUi.isImageMedia(m.msgType, m.filename) -> {
                                val cachedBmp = imageCache.get(cacheKey)
                                if (cachedBmp != null) {
                                    b.ivExtMsgImage.setImageBitmap(cachedBmp)
                                    b.ivExtMsgImage.clipToOutline = true
                                    b.ivExtMsgImage.visibility = View.VISIBLE
                                    b.ivExtMsgImage.setOnClickListener {
                                        ImageViewerDialog.showBitmap(this@ExternalThreadActivity, cachedBmp)
                                    }
                                } else {
                                    b.tvExtMsgAttachment.visibility = View.VISIBLE
                                    b.tvExtMsgAttachment.text = "🖼️ ${m.filename.ifBlank { getString(R.string.ext_attachment_label) }}"
                                    b.tvExtMsgAttachment.setTextColor(primaryText)
                                    b.tvExtMsgAttachment.setOnClickListener { openAttachment(m) }
                                    requestInlineImage(m)
                                }
                            }
                            ExternalChannelUi.isAudioMedia(m.msgType, m.filename) -> {
                                b.llExtMsgAudio.visibility = View.VISIBLE
                                val isPlayingThis = playingMediaKey == cacheKey
                                b.btnExtAudioPlay.setImageResource(
                                    if (isPlayingThis) R.drawable.ic_pause else R.drawable.ic_play
                                )
                                b.tvExtAudioLabel.text = m.filename.ifBlank { getString(R.string.ext_voice_message) }
                                b.btnExtAudioPlay.setOnClickListener { toggleAudioPlayback(m) }
                                b.llExtMsgAudio.setOnClickListener { toggleAudioPlayback(m) }
                            }
                            else -> {
                                b.tvExtMsgAttachment.visibility = View.VISIBLE
                                val label = m.filename.ifBlank { getString(R.string.ext_attachment_label) }
                                b.tvExtMsgAttachment.text = "📎 $label"
                                b.tvExtMsgAttachment.setTextColor(primaryText)
                                b.tvExtMsgAttachment.setOnClickListener { openAttachment(m) }
                            }
                        }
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
