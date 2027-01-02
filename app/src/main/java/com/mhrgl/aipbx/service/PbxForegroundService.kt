package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.util.L10n
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.mhrgl.aipbx.AiPbxApp
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.ChatEventListener
import com.mhrgl.aipbx.data.ChatWebSocketManager
import com.mhrgl.aipbx.engine.SipEngineListener
import com.mhrgl.aipbx.engine.SipWebRtcEngine
import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ChatMessage
import com.mhrgl.aipbx.model.ConnectionStatus
import com.mhrgl.aipbx.ui.CallActivity
import com.mhrgl.aipbx.ui.ChatKeys
import com.mhrgl.aipbx.ui.DialerActivity
import com.mhrgl.aipbx.ui.IncomingCallActivity
import com.mhrgl.aipbx.util.DiagnosticLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

class PbxForegroundService : Service(), SipEngineListener, ChatEventListener {

    private val binder = LocalBinder()
    lateinit var engine: SipWebRtcEngine
        private set
    lateinit var prefs: AppPreferences
        private set

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var ringtone: Ringtone? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val listeners = CopyOnWriteArrayList<SipEngineListener>()
    private val apiClient by lazy { ApiClient { prefs } }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Reconnection exponential backoff & network awareness (M28)
    private var isNetworkAvailable = true
    private var currentReconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
    /** elapsedRealtime since when the engine is not registered (0 = registered). */
    private var notRegisteredSinceMs = 0L

    // Push-to-Wake idle sleep management (active unless the user chose stayConnected; needs working FCM)
    private var stoppingForPushSleep = false
    private var stoppedByTimeout = false
    private var fcmWakeUntilMs = 0L
    private val sleepHandler = Handler(Looper.getMainLooper())
    private val sleepRunnable = Runnable { attemptPushSleep() }
    private val fcmStatusListener: () -> Unit = {
        sleepHandler.post { handleBackgroundModeChanged() }
    }

    private fun isPushWakeModeActive(): Boolean =
        BackgroundModePolicy.shouldUsePushWakeMode(prefs)

    private fun scheduleBackgroundSleepIfNeeded() {
        sleepHandler.removeCallbacks(sleepRunnable)
        if (!isPushWakeModeActive()) return
        if (AiPbxApp.isInForeground) return
        if (BackgroundModePolicy.isCallBusy(engine.currentCallStatus)) return
        val delayMs = BackgroundModePolicy.nextSleepCheckDelayMs(SystemClock.elapsedRealtime(), fcmWakeUntilMs)
        Log.d(TAG, "Push-to-Wake: scheduling idle sleep check in ${delayMs / 1000}s")
        sleepHandler.postDelayed(sleepRunnable, delayMs)
    }

    private fun attemptPushSleep() {
        val now = SystemClock.elapsedRealtime()
        val pushWake = isPushWakeModeActive()
        if (!BackgroundModePolicy.canSleepNow(pushWake, AiPbxApp.isInForeground, engine.currentCallStatus, now, fcmWakeUntilMs)) {
            if (pushWake && !AiPbxApp.isInForeground && !BackgroundModePolicy.isCallBusy(engine.currentCallStatus)) {
                scheduleBackgroundSleepIfNeeded()
            }
            return
        }
        DiagnosticLogStore.i(TAG, "Push-to-Wake: idle in background with FCM active; stopping foreground service.")
        stoppingForPushSleep = true
        ResurrectionReceiver.cancel(this)
        ChatWebSocketManager.instance.disconnect()
        stopSelf()
    }

    private fun handleForegroundChanged(inForeground: Boolean) {
        if (inForeground) {
            sleepHandler.removeCallbacks(sleepRunnable)
            if (prefs.isLoggedIn) {
                if (engine.currentConnectionStatus == ConnectionStatus.DISCONNECTED) {
                    connectSip()
                }
                connectChatWs()
            }
        } else {
            scheduleBackgroundSleepIfNeeded()
        }
    }

    private fun handleBackgroundModeChanged() {
        if (isPushWakeModeActive()) {
            ResurrectionReceiver.cancel(this)
            scheduleBackgroundSleepIfNeeded()
        } else {
            sleepHandler.removeCallbacks(sleepRunnable)
            if (prefs.isLoggedIn) {
                ResurrectionReceiver.schedule(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    // Native Doze/Sleep watchdog: refreshes the SIP registration every 2 minutes (M1, M2, M14)
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            runWatchdogCheck()
            watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /**
     * Follows up the watchdog's forced REGISTER. JsSIP reports every successful
     * REGISTER, so no report within REGISTER_ANSWER_TIMEOUT_MS means the request
     * was never answered. Seen on 2026-10-15: after a video call the engine's
     * JavaScript stopped running (registration stuck at the 401 challenge for
     * hours) while the app still showed "connected", so calls never rang. A
     * failed REGISTER (network gone) reports DISCONNECTED instead and goes the
     * normal reconnect way; this only catches the silent case. Not during a
     * call: the call itself shows the engine is alive.
     */
    private var registrationCheckForcedAt = 0L
    private val registrationCheck = Runnable {
        if (SipWatchdogPolicy.shouldRestartOnUnansweredRegister(
                isLoggedIn = prefs.isLoggedIn,
                isNetworkAvailable = isNetworkAvailable,
                callStatus = engine.currentCallStatus,
                connectionStatus = engine.currentConnectionStatus,
                lastRegisteredMs = engine.lastRegisteredMs,
                refreshForcedAtMs = registrationCheckForcedAt
            )
        ) {
            DiagnosticLogStore.w(TAG, "Watchdog: forced REGISTER got no answer in ${REGISTER_ANSWER_TIMEOUT_MS / 1000}s, restarting the engine")
            engine.restart("no REGISTER answer after the watchdog refresh")
        }
    }

    private fun runWatchdogCheck() {
        try {
            if (prefs.isLoggedIn) {
                checkAndRefreshToken()
                val now = SystemClock.elapsedRealtime()
                when (
                    SipWatchdogPolicy.decideAction(
                        isEngineReady = engine.isEngineReady,
                        connectionStatus = engine.currentConnectionStatus,
                        nowElapsedMs = now,
                        notRegisteredSinceMs = notRegisteredSinceMs,
                        lastRegisteredMs = engine.lastRegisteredMs,
                        refreshForcedAtMs = registrationCheckForcedAt,
                        connectingTimeoutMs = CONNECTING_TIMEOUT_MS,
                        registerAnswerTimeoutMs = REGISTER_ANSWER_TIMEOUT_MS
                    )
                ) {
                    SipWatchdogPolicy.WatchdogAction.CONNECT -> {
                        if (!engine.isEngineReady) {
                            DiagnosticLogStore.w(TAG, "Watchdog: Engine not ready, re-triggering connectSip()")
                        } else if (engine.currentConnectionStatus == ConnectionStatus.DISCONNECTED) {
                            DiagnosticLogStore.w(TAG, "Watchdog: Engine DISCONNECTED, re-triggering connectSip()")
                        } else {
                            DiagnosticLogStore.w(TAG, "Watchdog: not registered for ${(now - notRegisteredSinceMs) / 1000}s while CONNECTING, reconnecting")
                        }
                        connectSip()
                    }
                    SipWatchdogPolicy.WatchdogAction.WAIT_CONNECTING -> {
                        DiagnosticLogStore.d(TAG, "Watchdog: Engine CONNECTING, waiting for outcome")
                    }
                    SipWatchdogPolicy.WatchdogAction.SKIP_REFRESH_IN_FLIGHT -> {
                        Log.d(TAG, "Watchdog: forced REGISTER already in flight; skipping duplicate refresh")
                    }
                    SipWatchdogPolicy.WatchdogAction.SKIP_RECENT_REGISTER -> {
                        Log.d(TAG, "Watchdog: registration confirmed ${(now - engine.lastRegisteredMs) / 1000}s ago; skipping redundant refresh")
                    }
                    SipWatchdogPolicy.WatchdogAction.FORCE_REGISTER -> {
                        // Refresh the registration for real: a socket that died silently (network
                        // change, half-open TCP, PBX restart) otherwise still looks registered here.
                        DiagnosticLogStore.d(TAG, "Watchdog: Engine CONNECTED, forcing REGISTER refresh")
                        engine.reRegister(force = true)
                        watchdogHandler.removeCallbacks(registrationCheck)
                        registrationCheckForcedAt = now
                        watchdogHandler.postDelayed(registrationCheck, REGISTER_ANSWER_TIMEOUT_MS)
                    }
                }
                connectChatWs()
            }
        } catch (e: Exception) {
            DiagnosticLogStore.e(TAG, "Watchdog error", e)
        }
    }

    private fun connectChatWs() {
        if (!prefs.isLoggedIn) return
        val sUrl = prefs.serverUrl
        val tok = prefs.token
        if (!sUrl.isNullOrEmpty() && !tok.isNullOrEmpty()) {
            ChatWebSocketManager.instance.connect(sUrl, tok, prefs::sessionSnapshot)
        }
    }

    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable {
        if (SipWatchdogPolicy.shouldRunScheduledReconnect(
                isLoggedIn = prefs.isLoggedIn,
                isNetworkAvailable = isNetworkAvailable,
                connectionStatus = engine.currentConnectionStatus,
                isRestarting = engine.isRestarting
            )
        ) {
            Log.i(TAG, "Auto-reconnecting SIP (backoff delay was ${currentReconnectDelayMs}ms) (M14/M28)...")
            connectSip()
        }
    }

    private var refreshingSession = false

    private fun checkAndRefreshToken() {
        val now = System.currentTimeMillis()
        if (refreshingSession || now - prefs.lastTokenRefreshTime <= 24 * 3600 * 1000L || !prefs.isLoggedIn) return
        val session = prefs.sessionSnapshot() ?: return
        refreshingSession = true
        serviceScope.launch(Dispatchers.Main.immediate) {
            try {
                if (apiClient.refreshSavedSession(session) && prefs.sessionSnapshot()?.generation == session.generation) {
                    FcmHelper.initIfConfigured(this@PbxForegroundService)
                    connectChatWs()
                }
            } finally {
                refreshingSession = false
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): PbxForegroundService = this@PbxForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        activeInstance = this
        stoppingForPushSleep = false
        stoppedByTimeout = false

        // Register channels and satisfy Android's 5s startForeground deadline immediately before heavy init.
        ensureNotificationChannels(this)
        try {
            val initialNotif = NotificationCompat.Builder(this, CHANNEL_ID_SERVICE)
                .setContentTitle(getString(R.string.app_name))
                .setSmallIcon(R.drawable.ic_stat_aipbx)
                .setColor(0xFFD97706.toInt())
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgsType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                startForeground(NOTIFICATION_ID_SERVICE, initialNotif, fgsType)
            } else {
                startForeground(NOTIFICATION_ID_SERVICE, initialNotif)
            }
        } catch (e: Exception) {
            DiagnosticLogStore.e(TAG, "Error in startForeground; stopping service cleanly", e)
            isServiceRunning = false
            activeInstance = null
            stopSelf()
            return
        }

        prefs = AppPreferences.getInstance(this)
        DiagnosticLogStore.i(TAG, "PbxForegroundService onCreate (pushWake=${isPushWakeModeActive()}, loggedIn=${prefs.isLoggedIn})")
        engine = SipWebRtcEngine(this)
        engine.listener = this
        updateServiceNotification(ConnectionStatus.CONNECTING, CallStatus.IDLE)

        // Initialize FCM if configured on server (runtime dynamic)
        FcmHelper.addStatusListener(fcmStatusListener)
        FcmHelper.initIfConfigured(this)

        // Bounded WakeLock (refreshed on watchdog/call activity) to avoid Play Excessive Partial Wake Locks.
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AiPbxPhone:ServiceWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_WINDOW_MS)
        }

        // Modern WifiLock (LOW_LATENCY on API 29+, avoiding deprecated FULL_HIGH_PERF no-op on API 34+).
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager.createWifiLock(
            wifiMode,
            "AiPbxPhone:ServiceWifiLock"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }

        // Vibrator
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        // Android 14+ (API 34+) USE_FULL_SCREEN_INTENT denetimi (M10)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.canUseFullScreenIntent()) {
                DiagnosticLogStore.w(TAG, "NotificationManager.canUseFullScreenIntent() is FALSE")
            }
        }

        // Auto-reconnect on network change (WiFi <-> LTE) (M7)
        try {
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    reconnectHandler.post {
                        if (!isServiceRunning) return@post
                        DiagnosticLogStore.i(TAG, "Network available; resetting backoff and reconnecting SIP/Chat")
                        isNetworkAvailable = true
                        currentReconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                        reconnectHandler.removeCallbacks(reconnectRunnable)
                        // A call in progress keeps its UA and moves its audio to the new network.
                        if (::engine.isInitialized) engine.onNetworkChanged()
                        if (prefs.isLoggedIn) {
                            connectSip()
                            connectChatWs()
                        }
                    }
                }

                override fun onLost(network: Network) {
                    reconnectHandler.post {
                        if (!isServiceRunning) return@post
                        DiagnosticLogStore.w(TAG, "Default network lost; pausing reconnects")
                        isNetworkAvailable = false
                        reconnectHandler.removeCallbacks(reconnectRunnable)
                    }
                }
            }
            networkCallback?.let { connectivityManager?.registerDefaultNetworkCallback(it) }
        } catch (e: Exception) {
            DiagnosticLogStore.e(TAG, "Could not register network callback", e)
        }

        connectSip()
        ChatWebSocketManager.instance.addListener(this)
        connectChatWs()

        // Start the periodic native watchdog (every 2 minutes) (M1, M2)
        watchdogHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)

        // Set the AlarmManager watchdog only in Always-Connected mode; Push-to-Wake relies on FCM.
        if (isPushWakeModeActive()) {
            ResurrectionReceiver.cancel(this)
            scheduleBackgroundSleepIfNeeded()
        } else {
            ResurrectionReceiver.schedule(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ANSWER -> {
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                        this,
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    stopRinging()
                    engine.answerCall()
                    val callIntent = Intent(this, CallActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(callIntent)
                } else {
                    // Without the microphone permission, bring IncomingCallActivity to the front to ask for it instead of answering directly
                    val incomingIntent = Intent(this, com.mhrgl.aipbx.ui.IncomingCallActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(com.mhrgl.aipbx.ui.IncomingCallActivity.EXTRA_CALLER_NAME, engine.activeCallerName)
                        putExtra(com.mhrgl.aipbx.ui.IncomingCallActivity.EXTRA_CALLER_NUMBER, engine.activeCallerNumber)
                    }
                    startActivity(incomingIntent)
                }
            }
            ACTION_ANSWER_VIDEO -> {
                // Video answer from the notification (#83). Without microphone or camera
                // permission the full-screen call screen asks for them instead.
                val granted = { p: String ->
                    androidx.core.content.ContextCompat.checkSelfPermission(this, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
                }
                if (granted(android.Manifest.permission.RECORD_AUDIO) && granted(android.Manifest.permission.CAMERA)) {
                    stopRinging()
                    engine.answerCall(prefs.videoLimits)
                    startActivity(Intent(this, CallActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                } else {
                    startActivity(Intent(this, com.mhrgl.aipbx.ui.IncomingCallActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(com.mhrgl.aipbx.ui.IncomingCallActivity.EXTRA_CALLER_NAME, engine.activeCallerName)
                        putExtra(com.mhrgl.aipbx.ui.IncomingCallActivity.EXTRA_CALLER_NUMBER, engine.activeCallerNumber)
                    })
                }
            }
            ACTION_DECLINE -> {
                stopRinging()
                cancelIncomingCallNotification()
                engine.rejectCall()
            }
            ACTION_FCM_WAKE -> {
                DiagnosticLogStore.i(TAG, "onStartCommand: ACTION_FCM_WAKE received (holding wake window for ${BackgroundModePolicy.FCM_WAKE_HOLD_MS / 1000}s)")
                stoppingForPushSleep = false
                runCatching { wakeLock?.acquire(WAKE_LOCK_WINDOW_MS) }
                fcmWakeUntilMs = SystemClock.elapsedRealtime() + BackgroundModePolicy.FCM_WAKE_HOLD_MS
                sleepHandler.removeCallbacks(sleepRunnable)
                connectSip(forceReconnect = true)
                scheduleBackgroundSleepIfNeeded()
            }
            ACTION_RECONNECT -> {
                DiagnosticLogStore.i(TAG, "onStartCommand: ACTION_RECONNECT")
                connectSip()
            }
            ACTION_RELOAD_ACCOUNT -> {
                DiagnosticLogStore.i(TAG, "onStartCommand: ACTION_RELOAD_ACCOUNT")
                stoppingForPushSleep = false
                ChatWebSocketManager.instance.disconnect()
                connectSip()
                connectChatWs()
                updateServiceNotification()
            }
            ACTION_WATCHDOG -> {
                DiagnosticLogStore.d(TAG, "onStartCommand: ACTION_WATCHDOG")
                runCatching { wakeLock?.acquire(WAKE_LOCK_WINDOW_MS) }
                // Keep the in-process watchdog synchronized with the AlarmManager
                // watchdog so both clocks never fire back-to-back.
                watchdogHandler.removeCallbacks(watchdogRunnable)
                watchdogHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
                runWatchdogCheck()
            }
        }
        return if (isPushWakeModeActive()) START_NOT_STICKY else START_STICKY
    }

    fun connectSip(forceReconnect: Boolean = false) {
        if (!prefs.isLoggedIn) return

        val wsUrl = prefs.wsUrl
        val ext = prefs.extension ?: return
        var sipUser = prefs.sipUsername ?: "${ext}-mob-webrtc"
        if (!sipUser.endsWith("-mob-webrtc")) {
            sipUser = "${ext}-mob-webrtc"
            prefs.sipUsername = sipUser
        }
        val sipPass = prefs.sipPassword
        val domain = prefs.domain
        val displayName = prefs.fullName ?: ext

        // T-5 / after a keystore recovery: if the SIP password is not in the encrypted store yet,
        // fetch fresh SIP credentials from the server with the session token and save them
        if (sipPass.isNullOrEmpty() || wsUrl.isNullOrEmpty() || domain.isNullOrEmpty()) {
            Log.i(TAG, "SIP credentials missing from encrypted storage. Fetching fresh credentials via session token (T-5)...")
            val session = prefs.sessionSnapshot()
            if (session != null) {
                serviceScope.launch(Dispatchers.Main.immediate) {
                    if (apiClient.refreshSavedSession(session)
                        && prefs.sessionSnapshot()?.generation == session.generation
                        && !prefs.sipPassword.isNullOrEmpty()
                        && !prefs.wsUrl.isNullOrEmpty()
                        && !prefs.domain.isNullOrEmpty()) {
                        FcmHelper.initIfConfigured(this@PbxForegroundService)
                        connectSip(forceReconnect = forceReconnect)
                    }
                }
            }
            return
        }

        DiagnosticLogStore.i(TAG, "Connecting SIP: user=$sipUser ws=$wsUrl (forceReconnect=$forceReconnect)")
        engine.register(
            wsUrl = wsUrl,
            sipUsername = sipUser,
            sipPassword = sipPass,
            domain = domain,
            displayName = displayName,
            turnUrl = prefs.turnUrl,
            turnUser = prefs.turnUsername,
            turnPass = prefs.turnCredential,
            forceReconnect = forceReconnect
        )
    }

    fun registerListener(listener: SipEngineListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun unregisterListener(listener: SipEngineListener) {
        listeners.remove(listener)
    }

    // --- SipEngineListener Callbacks ---

    override fun onConnectionStatusChanged(status: ConnectionStatus) {
        // Not "since CONNECTING": JsSIP's own retries flip CONNECTING/DISCONNECTED every
        // few seconds, so only the time since the last registration tells a stuck engine.
        notRegisteredSinceMs = when {
            status == ConnectionStatus.CONNECTED -> 0L
            notRegisteredSinceMs == 0L -> SystemClock.elapsedRealtime()
            else -> notRegisteredSinceMs
        }
        updateServiceNotification(status)
        listeners.forEach { it.onConnectionStatusChanged(status) }

        if (status == ConnectionStatus.DISCONNECTED && prefs.isLoggedIn) {
            if (engine.isRestarting) {
                DiagnosticLogStore.d(TAG, "SIP DISCONNECTED during engine restart; waiting for restarted WebView")
                reconnectHandler.removeCallbacks(reconnectRunnable)
            } else if (isNetworkAvailable) {
                DiagnosticLogStore.w(TAG, "SIP DISCONNECTED; scheduling reconnect in ${currentReconnectDelayMs}ms")
                reconnectHandler.removeCallbacks(reconnectRunnable)
                reconnectHandler.postDelayed(reconnectRunnable, currentReconnectDelayMs)
                // Exponential backoff (3 s -> 6 -> 12 -> 24 -> 48 -> 60 s ceiling)
                currentReconnectDelayMs = (currentReconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            } else {
                DiagnosticLogStore.w(TAG, "SIP DISCONNECTED while network unavailable; waiting for network")
            }
        } else if (status == ConnectionStatus.CONNECTING) {
            // An active handshake is underway; cancel any stale delayed reconnect so it
            // cannot tear down the connecting UA if DNS/TLS takes >3s.
            reconnectHandler.removeCallbacks(reconnectRunnable)
        } else if (status == ConnectionStatus.CONNECTED) {
            reconnectHandler.removeCallbacks(reconnectRunnable)
            if (registrationCheckForcedAt > 0L && engine.lastRegisteredMs >= registrationCheckForcedAt) {
                watchdogHandler.removeCallbacks(registrationCheck)
            }
            currentReconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        }
    }

    override fun onCallStatusChanged(status: CallStatus) {
        if (status == CallStatus.ACTIVE || status == CallStatus.ENDED || status == CallStatus.IDLE) {
            stopRinging()
            cancelIncomingCallNotification()
        }
        if (BackgroundModePolicy.isCallBusy(status)) {
            sleepHandler.removeCallbacks(sleepRunnable)
        } else {
            scheduleBackgroundSleepIfNeeded()
        }
        updateServiceNotification(engine.currentConnectionStatus, status)
        listeners.forEach { it.onCallStatusChanged(status) }
    }

    override fun onVideoActiveChanged(active: Boolean) {
        listeners.forEach { it.onVideoActiveChanged(active) }
    }

    override fun onIncomingCall(callerName: String, callerNumber: String) {
        sleepHandler.removeCallbacks(sleepRunnable)
        val cleanNumber = callerNumber.replace(Regex("-(mob-webrtc|webrtc|sip)$"), "")
        val cleanName = if (callerName == callerNumber) cleanNumber else callerName.replace(Regex("-(mob-webrtc|webrtc|sip)$"), "")

        // Explicitly wake up screen if phone is asleep / screen is off
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val screenWakeLock = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "aipbx:incoming_call_wakeup"
            )
            screenWakeLock?.acquire(20000) // 20s screen on
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire screen wake lock", e)
        }

        startRinging()
        showIncomingCallNotification(cleanName, cleanNumber)

        // Launch full-screen incoming call UI safely (fallback to notification if background restricted)
        try {
            val incomingIntent = Intent(this, IncomingCallActivity::class.java).apply {
                putExtra(IncomingCallActivity.EXTRA_CALLER_NAME, cleanName)
                putExtra(IncomingCallActivity.EXTRA_CALLER_NUMBER, cleanNumber)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(incomingIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Direct background startActivity failed, fullScreenIntent notification handles it", e)
        }

        listeners.forEach { it.onIncomingCall(cleanName, cleanNumber) }
    }

    // --- Ringing & Audio ---

    private fun startRinging() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val ringerMode = audioManager.ringerMode

            // 1. Silent mode: with the phone on silent there must be neither sound nor vibration
            if (ringerMode == AudioManager.RINGER_MODE_SILENT) {
                Log.d(TAG, "Ringer mode is SILENT; skipping ringtone and vibration")
                return
            }

            // 2. Vibration check: always vibrate in vibrate mode, follow the system setting in normal mode
            val shouldVibrate = when (ringerMode) {
                AudioManager.RINGER_MODE_VIBRATE -> true
                AudioManager.RINGER_MODE_NORMAL -> {
                    try {
                        Settings.System.getInt(contentResolver, "vibrate_when_ringing", 1) != 0
                    } catch (e: Exception) {
                        true
                    }
                }
                else -> false
            }

            if (shouldVibrate) {
                val pattern = longArrayOf(0, 1000, 1000)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(
                        VibrationEffect.createWaveform(pattern, 0),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(pattern, 0)
                }
            }

            // 3. Ring tone check: rings only in NORMAL mode
            if (ringerMode == AudioManager.RINGER_MODE_NORMAL && ringtone == null && mediaPlayer == null) {
                // Priority: the system ring tone the user picked in the phone settings
                val ringtoneUri = try {
                    RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                } catch (e: Exception) {
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                }

                var playedWithRingtone = false
                if (ringtoneUri != null) {
                    try {
                        val r = RingtoneManager.getRingtone(this, ringtoneUri)
                        if (r != null) {
                            r.audioAttributes = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                r.isLooping = true
                            }
                            r.play()
                            ringtone = r
                            playedWithRingtone = true
                            Log.d(TAG, "Playing default system ringtone via Ringtone API")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Ringtone API failed, falling back to MediaPlayer", e)
                    }
                }

                // Fallback: MediaPlayer with prepareAsync() so the main thread never blocks on media IPC.
                if (!playedWithRingtone) {
                    val mp = MediaPlayer()
                    mediaPlayer = mp
                    try {
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        val afd = resources.openRawResourceFd(R.raw.ringtone)
                        if (afd != null) {
                            afd.use { mp.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                        } else {
                            mp.setDataSource(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                        }
                        mp.isLooping = true
                        mp.setOnPreparedListener { ready ->
                            if (mediaPlayer === ready) {
                                runCatching { ready.start() }
                            } else {
                                runCatching { ready.release() }
                            }
                        }
                        mp.setOnErrorListener { failed, _, _ ->
                            if (mediaPlayer === failed) mediaPlayer = null
                            runCatching { failed.release() }
                            true
                        }
                        mp.prepareAsync()
                        Log.d(TAG, "Preparing ringtone asynchronously via MediaPlayer fallback")
                    } catch (e: Exception) {
                        if (mediaPlayer === mp) mediaPlayer = null
                        runCatching { mp.release() }
                        Log.w(TAG, "MediaPlayer ringtone fallback failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting ringtone", e)
        }
    }

    fun stopRinging() {
        try {
            ringtone?.stop()
            ringtone = null
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
            vibrator?.cancel()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping ringtone", e)
        }
    }

    // --- Notifications ---

    private fun buildServiceNotification(
        status: ConnectionStatus = engine.currentConnectionStatus,
        callStatus: CallStatus = engine.currentCallStatus
    ): Notification {
        val ext = prefs.extension ?: "--"
        val activeNumber = engine.activeCallerNumber.ifEmpty { engine.activeCallerName }

        val title: String
        val content: String
        val targetIntent: Intent

        when (callStatus) {
            CallStatus.CONNECTING, CallStatus.RINGING_OUTGOING -> {
                title = getString(R.string.notif_call_calling_title)
                content = getString(R.string.notif_call_calling_desc, activeNumber)
                targetIntent = Intent(this, CallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            CallStatus.ACTIVE -> {
                title = getString(R.string.notif_call_active_title)
                content = getString(R.string.notif_call_active_desc, activeNumber)
                targetIntent = Intent(this, CallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            CallStatus.ON_HOLD -> {
                title = getString(R.string.notif_call_on_hold_title)
                content = getString(R.string.notif_call_on_hold_desc, activeNumber)
                targetIntent = Intent(this, CallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            CallStatus.RINGING_INCOMING -> {
                title = getString(R.string.notif_call_incoming_title)
                content = getString(R.string.notif_call_incoming_desc, activeNumber)
                targetIntent = Intent(this, IncomingCallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            else -> {
                // Short on purpose: "AiPBX · 1000 ✅" — the mark says whether calls can come in.
                val mark = when (status) {
                    ConnectionStatus.CONNECTED -> "✅"
                    ConnectionStatus.CONNECTING -> "\uD83D\uDFE1" // yellow circle
                    ConnectionStatus.DISCONNECTED -> "\uD83D\uDD34" // red circle
                }
                title = "${getString(R.string.app_name)} · $ext $mark"
                content = ""
                targetIntent = Intent(this, DialerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
        }

        val pendingOpen = PendingIntent.getActivity(
            this, 0, targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isCallActive = callStatus == CallStatus.ACTIVE || callStatus == CallStatus.CONNECTING ||
                callStatus == CallStatus.RINGING_OUTGOING || callStatus == CallStatus.ON_HOLD

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_SERVICE)
            .setContentTitle(title)
            .setContentText(content.ifEmpty { null })
            .setSmallIcon(R.drawable.ic_stat_aipbx)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .setCategory(if (isCallActive) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_SERVICE)
            // Accent of the icon: AiPBX brand blue while connected, amber while connecting, red when cut off.
            .setColor(when {
                isCallActive || status == ConnectionStatus.CONNECTED -> 0xFF0284C7.toInt()
                status == ConnectionStatus.CONNECTING -> 0xFFD97706.toInt()
                else -> 0xFFDC2626.toInt()
            })

        if (isCallActive) {
            val declineIntent = Intent(this, PbxForegroundService::class.java).apply {
                action = ACTION_DECLINE
            }
            val pendingDecline = PendingIntent.getService(
                this, 3, declineIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_call_end, getString(R.string.action_hangup), pendingDecline)
        }

        return builder.build()
    }

    private fun updateServiceNotification(
        status: ConnectionStatus = engine.currentConnectionStatus,
        callStatus: CallStatus = engine.currentCallStatus
    ) {
        // Exclude RINGING_INCOMING from FOREGROUND_SERVICE_TYPE_MICROPHONE: Android 14+ forbids upgrading
        // a background FGS to microphone before user accepts or without RECORD_AUDIO granted.
        val hasMicGrant = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val needsMicFgs = hasMicGrant && (
            callStatus == CallStatus.ACTIVE ||
            callStatus == CallStatus.CONNECTING ||
            callStatus == CallStatus.RINGING_OUTGOING ||
            callStatus == CallStatus.ON_HOLD
        )
        if (needsMicFgs || callStatus == CallStatus.RINGING_INCOMING) {
            runCatching { wakeLock?.acquire(WAKE_LOCK_WINDOW_MS) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val fgsType = if (needsMicFgs) {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID_SERVICE, buildServiceNotification(status, callStatus), fgsType)
                return
            } catch (e: Exception) {
                Log.e(TAG, "Could not update startForeground with new type", e)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (needsMicFgs) {
                    startForeground(
                        NOTIFICATION_ID_SERVICE,
                        buildServiceNotification(status, callStatus),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                    return
                }
            } catch (e: Exception) {
                Log.e(TAG, "Could not update startForeground with microphone type", e)
            }
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID_SERVICE, buildServiceNotification(status, callStatus))
    }

    private fun showIncomingCallNotification(callerName: String, callerNumber: String) {
        val fullScreenIntent = Intent(this, IncomingCallActivity::class.java).apply {
            putExtra(IncomingCallActivity.EXTRA_CALLER_NAME, callerName)
            putExtra(IncomingCallActivity.EXTRA_CALLER_NUMBER, callerNumber)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPending = PendingIntent.getActivity(
            this, 1, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Answer action
        val answerIntent = Intent(this, PbxForegroundService::class.java).apply {
            action = ACTION_ANSWER
        }
        val pendingAnswer = PendingIntent.getService(
            this, 2, answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Decline action
        val declineIntent = Intent(this, PbxForegroundService::class.java).apply {
            action = ACTION_DECLINE
        }
        val pendingDecline = PendingIntent.getService(
            this, 3, declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val effectiveName = callerName.takeIf { it.isNotBlank() } ?: callerNumber.takeIf { it.isNotBlank() } ?: getString(R.string.vm_unknown_caller)
        val effectiveNumber = if (callerNumber.isNotBlank() && callerNumber != effectiveName) callerNumber else ""
        val publicVersion = NotificationCompat.Builder(this, CHANNEL_ID_CALLS)
            .setContentTitle(getString(R.string.incoming_call_title))
            .setContentText(getString(R.string.call_from_pbx))
            .setSmallIcon(R.drawable.ic_stat_aipbx)
            .setColor(0xFF0284C7.toInt())
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID_CALLS)
            .setContentTitle(getString(R.string.notif_incoming_call_title, effectiveName))
            .setContentText(if (effectiveNumber.isNotEmpty()) getString(R.string.notif_incoming_call_desc, effectiveNumber) else getString(R.string.call_from_pbx))
            .setSmallIcon(R.drawable.ic_stat_aipbx)
            .setColor(0xFF0284C7.toInt())
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(fullScreenPending, true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .setOngoing(true)
            .addAction(R.drawable.ic_call_end, getString(R.string.action_decline), pendingDecline)
            .addAction(R.drawable.ic_phone, getString(R.string.action_answer), pendingAnswer)
        // A video call gets a third button; "Answer" stays audio only (#83).
        if (engine.incomingHasVideo) {
            val pendingVideo = PendingIntent.getService(
                this, 4, Intent(this, PbxForegroundService::class.java).apply { action = ACTION_ANSWER_VIDEO },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_videocam, getString(R.string.btn_answer_video), pendingVideo)
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID_CALL, builder.build())
    }

    fun cancelIncomingCallNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID_CALL)
    }

    // --- Chat Notifications ---

    override fun onVoicemail(caller: String, durationSec: Int, newCount: Int, text: String) {
        VoicemailNotifications.show(this, caller, durationSec, newCount, text)
    }

    override fun onExternalMessage(channel: String, threadId: String, title: String, text: String) {
        val key = ChatKeys.canonicalExternalKey(channel, threadId)
        if (ChatKeys.activeExternalThreadKey == key) {
            return
        }
        val displayTitle = title.ifBlank { channel.replaceFirstChar { it.uppercase() } }
        val body = text.ifBlank { L10n.str(R.string.chat_preview_new_message) }
        ChatNotifications.showExternal(this, channel, threadId, displayTitle, body)
    }

    override fun onNewMessage(message: ChatMessage) {
        val myExt = prefs.extension ?: ""
        // Do not post a notification for messages we sent ourselves
        if (message.senderExt.isNotEmpty() && message.senderExt == myExt) {
            return
        }
        // Do not post a notification while the user is on that chat screen (they see it live)
        if (ChatKeys.activeConversationId == message.conversationId) {
            return
        }

        showChatMessageNotification(message)
    }

    private fun showChatMessageNotification(message: ChatMessage) {
        if (message.systemEvent == "app_notice") {
            val meta = runCatching {
                message.systemMeta?.takeIf { it.isNotBlank() }?.let { org.json.JSONObject(it) }
            }.getOrNull()
            val appSlug = meta?.optString("app")?.trim().orEmpty()
            val focus = meta?.optString("focus")?.trim().orEmpty()
            val isMobileInbox = meta?.optString("mobile_inbox") == "1"
            val title = message.senderName?.takeIf { it.isNotBlank() } ?: appSlug.ifEmpty { getString(R.string.app_name) }
            val body = message.message?.takeIf { it.isNotBlank() } ?: L10n.str(R.string.chat_preview_new_message)
            if (isMobileInbox && appSlug.isNotEmpty() && focus.isNotEmpty()) {
                val key = ChatKeys.canonicalExternalKey(appSlug, focus)
                if (ChatKeys.activeExternalThreadKey == key) {
                    return
                }
                ChatNotifications.showExternal(this, appSlug, focus, title, body)
                return
            }
            ChatNotifications.show(
                this, title, body, message.conversationId,
                message.senderExt, title, isGroup = true, allowReply = false
            )
            return
        }

        if (message.systemEvent == "call_started") {
            val callMeta = com.mhrgl.aipbx.model.parseChatCallMeta(message.systemMeta)
            val isVideo = callMeta?.video == true
            val callLabel = L10n.str(if (isVideo) R.string.ui_video_call else R.string.ui_call)
            val senderLabel = message.senderName?.takeIf { it.isNotBlank() } ?: message.senderExt
            val body = message.message?.takeIf { it.isNotBlank() }
                ?: if (senderLabel.isNotBlank()) "$senderLabel: $callLabel" else callLabel
            ChatNotifications.show(
                context = this,
                title = callLabel,
                body = body,
                convId = message.conversationId,
                targetExt = "",
                targetName = callLabel,
                isGroup = true,
                allowReply = false,
                callId = callMeta?.callId ?: 0L,
                callVideo = isVideo
            )
            return
        }

        if (message.msgType == "system") {
            return
        }

        val title = if (!message.senderName.isNullOrEmpty() && message.senderName != message.senderExt) {
            "${message.senderName} (#${message.senderExt})"
        } else {
            L10n.str(R.string.chat_sender_extension, message.senderExt)
        }

        val body = when (message.msgType) {
            "image" -> L10n.str(R.string.chat_preview_photo)
            "file" -> L10n.str(R.string.chat_preview_file, message.fileName ?: L10n.str(R.string.chat_preview_document))
            "audio" -> L10n.str(R.string.chat_preview_audio)
            "video" -> "🎥 Video"
            else -> if (!message.message.isNullOrEmpty()) message.message else L10n.str(R.string.chat_preview_new_message)
        }

        ChatNotifications.show(this, title, body, message.conversationId, message.senderExt, message.senderName, isGroup = false)
    }

    // Android 15+ (API 35+) Foreground Service Timeout Handler (M19)
    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagnosticLogStore.w(TAG, "Foreground service timeout reached (fgsType=$fgsType); stopping safely.")
        stoppedByTimeout = true
        stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (prefs.isLoggedIn && !isPushWakeModeActive()) {
            DiagnosticLogStore.w(TAG, "onTaskRemoved: scheduling resurrection in 3s")
            // If the user swiped the app away from recents, revive the service within 3 s
            ResurrectionReceiver.schedule(this, 3000L)
        } else if (isPushWakeModeActive()) {
            DiagnosticLogStore.i(TAG, "onTaskRemoved in Push-to-Wake mode; waiting for FCM")
            ResurrectionReceiver.cancel(this)
            scheduleBackgroundSleepIfNeeded()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeInstance === this) {
            activeInstance = null
        }
        isServiceRunning = false
        sleepHandler.removeCallbacks(sleepRunnable)
        if (prefs.isLoggedIn && !stoppingForPushSleep && !stoppedByTimeout && !isPushWakeModeActive()) {
            DiagnosticLogStore.w(TAG, "PbxForegroundService destroyed while logged in; scheduling resurrection in 5s")
            ResurrectionReceiver.schedule(this, 5000L)
        } else {
            DiagnosticLogStore.i(TAG, "PbxForegroundService destroyed (stoppingForPushSleep=$stoppingForPushSleep, stoppedByTimeout=$stoppedByTimeout)")
            ResurrectionReceiver.cancel(this)
        }
        FcmHelper.removeStatusListener(fcmStatusListener)
        ChatWebSocketManager.instance.removeListener(this)
        serviceScope.cancel()
        watchdogHandler.removeCallbacks(watchdogRunnable)
        reconnectHandler.removeCallbacks(reconnectRunnable)
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
            // Ignored
        }
        stopRinging()
        cancelIncomingCallNotification()
        engine.destroy()

        // engine.destroy() closes the SIP socket asynchronously. If the CPU slept first, the PBX would
        // keep the dead contact, ring it and send no push; so let the lock expire just after.
        runCatching { wakeLock?.acquire(TEARDOWN_WAKE_LOCK_MS) }
        wifiLock?.let { if (it.isHeld) it.release() }
        Log.d(TAG, "PbxForegroundService destroyed")
    }

    companion object {
        const val TAG = "PbxService"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        private var activeInstance: PbxForegroundService? = null

        fun onAppForegroundChanged(inForeground: Boolean) {
            val svc = activeInstance ?: return
            svc.sleepHandler.post { svc.handleForegroundChanged(inForeground) }
        }

        fun onBackgroundModeChanged() {
            val svc = activeInstance ?: return
            svc.sleepHandler.post { svc.handleBackgroundModeChanged() }
        }

        const val WATCHDOG_INTERVAL_MS = 120_000L // 2 minutes (M1, M2 keepalive & recovery)
        /** Not registered for longer than this while CONNECTING: the watchdog connects again. */
        const val CONNECTING_TIMEOUT_MS = 45_000L
        /** A forced REGISTER that has not been answered by then counts as a stuck engine. */
        const val REGISTER_ANSWER_TIMEOUT_MS = 20_000L
        /** Keeps the CPU awake in onDestroy until the SIP socket is closed. */
        const val TEARDOWN_WAKE_LOCK_MS = 3_000L
        const val INITIAL_RECONNECT_DELAY_MS = 3000L // exponential backoff initial delay (M28)
        const val MAX_RECONNECT_DELAY_MS = 60_000L // exponential backoff ceiling (1 minute) (M28)

        const val CHANNEL_ID_SERVICE = "ai_pbx_service_channel"
        const val CHANNEL_ID_CALLS = "ai_pbx_calls_channel"
        const val CHANNEL_ID_CHAT = "ai_pbx_chat_channel"

        const val NOTIFICATION_ID_SERVICE = 1001
        const val NOTIFICATION_ID_CALL = 1002

        const val ACTION_ANSWER = "com.mhrgl.aipbx.ACTION_ANSWER"
        const val ACTION_ANSWER_VIDEO = "com.mhrgl.aipbx.ACTION_ANSWER_VIDEO"
        const val ACTION_DECLINE = "com.mhrgl.aipbx.ACTION_DECLINE"
        const val ACTION_RECONNECT = "com.mhrgl.aipbx.ACTION_RECONNECT"
        const val ACTION_RELOAD_ACCOUNT = "com.mhrgl.aipbx.ACTION_RELOAD_ACCOUNT"
        const val ACTION_FCM_WAKE = "com.mhrgl.aipbx.ACTION_FCM_WAKE"
        const val ACTION_WATCHDOG = "com.mhrgl.aipbx.ACTION_WATCHDOG"
        private const val WAKE_LOCK_WINDOW_MS = 10 * 60 * 1000L

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val serviceChannel = NotificationChannel(
                CHANNEL_ID_SERVICE,
                context.getString(R.string.notif_channel_service),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = L10n.str(R.string.notif_channel_service_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(serviceChannel)

            val callChannel = NotificationChannel(
                CHANNEL_ID_CALLS,
                context.getString(R.string.notif_channel_calls),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = L10n.str(R.string.notif_channel_calls_desc)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(callChannel)

            val chatChannel = NotificationChannel(
                CHANNEL_ID_CHAT,
                context.getString(R.string.notif_channel_chat),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = L10n.str(R.string.notif_channel_chat_desc)
                enableVibration(true)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(chatChannel)
        }

        fun start(context: Context) {
            if (isServiceRunning) return
            val intent = Intent(context, PbxForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                DiagnosticLogStore.w(TAG, "Cannot start PbxForegroundService from current context", e)
            }
        }

        fun startWithAction(context: Context, action: String): Boolean {
            val intent = Intent(context, PbxForegroundService::class.java).apply {
                this.action = action
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                DiagnosticLogStore.w(TAG, "Cannot start PbxForegroundService with action $action", e)
                false
            }
        }
    }
}
