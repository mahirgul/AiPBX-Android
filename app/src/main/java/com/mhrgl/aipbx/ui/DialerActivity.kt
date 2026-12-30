package com.mhrgl.aipbx.ui

import com.mhrgl.aipbx.util.BatteryPrompt
import com.mhrgl.aipbx.util.FullScreenCallPrompt
import com.mhrgl.aipbx.util.BatteryOptimizationHelper
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.ChatEventListener
import com.mhrgl.aipbx.data.ChatUploadPrep
import com.mhrgl.aipbx.data.ChatWebSocketManager
import com.mhrgl.aipbx.databinding.ActivityDialerBinding
import com.mhrgl.aipbx.engine.SipEngineListener
import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ChatCallMeta
import com.mhrgl.aipbx.model.ChatConversation
import com.mhrgl.aipbx.model.ChatMessage
import com.mhrgl.aipbx.model.ChatUploadResponse
import com.mhrgl.aipbx.model.ConnectionStatus
import com.mhrgl.aipbx.model.ContactItem
import com.mhrgl.aipbx.model.ExternalChannelInfo
import com.mhrgl.aipbx.model.ExternalThread
import com.mhrgl.aipbx.model.parseChatCallMeta
import com.mhrgl.aipbx.service.BackgroundModePolicy
import com.mhrgl.aipbx.service.FcmHelper
import com.mhrgl.aipbx.service.PbxForegroundService
import kotlinx.coroutines.launch

class DialerActivity : BaseActivity(), SipEngineListener, ChatEventListener {

    internal lateinit var binding: ActivityDialerBinding
    internal lateinit var prefs: AppPreferences
    internal val apiClient by lazy { ApiClient { prefs } }

    internal var pbxService: PbxForegroundService? = null
    private var isBound = false
    private val fcmStatusListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            updateFcmStatusUI()
        }
    }

    internal lateinit var historyAdapter: CallHistoryAdapter
    internal lateinit var contactsAdapter: ContactsAdapter
    internal lateinit var chatAdapter: ChatConversationAdapter
    internal val allConversations = mutableListOf<ChatConversation>()
    internal val chatCorporateContacts = mutableListOf<ContactItem>()

    internal fun isHistoryAdapterReady(): Boolean = ::historyAdapter.isInitialized
    internal fun isContactsAdapterReady(): Boolean = ::contactsAdapter.isInitialized
    internal fun isChatMessageAdapterReady(): Boolean = ::chatMessageAdapter.isInitialized

    // Embedded Chat Room
    internal lateinit var chatMessageAdapter: ChatMessageAdapter
    internal var currentChatConvId: Int = 0
    internal var currentChatTargetExt: String = ""
    internal var currentChatTargetName: String = ""
    internal var currentChatIsGroup: Boolean = false
    internal var currentChatGroupDetails: ChatConversation? = null
    internal var chatPendingUpload: ChatUploadResponse? = null
    internal var activeGroupCall: ChatCallMeta? = null
    internal val endedGroupCallIds = mutableSetOf<Long>()
    internal var isStartingOrJoiningChatCall: Boolean = false
    /** The call the server was last asked about (a call found in the history may be long over). */
    internal var probedGroupCallId: Long = 0L

    internal val chatTypingHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal var chatTypingSent = false
    internal var chatTypingSentAt = 0L
    internal var chatTypingConvId = 0
    internal val stopChatTyping = Runnable { sendChatTypingState(false) }

    internal val pickChatDocumentLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) handleChatPickedUri(uri, "file")
    }

    internal val pickChatPhotoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) handleChatPickedUri(uri, "image")
    }

    // Camera: a shot photo goes through the same prepare/upload flow as one from the gallery.
    internal val takeChatPhotoLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) handleChatPickedUri(ChatUploadPrep.cameraUri(this), "image")
    }

    // Since the manifest declares the CAMERA permission, Android requires it
    // to be granted before the camera app can be opened.
    internal val chatCameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takeChatPhotoLauncher.launch(ChatUploadPrep.cameraUri(this))
        else Toast.makeText(this, getString(R.string.err_camera_permission), Toast.LENGTH_LONG).show()
    }

    /** A video call waiting for the camera permission. */
    internal var pendingVideoCall: Pair<String, String?>? = null
    internal var pendingVideoIsChatCall: Boolean = false

    // Camera refused: the call goes out with audio only.
    internal val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val call = pendingVideoCall ?: return@registerForActivityResult
        val isChatCall = pendingVideoIsChatCall
        pendingVideoCall = null
        pendingVideoIsChatCall = false
        if (!granted) Toast.makeText(this, getString(R.string.err_camera_permission_video), Toast.LENGTH_LONG).show()
        if (isChatCall) {
            initiateChatCall(call.first, call.second ?: "", withVideo = granted)
        } else {
            initiateCall(call.first, call.second, withVideo = granted)
        }
    }

    internal var currentFilter = "all"
    internal enum class ChatFilter { ALL, DIRECT, GROUP, EXTERNAL }
    internal var chatFilterMode = ChatFilter.ALL

    // External Inbox (WhatsApp, Telegram, Messenger, SMS) — unified into All + optional External filter pill
    internal lateinit var externalThreadAdapter: ExternalThreadAdapter
    internal val externalChannels = mutableListOf<ExternalChannelInfo>()
    internal val allExternalThreads = mutableListOf<ExternalThread>()
    internal val isExternalChatScope: Boolean get() = chatFilterMode == ChatFilter.EXTERNAL
    internal var externalStatusFilter: String = "all"
    internal var externalProviderFilter: String = "all"
    internal var internalTotalUnread: Int = 0
    internal var externalTotalUnread: Int = 0

    internal var isDndEnabled = false
    internal var currentForwardAlways = ""
    internal var currentForwardBusy = ""
    internal var currentForwardNoAnswer = ""
    internal var currentNoAnswerTimeout = 20
    internal val timeoutOptions = listOf(10, 15, 20, 25, 30, 45)
    internal var isDeviceContactsSelected = false
    internal var corporateContactsList: List<ContactItem> = emptyList()
    internal var deviceContactsList: List<ContactItem> = emptyList()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as PbxForegroundService.LocalBinder
            pbxService = binder.getService()
            pbxService?.registerListener(this@DialerActivity)
            isBound = true

            updateConnectionUI(pbxService?.engine?.currentConnectionStatus ?: ConnectionStatus.DISCONNECTED)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            pbxService = null
            isBound = false
        }
    }

    internal val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.containsKey(Manifest.permission.RECORD_AUDIO)) {
            val recordAudioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
            if (!recordAudioGranted) {
                Toast.makeText(this, getString(R.string.err_mic_permission_call), Toast.LENGTH_LONG).show()
            }
        }
    }

    internal val requestContactsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            loadDeviceContacts()
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)) {
            // Permanently denied: guide user cleanly to app settings.
            val settingsIntent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", packageName, null)
            }
            AlertDialog.Builder(this)
                .setMessage(getString(R.string.btn_open_settings))
                .setPositiveButton(getString(R.string.btn_open_settings)) { _, _ ->
                    runCatching { startActivity(settingsIntent) }
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("saved_tab", currentTab.name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPreferences.getInstance(this)

        if (!prefs.isLoggedIn) {
            startActivity(Intent(this, ServerSetupActivity::class.java))
            finish()
            return
        }

        binding = ActivityDialerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backCallback)

        // Edge-to-edge WindowInsets support
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(systemBars.bottom, ime.bottom)
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, bottom)
            insets
        }

        ViewCompat.setWindowInsetsAnimationCallback(
            binding.root,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                    val systemBars = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                    )
                    val bottom = maxOf(systemBars.bottom, ime.bottom)
                    binding.root.setPadding(systemBars.left, systemBars.top, systemBars.right, bottom)
                    return insets
                }
            }
        )

        setupUserHeader()
        setupDialpad()
        setupBottomNav()
        setupHistoryTab()
        setupContactsTab()
        setupChatTab()
        setupFeaturesTab()
        savedInstanceState?.getString("saved_tab")?.let { tabName ->
            runCatching { Tab.valueOf(tabName) }.getOrNull()?.let { switchTab(it) }
        }
        checkPermissions()
        // One system request per start: the full-screen explanation waits for the next one.
        if (!BatteryPrompt.askOnce(this)) {
            FullScreenCallPrompt.askOnce(this)
        }

        // Background initial sync
        applyVideoEnabled()
        syncFeatures()
        syncDeviceToken()

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val extChannel = intent.getStringExtra(ChatKeys.EXTRA_EXTERNAL_CHANNEL)?.trim().orEmpty()
        val extThreadId = intent.getStringExtra(ChatKeys.EXTRA_EXTERNAL_THREAD_ID)?.trim().orEmpty()
        if (extChannel.isNotEmpty() && extThreadId.isNotEmpty()) {
            val extTitle = intent.getStringExtra(ChatKeys.EXTRA_EXTERNAL_TITLE)?.trim().orEmpty()
            intent.removeExtra(ChatKeys.EXTRA_EXTERNAL_CHANNEL)
            intent.removeExtra(ChatKeys.EXTRA_EXTERNAL_THREAD_ID)
            intent.removeExtra(ChatKeys.EXTRA_EXTERNAL_TITLE)
            switchTab(Tab.CHAT)
            ExternalThreadActivity.startById(this, extChannel, extThreadId, extTitle)
            return
        }
        val convId = intent.getIntExtra(ChatKeys.EXTRA_CONV_ID, 0)
        val targetExt = intent.getStringExtra(ChatKeys.EXTRA_TARGET_EXT) ?: ""
        val targetName = intent.getStringExtra(ChatKeys.EXTRA_TARGET_NAME)
        val isGroup = intent.getBooleanExtra(ChatKeys.EXTRA_IS_GROUP, false)
        val dialNum = intent.getStringExtra("extra_dial_number")
        val notifCallId = intent.getLongExtra("call_id", 0L).let {
            if (it > 0L) it else intent.getStringExtra("call_id")?.toLongOrNull() ?: 0L
        }
        val notifCallVideo = intent.getBooleanExtra("call_video", false) ||
            intent.getStringExtra("call_video") == "1"

        if (convId > 0 || targetExt.isNotEmpty()) {
            switchTab(Tab.CHAT)
            openChatRoom(convId, targetExt, targetName, isGroup)
            if (isGroup && notifCallId > 0L) {
                activeGroupCall = ChatCallMeta(callId = notifCallId, video = notifCallVideo)
                updateChatActiveCallBanner()
                if (::chatMessageAdapter.isInitialized) {
                    chatMessageAdapter.setGroupCallState(notifCallId, endedGroupCallIds)
                }
            }
        } else if (!dialNum.isNullOrEmpty()) {
            switchTab(Tab.DIALER)
            setDialNumber(dialNum)
        }
    }


    override fun onStart() {
        super.onStart()
        FcmHelper.addStatusListener(fcmStatusListener)
        updateFcmStatusUI()
        if (prefs.isLoggedIn && !PbxForegroundService.isServiceRunning) {
            PbxForegroundService.start(this)
        }
        val intent = Intent(this, PbxForegroundService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        ChatWebSocketManager.instance.addListener(this)
        updateBatteryOptimizationButton()
        updateFullScreenCallButton()
        updateFcmStatusUI()
        refreshVoicemailBadge()

        if (currentTab == Tab.HISTORY) {
            loadCallHistory(currentFilter)
        } else if (currentTab == Tab.CHAT) {
            if (isChatRoomOpen()) {
                ChatKeys.activeConversationId = currentChatConvId
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(10000 + (currentChatConvId % 1000))
                loadChatRoomMessages()
            } else if (isExternalChatScope) {
                loadExternalThreads(silent = false)
            } else {
                loadConversations()
            }
        }
        updateChatUnreadBadge()

        val sUrl = prefs.serverUrl
        val token = prefs.token
        if (!sUrl.isNullOrEmpty() && !token.isNullOrEmpty()) {
            ChatWebSocketManager.instance.connect(sUrl, token, prefs::sessionSnapshot)
        }

        val sleptInBackground = prefs.hasSleepingWarning
        prefs.hasSleepingWarning = false
        // At most once a week, never once exempt or when Push-to-Wake intentionally sleeps the service.
        val exempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        val pushWake = BackgroundModePolicy.shouldUsePushWakeMode(prefs)
        val now = System.currentTimeMillis()
        if (sleptInBackground && !exempt && !pushWake && now - prefs.sleepingWarningShownAt > 7 * 24 * 3600 * 1000L) {
            prefs.sleepingWarningShownAt = now
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.bg_restricted_title))
                .setMessage(getString(R.string.bg_restricted_msg))
                .setPositiveButton(getString(R.string.btn_edit_settings)) { _, _ ->
                    BatteryOptimizationHelper.showBatteryDialog(this)
                }
                .setNegativeButton(getString(R.string.btn_ok), null)
                .show()
        }
    }

    override fun onPause() {
        super.onPause()
        sendChatTypingState(false)
        if (ChatKeys.activeConversationId == currentChatConvId) {
            ChatKeys.activeConversationId = 0
        }
    }

    override fun onStop() {
        super.onStop()
        FcmHelper.removeStatusListener(fcmStatusListener)
        if (isBound) {
            pbxService?.unregisterListener(this)
            unbindService(serviceConnection)
            isBound = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (ChatKeys.activeConversationId == currentChatConvId) {
            ChatKeys.activeConversationId = 0
        }
        ChatWebSocketManager.instance.removeListener(this)
    }

    /** Number of new voicemail messages on the button in the header. */
    private fun refreshVoicemailBadge() {
        val token = prefs.token ?: return
        lifecycleScope.launch {
            apiClient.getVoicemail(prefs.serverUrl, token).onSuccess { res ->
                val n = res.newCount
                binding.tvVoicemailBadge.text = if (n > 99) "99+" else n.toString()
                binding.tvVoicemailBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
            }
        }
    }

    /**
     * Back closes the open chat, then goes to the keypad, then leaves. With
     * targetSdk 36 (predictive back) onBackPressed() is no longer called, so
     * this runs from the dispatcher.
     */
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                currentTab == Tab.CHAT && isChatRoomOpen() -> closeChatRoom()
                currentTab != Tab.DIALER -> switchTab(Tab.DIALER)
                else -> {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        }
    }

    // ================= HEADER & LOGOUT =================

    private fun setupUserHeader() {
        val ext = prefs.extension ?: "--"
        val name = prefs.fullName ?: (prefs.username ?: "")
        // Number and name only ("19000 (Mahir)"): the "Extension:" label took room without telling anything.
        binding.tvUserExt.text = if (name.isNotBlank() && name != ext) "$ext ($name)" else ext
        BrandLook.applyLogo(binding.ivHeaderLogo, prefs)
        prefs.serverUrl.takeIf { it.isNotBlank() }?.let { url ->
            lifecycleScope.launch {
                apiClient.ping(url).onSuccess { info ->
                    if (BrandLook.update(this@DialerActivity, prefs, apiClient, info)) {
                        BrandLook.applyLogo(binding.ivHeaderLogo, prefs)
                    }
                }
            }
        }

        binding.btnVoicemail.setOnClickListener { VoicemailActivity.start(this) }
        binding.btnAgentHeader.setOnClickListener {
            switchTab(Tab.AGENT)
            syncAgentStatus()
        }
        binding.btnAgentBack.setOnClickListener { switchTab(Tab.DIALER) }
        binding.btnAgentRefresh.setOnClickListener { syncAgentStatus() }

        binding.btnLogout.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.logout_title))
                .setMessage(getString(R.string.logout_confirm))
                .setPositiveButton(getString(R.string.btn_logout)) { _, _ ->
                    com.mhrgl.aipbx.service.FcmHelper.unregisterTokenFromServer(this)
                    com.mhrgl.aipbx.data.ChatWebSocketManager.instance.disconnect()
                    pbxService?.engine?.destroy()
                    prefs.clearAuth()
                    stopService(Intent(this, PbxForegroundService::class.java))
                    com.mhrgl.aipbx.service.SessionExpiry.clearSensitiveCaches(this)
                    startActivity(Intent(this, ServerSetupActivity::class.java))
                    finish()
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
        }
    }

    internal fun updateChatUnreadBadge() {
        val sUrl = prefs.serverUrl ?: return
        val token = prefs.token ?: return
        lifecycleScope.launch {
            val res = apiClient.getChatConversations(sUrl, token)
            res.onSuccess { list ->
                internalTotalUnread = list.sumOf { it.unreadCount }
                refreshCombinedChatBadge()
            }
        }
    }

    internal fun refreshCombinedChatBadge() {
        val totalUnread = internalTotalUnread + externalTotalUnread
        if (totalUnread > 0) {
            binding.tvChatBadge.visibility = View.VISIBLE
            binding.tvChatBadge.text = if (totalUnread > 9) "9+" else totalUnread.toString()
        } else {
            binding.tvChatBadge.visibility = View.GONE
        }
    }

    // ================= BOTTOM NAVIGATION =================

    internal enum class Tab { DIALER, HISTORY, CONTACTS, CHAT, AGENT, FEATURES }
    private var currentTab: Tab = Tab.DIALER

    private fun setupBottomNav() {
        binding.tabDialer.setOnClickListener { switchTab(Tab.DIALER) }
        binding.tabHistory.setOnClickListener {
            switchTab(Tab.HISTORY)
            loadCallHistory(currentFilter)
        }
        binding.tabContacts.setOnClickListener {
            switchTab(Tab.CONTACTS)
            if (isDeviceContactsSelected) {
                loadDeviceContacts()
            } else {
                loadCorporateContacts()
            }
        }
        binding.tabChat.setOnClickListener {
            if (currentTab == Tab.CHAT && isChatRoomOpen()) {
                closeChatRoom()
            } else {
                switchTab(Tab.CHAT)
                if (!isChatRoomOpen()) {
                    loadConversations()
                }
            }
        }
        binding.tabFeatures.setOnClickListener {
            switchTab(Tab.FEATURES)
            syncFeatures()
        }
    }

    internal fun switchTab(tab: Tab) {
        currentTab = tab
        val colorActive = ContextCompat.getColor(this, R.color.primary)
        val colorInactive = ContextCompat.getColor(this, R.color.text_secondary)

        // Reset all tabs
        binding.ivTabDialer.setColorFilter(colorInactive)
        binding.tvTabDialer.setTextColor(colorInactive)
        binding.ivTabHistory.setColorFilter(colorInactive)
        binding.tvTabHistory.setTextColor(colorInactive)
        binding.ivTabContacts.setColorFilter(colorInactive)
        binding.tvTabContacts.setTextColor(colorInactive)
        binding.ivTabChat.setColorFilter(colorInactive)
        binding.tvTabChat.setTextColor(colorInactive)
        binding.ivTabFeatures.setColorFilter(colorInactive)
        binding.tvTabFeatures.setTextColor(colorInactive)

        binding.layoutDialpad.visibility = View.GONE
        binding.layoutHistory.visibility = View.GONE
        binding.layoutContacts.visibility = View.GONE
        binding.layoutChat.visibility = View.GONE
        binding.layoutAgent.visibility = View.GONE
        binding.layoutFeatures.visibility = View.GONE

        if (tab != Tab.CHAT) {
            ChatKeys.activeConversationId = 0
        }

        when (tab) {
            Tab.DIALER -> {
                binding.layoutDialpad.visibility = View.VISIBLE
                binding.ivTabDialer.setColorFilter(colorActive)
                binding.tvTabDialer.setTextColor(colorActive)
            }
            Tab.HISTORY -> {
                binding.layoutHistory.visibility = View.VISIBLE
                binding.ivTabHistory.setColorFilter(colorActive)
                binding.tvTabHistory.setTextColor(colorActive)
            }
            Tab.CONTACTS -> {
                binding.layoutContacts.visibility = View.VISIBLE
                binding.ivTabContacts.setColorFilter(colorActive)
                binding.tvTabContacts.setTextColor(colorActive)
            }
            Tab.CHAT -> {
                binding.layoutChat.visibility = View.VISIBLE
                binding.ivTabChat.setColorFilter(colorActive)
                binding.tvTabChat.setTextColor(colorActive)
                if (isChatRoomOpen()) {
                    ChatKeys.activeConversationId = currentChatConvId
                }
            }
            Tab.AGENT -> {
                binding.layoutAgent.visibility = View.VISIBLE
            }
            Tab.FEATURES -> {
                binding.layoutFeatures.visibility = View.VISIBLE
                binding.ivTabFeatures.setColorFilter(colorActive)
                binding.tvTabFeatures.setTextColor(colorActive)
                updateFcmStatusUI()
            }
        }

        binding.bottomNav.visibility = if (tab == Tab.CHAT && isChatRoomOpen()) View.GONE else View.VISIBLE
    }

    fun isChatRoomOpen(): Boolean = binding.layoutChatRoom.visibility == View.VISIBLE

    // ================= PERMISSIONS & ENGINE STATUS =================

    private fun checkPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun updateConnectionUI(status: ConnectionStatus) {
        when (status) {
            ConnectionStatus.CONNECTED -> {
                binding.vStatusDot.setBackgroundResource(R.drawable.circle_status)
                binding.vStatusDot.background.setTint(ContextCompat.getColor(this, R.color.status_connected))
                binding.tvStatus.text = getString(R.string.status_connected)
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connected))
            }
            ConnectionStatus.CONNECTING -> {
                binding.vStatusDot.setBackgroundResource(R.drawable.circle_status)
                binding.vStatusDot.background.setTint(ContextCompat.getColor(this, R.color.status_connecting))
                binding.tvStatus.text = getString(R.string.status_connecting)
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connecting))
            }
            ConnectionStatus.DISCONNECTED -> {
                binding.vStatusDot.setBackgroundResource(R.drawable.circle_status)
                binding.vStatusDot.background.setTint(ContextCompat.getColor(this, R.color.status_disconnected))
                binding.tvStatus.text = getString(R.string.status_disconnected)
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_disconnected))
            }
        }
    }

    // --- SipEngineListener ---

    override fun onConnectionStatusChanged(status: ConnectionStatus) {
        runOnUiThread { updateConnectionUI(status) }
    }

    override fun onCallStatusChanged(status: CallStatus) {
        if (status == CallStatus.ACTIVE || status == CallStatus.RINGING_OUTGOING) {
            val intent = Intent(this, CallActivity::class.java)
            startActivity(intent)
        }
    }

    override fun onIncomingCall(callerName: String, callerNumber: String) {
        // Handled by Foreground Service
    }

    // --- ChatEventListener ---

    override fun onVoicemail(caller: String, durationSec: Int, newCount: Int, text: String) {
        runOnUiThread { refreshVoicemailBadge() }
    }

    override fun onNewMessage(message: ChatMessage) {
        runOnUiThread {
            if (isChatRoomOpen() && message.conversationId == currentChatConvId) {
                when (message.systemEvent) {
                    "call_started" -> {
                        parseChatCallMeta(message.systemMeta)?.let { meta ->
                            endedGroupCallIds.remove(meta.callId)
                            activeGroupCall = meta
                            chatMessageAdapter.setGroupCallState(meta.callId, endedGroupCallIds)
                            updateChatActiveCallBanner()
                        }
                    }
                    "call_ended" -> {
                        parseChatCallMeta(message.systemMeta)?.let { meta ->
                            endedGroupCallIds.add(meta.callId)
                            if (activeGroupCall?.callId == meta.callId) {
                                activeGroupCall = null
                            }
                            chatMessageAdapter.setGroupCallState(activeGroupCall?.callId, endedGroupCallIds)
                            updateChatActiveCallBanner()
                        }
                    }
                }
                chatMessageAdapter.addMessage(message)
                binding.rvChatMessages.scrollToPosition(chatMessageAdapter.itemCount - 1)
                ChatWebSocketManager.instance.sendMarkRead(currentChatConvId, message.id)
            }
            if (currentTab == Tab.CHAT) {
                loadConversations()
            }
            if (message.systemEvent == "app_notice" && externalChannels.isNotEmpty()) {
                loadExternalThreads(silent = true)
            }
            updateChatUnreadBadge()
        }
    }

    override fun onReceipts(conversationId: Int, readUpto: Long, deliveredUpto: Long) {
        if (conversationId == currentChatConvId) {
            runOnUiThread {
                if (::chatMessageAdapter.isInitialized) chatMessageAdapter.applyReceipts(readUpto, deliveredUpto)
            }
        }
    }

    override fun onMessageDeleted(conversationId: Int, messageId: Long) {
        if (conversationId == currentChatConvId) {
            runOnUiThread {
                if (::chatMessageAdapter.isInitialized) chatMessageAdapter.markDeleted(messageId)
            }
        }
    }

    override fun onTyping(conversationId: Int, fromName: String, isTyping: Boolean) {
        if (conversationId == currentChatConvId) {
            runOnUiThread {
                if (!isChatRoomOpen()) return@runOnUiThread
                if (isTyping) {
                    binding.tvChatTyping.visibility = View.VISIBLE
                    binding.tvChatTyping.text = getString(R.string.typing_name, fromName)
                } else {
                    binding.tvChatTyping.visibility = View.GONE
                }
            }
        }
    }

    override fun onGroupCreated(conversation: ChatConversation) {
        runOnUiThread {
            if (currentTab == Tab.CHAT) loadConversations()
            updateChatUnreadBadge()
        }
    }

    override fun onGroupUpdated(conversationId: Int, title: String?, avatarUrl: String?, description: String?) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                loadChatRoomGroupDetails()
            }
            if (currentTab == Tab.CHAT) loadConversations()
        }
    }

    override fun onGroupMemberAdded(conversationId: Int, members: List<String>, actor: String) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                loadChatRoomGroupDetails()
            }
            if (currentTab == Tab.CHAT) loadConversations()
        }
    }

    override fun onGroupMemberRemoved(conversationId: Int, extension: String, actor: String) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                val myExt = prefs.extension ?: ""
                if (extension == myExt) {
                    Toast.makeText(this@DialerActivity, getString(R.string.msg_removed_from_group), Toast.LENGTH_LONG).show()
                    closeChatRoom()
                } else {
                    loadChatRoomGroupDetails()
                }
            }
            if (currentTab == Tab.CHAT) loadConversations()
            updateChatUnreadBadge()
        }
    }

    override fun onGroupRoleUpdated(conversationId: Int, extension: String, role: String, actor: String) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                loadChatRoomGroupDetails()
            }
            if (currentTab == Tab.CHAT) loadConversations()
        }
    }

    override fun onGroupDeleted(conversationId: Int) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                Toast.makeText(this@DialerActivity, getString(R.string.msg_group_deleted), Toast.LENGTH_LONG).show()
                closeChatRoom()
            }
            if (currentTab == Tab.CHAT) loadConversations()
            updateChatUnreadBadge()
        }
    }

    override fun onConversationDeleted(conversationId: Int) {
        runOnUiThread {
            if (isChatRoomOpen() && conversationId == currentChatConvId) {
                closeChatRoom()
            }
            if (currentTab == Tab.CHAT) loadConversations()
            updateChatUnreadBadge()
        }
    }

    override fun onExternalMessage(channel: String, threadId: String, title: String, text: String) {
        runOnUiThread {
            if (externalChannels.isNotEmpty()) {
                loadExternalThreads(silent = true)
            }
        }
    }

    override fun onPresence(extension: String, isOnline: Boolean) {
        runOnUiThread {
            if (isChatRoomOpen()) {
                if (!currentChatIsGroup && extension == currentChatTargetExt) {
                    applyChatRoomPresence(isOnline)
                } else if (currentChatIsGroup) {
                    // The snapshot produces a separate event for every extension — refresh
                    // only if it is a member of this group (or the members are not known yet).
                    val members = currentChatGroupDetails?.participants
                    if (members == null || members.any { it.extension == extension }) {
                        loadChatRoomGroupDetails()
                    }
                }
            }

            var changed = false
            for (i in 0 until allConversations.size) {
                val c = allConversations[i]
                if (c.targetExt == extension) {
                    allConversations[i] = c.copy(targetOnline = isOnline)
                    changed = true
                }
            }
            if (changed) {
                filterConversations(binding.etChatSearch.text?.toString() ?: "")
            }
        }
    }
}