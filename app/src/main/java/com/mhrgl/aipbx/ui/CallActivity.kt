package com.mhrgl.aipbx.ui

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.text.InputType
import android.util.Log
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.databinding.ActivityCallBinding
import com.mhrgl.aipbx.engine.SipEngineListener
import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ConnectionStatus
import com.mhrgl.aipbx.service.PbxForegroundService

class CallActivity : BaseActivity(), SipEngineListener {

    override val darkSystemBars = true

    private lateinit var binding: ActivityCallBinding
    private lateinit var prefs: AppPreferences
    private var pbxService: PbxForegroundService? = null
    private var isBound = false

    private var isMuted = false
    private var voice = VoiceRoute()
    private val guardHandler = Handler(Looper.getMainLooper())

    private fun pauseGuard() {
        guardHandler.removeCallbacksAndMessages(null)
        voice.pause()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun checkVoiceRoute() {
        if (!callCanRoute() || isHold || pbxService?.engine?.currentCallStatus != CallStatus.ACTIVE) return
        val current = readOutput()
        val speaker = current?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val target = findPreferredPrivateDevice()
        val now = SystemClock.elapsedRealtime()
        if (voice.activeSince == null) return
        val video = isVideoMode || pbxService?.engine?.isVideoActive == true
        val restore = voice.recover(now, speaker, target != null, manualOutput.speaker != null, video)
        if (restore) applyAudioRouting(false)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun protectActiveVoice() {
        if (!callCanRoute() || isHold || isVideoMode || pbxService?.engine?.isVideoActive == true) return
        if (!voice.activate(SystemClock.elapsedRealtime())) return
        for (delay in longArrayOf(320, 800, 1450, 1800, 2400, 3200, 4500, 5300)) {
            guardHandler.postDelayed({ checkVoiceRoute() }, delay)
        }
    }

    private var isHold = false
    private var isVideoMode = false
    /** Video call: the button rows and the caller's name are hidden to see the picture. */
    private var controlsHidden = false
    private var isCameraOn = true

    private var callSeconds = 0
    private val timerHandler = Handler(Looper.getMainLooper())
    private var timerRunnable: Runnable? = null

    private var proximityWakeLock: PowerManager.WakeLock? = null
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var toneGenerator: ToneGenerator? = null

    private var isActivityStarted = false
    private var setupRoute = SetupRoute(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
    private val manualOutput = ManualOutput()
    private val outputHandler = Handler(Looper.getMainLooper())
    private var verifyRunnable: Runnable? = null
    private var removeCommunicationListener: (() -> Unit)? = null
    private var finishRunnable: Runnable? = null

    @RequiresApi(Build.VERSION_CODES.S)
    private fun observeCommunicationDevice() {
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (!isActivityStarted || isFinishing || isDestroyed) return@OnCommunicationDeviceChangedListener
            val current = readOutput() ?: device
            val currentType = current?.type
            val activeSpeaker = currentType?.let { it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (manualOutput.observe(activeSpeaker)) {
                cancelVerifyRunnable()
            }
            if (callCanRoute()) {
                renderOutput(current)
            }
            if (voice.requestedSpeaker || manualOutput.speaker != null || isHold || isVideoMode ||
                pbxService?.engine?.isVideoActive == true
            ) return@OnCommunicationDeviceChangedListener
            val status = pbxService?.engine?.currentCallStatus
            if (status == CallStatus.ACTIVE) {
                checkVoiceRoute()
                return@OnCommunicationDeviceChangedListener
            }
            // Treat early pre-bind startup as connecting so unsolicited speaker switches
            // in the first milliseconds are still caught before AAudio opens output.
            val connecting = !isBound || status == CallStatus.CONNECTING || status == CallStatus.RINGING_OUTGOING
            if (connecting && currentType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                setupRoute.waitForPrivateRoute(voice.requestedSpeaker, true) && isRingbackPlaying
            ) {
                stopRingback()
                ringbackPending = true
            }
            if (ringbackPending && connecting && currentType != null &&
                currentType != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            ) {
                startRingback()
            }
            if (currentType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && connecting &&
                setupRoute.restoreIfNeeded(connecting, readOutput()?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            ) {
                // Re-evaluate priorities so a newly connected headset is respected.
                applyAudioRouting(false)
            }
        }
        audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)
        removeCommunicationListener = { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            Log.d("CallActivity", "Audio devices added, re-evaluating routing")
            if (callCanRoute() && !voice.requestedSpeaker && !isHold && manualOutput.speaker == null && !isVideoMode) {
                applyAudioRouting(false)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            Log.d("CallActivity", "Audio devices removed, re-evaluating routing")
            if (callCanRoute() && !voice.requestedSpeaker && !isHold && manualOutput.speaker == null && !isVideoMode) {
                applyAudioRouting(false)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as PbxForegroundService.LocalBinder
            pbxService = binder.getService()
            pbxService?.registerListener(this@CallActivity)
            isBound = true

            val engine = pbxService?.engine
            if (engine != null) {
                binding.tvCallerName.text = engine.activeCallerName.ifEmpty { getString(R.string.call_from_pbx) }
                updateCallStateUI(engine.currentCallStatus)
                if (engine.isVideoActive) enterVideoMode()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && callCanRoute()) {
                    renderOutput(readOutput())
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            pbxService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = AppPreferences.getInstance(this)

        // Edge-to-edge WindowInsets support (the controls; video stays edge to edge)
        applyEdgeToEdgeInsets(binding.callContent, consumeIme = false)

        // Keep screen on during call setup
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        // WebView is constructed with applicationContext (SipWebRtcEngine.initWebView).
        // Sharing applicationContext here keeps CallActivity and Chromium on the same
        // AudioManager client binder in AudioDeviceBroker (Android 12+).
        audioManager = applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_VOICE_CALL

        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
        } catch (e: Exception) {
            // ToneGenerator not available on this device
        }

        // Proximity sensor lock to turn off screen when at ear
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            proximityWakeLock = pm.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "AiPbxPhone:ProximityLock"
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { observeCommunicationDevice() }
        }
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)

        setupControls()
        setupDtmfKeypad()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val hadPendingFinish = finishRunnable != null
        cancelPendingFinish()
        val status = pbxService?.engine?.currentCallStatus
        if (hadPendingFinish || status == CallStatus.CONNECTING) {
            stopOutputChecks()
            setupRoute = SetupRoute(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            isMuted = false
            pauseGuard()
            voice = VoiceRoute()
            isHold = false
            ringbackPending = false
            updateButtonState(binding.ivMute, false)
            updateButtonState(binding.ivSpeaker, false)
            updateButtonState(binding.ivHold, false)
            if (isActivityStarted) requestCallAudioFocus()
        }
        pbxService?.engine?.let { engine ->
            binding.tvCallerName.text = engine.activeCallerName.ifEmpty { getString(R.string.call_from_pbx) }
            updateCallStateUI(engine.currentCallStatus)
            if (engine.isVideoActive) enterVideoMode() else if (hadPendingFinish) exitVideoMode()
        }
    }

    private var isRingbackPlaying = false
    private var ringbackPending = false

    private fun startRingback() {
        // Play local ringback only when an outgoing call received SIP 180 Ringing
        // without remote early media; never during CONNECTING, ACTIVE, or incoming calls.
        val engine = pbxService?.engine ?: return
        if (engine.currentCallStatus != CallStatus.RINGING_OUTGOING || !engine.localRingbackAllowed) {
            stopRingback()
            return
        }
        if (isRingbackPlaying) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val route = readOutput()
            if (!voice.requestedSpeaker && (route == null || route.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)) {
                // Defer only the locally generated tone while the private route is not yet active.
                ringbackPending = true
                return
            }
        }
        ringbackPending = false
        isRingbackPlaying = true
        try {
            toneGenerator?.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            Log.d("CallActivity", "Ringback tone started")
        } catch (e: Exception) {
            Log.w("CallActivity", "Could not start ringback tone", e)
        }
    }

    private fun stopRingback() {
        ringbackPending = false
        if (!isRingbackPlaying) return
        isRingbackPlaying = false
        try {
            toneGenerator?.stopTone()
            Log.d("CallActivity", "Ringback tone stopped")
        } catch (e: Exception) {
            Log.w("CallActivity", "Could not stop ringback tone", e)
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        requestCallAudioFocus()
        bindService(Intent(this, PbxForegroundService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        isActivityStarted = false
        pauseGuard()
        stopOutputChecks()
        super.onStop()
        stopRingback()
        // The engine's WebView must not stay in a window that is going away.
        if (isVideoMode) pbxService?.engine?.detachVideoView(binding.videoContainer)
        proximityWakeLock?.let { if (it.isHeld) it.release() }
        if (isBound) {
            pbxService?.unregisterListener(this)
            unbindService(serviceConnection)
            isBound = false
        }
    }

    private fun requestCallAudioFocus() {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isMicrophoneMute = false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val playbackAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(playbackAttributes)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { /* no-op */ }
                    .build()
                audioFocusRequest = focusReq
                audioManager.requestAudioFocus(focusReq)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
            }

            // The audio route is applied RIGHT AFTER audio focus is granted
            // (default is earpiece/headset, while preserving speaker across PiP/onStart).
            applyAudioRouting(voice.requestedSpeaker, atFocus = true)
        } catch (e: Exception) {
            Log.e("CallActivity", "Error requesting audio focus", e)
        }
    }

    private fun abandonCallAudioFocus() {
        try {
            stopRingback()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.e("CallActivity", "Error abandoning audio focus", e)
        }
    }

    private fun callCanRoute(): Boolean {
        if (!isActivityStarted || isFinishing || isDestroyed) return false
        val status = pbxService?.engine?.currentCallStatus ?: return true
        return status == CallStatus.CONNECTING ||
            status == CallStatus.RINGING_OUTGOING ||
            status == CallStatus.ACTIVE
    }

    private fun cancelVerifyRunnable() {
        verifyRunnable?.let { outputHandler.removeCallbacks(it) }
        verifyRunnable = null
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun scheduleVerifyOutput(ticket: Long, delayMs: Long) {
        cancelVerifyRunnable()
        val runnable = Runnable {
            verifyRunnable = null
            verifyOutput(ticket)
        }
        verifyRunnable = runnable
        outputHandler.postDelayed(runnable, delayMs)
    }

    private fun stopOutputChecks() {
        cancelVerifyRunnable()
        manualOutput.cancel()
    }

    private fun cancelPendingFinish() {
        finishRunnable?.let { timerHandler.removeCallbacks(it) }
        finishRunnable = null
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun readOutput(): AudioDeviceInfo? = runCatching {
        audioManager.communicationDevice
    }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.S)
    private fun findPreferredPrivateDevice(): AudioDeviceInfo? {
        val available = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
        // Explicit priority order (N1):
        // 1. Bluetooth headsets
        return available.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?:
        // 2. Wired / USB headsets
        available.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        } ?:
        // 3. Built-in earpiece
        available.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun renderOutput(device: AudioDeviceInfo?) {
        val type = device?.type ?: return
        val speaker = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        // Keep the button responsive while a manual switch is in flight; once settled
        // (or if verification fails), reflect Android's observed communication device.
        if (manualOutput.speaker == null) {
            voice.observe(speaker, pending = false)
            updateButtonState(binding.ivSpeaker, speaker)
        }
        setProximity(type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun verifyOutput(ticket: Long) {
        if (ticket != manualOutput.revision) return
        if (!callCanRoute()) {
            stopOutputChecks()
            return
        }
        val selected = readOutput()
        val speaker = selected?.let { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val preferredPrivate = findPreferredPrivateDevice()
        val privateAvailable = preferredPrivate != null
        val bluetoothTarget = preferredPrivate?.let {
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } == true
        val action = manualOutput.check(ticket, speaker, privateAvailable, bluetoothTarget)
        if (action == ManualOutput.Action.FAILED) voice.failed()
        renderOutput(selected)
        when (action) {
            ManualOutput.Action.WAIT_BLUETOOTH -> {
                scheduleVerifyOutput(ticket, 1500L)
            }
            ManualOutput.Action.RETRY_PRIVATE -> {
                // Never force speaker on. Re-evaluate headsets in case one was just connected.
                runCatching { audioManager.clearCommunicationDevice() }
                applyAudioRouting(false, manual = true)
                scheduleVerifyOutput(ticket, 1100L)
            }
            ManualOutput.Action.MATCH, ManualOutput.Action.FAILED -> {
                if (speaker == false && ringbackPending) startRingback()
            }
            ManualOutput.Action.IGNORE -> Unit
        }
    }

    private fun setSpeakerphone(on: Boolean) {
        setupRoute.stop()
        voice.request(on)
        updateButtonState(binding.ivSpeaker, on)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            stopOutputChecks()
            val ticket = manualOutput.begin(on)
            if (!on && isRingbackPlaying) {
                stopRingback()
                ringbackPending = true
            }
            applyAudioRouting(on, manual = true)
            scheduleVerifyOutput(ticket, 1100L)
            if (on && ringbackPending) startRingback()
        } else {
            applyAudioRouting(on)
            if (ringbackPending) startRingback()
        }
    }

    private fun applyAudioRouting(speakerOn: Boolean, atFocus: Boolean = false, manual: Boolean = false) {
        try {
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (speakerOn) {
                    val speakerDevice = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speakerDevice != null) {
                        if (manual || audioManager.communicationDevice?.id != speakerDevice.id) {
                            audioManager.setCommunicationDevice(speakerDevice)
                        }
                    } else if (audioManager.communicationDevice != null) {
                        audioManager.clearCommunicationDevice()
                    }
                } else {
                    val targetDevice = findPreferredPrivateDevice()
                    if (targetDevice != null) {
                        val pin = setupRoute.shouldPin(atFocus, targetDevice.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
                        if (manual || pin || audioManager.communicationDevice?.id != targetDevice.id) {
                            Log.d("CallActivity", "Selected communication device: type=${targetDevice.type} name=${targetDevice.productName}")
                            audioManager.setCommunicationDevice(targetDevice)
                        }
                    } else if (audioManager.communicationDevice != null) {
                        audioManager.clearCommunicationDevice()
                    }
                }
            } else {
                if (speakerOn) {
                    @Suppress("DEPRECATION")
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                    val hasBt = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    }
                    if (hasBt) {
                        try {
                            @Suppress("DEPRECATION")
                            audioManager.startBluetoothSco()
                            @Suppress("DEPRECATION")
                            audioManager.isBluetoothScoOn = true
                        } catch (e: Exception) {
                            Log.w("CallActivity", "Failed to start Bluetooth SCO", e)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallActivity", "Error applying audio route (speaker=$speakerOn)", e)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = speakerOn
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (callCanRoute()) renderOutput(readOutput())
            return
        }

        // Proximity sensor check (API < 31): the screen goes dark only on the earpiece.
        // On the speaker or a Bluetooth/wired headset the screen must stay on.
        @Suppress("DEPRECATION")
        val isUsingBuiltinEarpiece = !speakerOn && !audioManager.isBluetoothScoOn && !audioManager.isWiredHeadsetOn
        setProximity(isUsingBuiltinEarpiece)
    }

    private fun setProximity(isUsingBuiltinEarpiece: Boolean) {
        if (isUsingBuiltinEarpiece) {
            // Safety timeout: even if release() is missed on an error path, the lock must not stay forever.
            proximityWakeLock?.let { if (!it.isHeld) it.acquire(4 * 60 * 60 * 1000L) }
        } else {
            proximityWakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun setupControls() {
        // MUTE
        binding.btnMute.setOnClickListener {
            isMuted = !isMuted
            pbxService?.engine?.toggleMute(isMuted)
            updateButtonState(binding.ivMute, isMuted)
        }

        // SPEAKER
        binding.btnSpeaker.setOnClickListener {
            setSpeakerphone(!voice.displayedSpeaker)
        }

        // Video: own camera off/on (the other side sees black) and front/back camera
        binding.btnCamera.setOnClickListener {
            isCameraOn = !isCameraOn
            pbxService?.engine?.toggleCamera(isCameraOn)
            binding.ivCamera.setImageResource(if (isCameraOn) R.drawable.ic_videocam else R.drawable.ic_videocam_off)
            updateButtonState(binding.ivCamera, !isCameraOn)
        }
        binding.btnSwitchCamera.setOnClickListener {
            pbxService?.engine?.switchCamera()
        }

        // HOLD / UNHOLD
        binding.btnHold.setOnClickListener {
            isHold = !isHold
            pbxService?.engine?.toggleHold(isHold)
            if (isHold) {
                binding.tvHold.text = getString(R.string.btn_resume)
                binding.ivHold.setImageResource(R.drawable.ic_play)
                updateButtonState(binding.ivHold, true)
                binding.tvCallState.text = getString(R.string.call_on_hold)
            } else {
                binding.tvHold.text = getString(R.string.btn_hold)
                binding.ivHold.setImageResource(R.drawable.ic_pause)
                updateButtonState(binding.ivHold, false)
                binding.tvCallState.text = getString(R.string.call_ongoing)
            }
        }

        // TRANSFER
        binding.btnTransfer.setOnClickListener {
            showTransferDialog()
        }

        // OPEN KEYPAD (DTMF)
        binding.btnKeypad.setOnClickListener {
            binding.tvDtmfDigits.text = ""
            binding.layoutNormalControls.visibility = View.GONE
            binding.layoutKeypadControls.visibility = View.VISIBLE
        }

        // SHOW / HIDE THE BUTTONS (video call); tapping the picture does the same
        binding.btnToggleControls.setOnClickListener { setControlsHidden(!controlsHidden) }
        binding.callContent.setOnClickListener { if (isVideoMode) setControlsHidden(!controlsHidden) }

        // HIDE KEYPAD
        binding.btnHideKeypad.setOnClickListener {
            binding.layoutKeypadControls.visibility = View.GONE
            binding.layoutNormalControls.visibility = View.VISIBLE
        }

        // HANGUP (Normal)
        binding.btnHangup.setOnClickListener {
            endCall()
        }

        // HANGUP (From DTMF Keypad)
        binding.btnHangupDtmf.setOnClickListener {
            endCall()
        }
    }

    private fun endCall() {
        stopRingback()
        stopCallTimer()
        pbxService?.engine?.hangupCall()
        finish()
    }

    private fun setupDtmfKeypad() {
        val dtmfMap = mapOf(
            binding.btnDtmf1 to "1",
            binding.btnDtmf2 to "2",
            binding.btnDtmf3 to "3",
            binding.btnDtmf4 to "4",
            binding.btnDtmf5 to "5",
            binding.btnDtmf6 to "6",
            binding.btnDtmf7 to "7",
            binding.btnDtmf8 to "8",
            binding.btnDtmf9 to "9",
            binding.btnDtmfStar to "*",
            binding.btnDtmf0 to "0",
            binding.btnDtmfPound to "#"
        )

        dtmfMap.forEach { (view, digit) ->
            view.setOnClickListener {
                onDtmfDigitClicked(digit)
            }
        }
    }

    private fun onDtmfDigitClicked(digit: String) {
        // Visual feedback
        val current = binding.tvDtmfDigits.text.toString()
        binding.tvDtmfDigits.text = current + digit

        // Audio feedback
        playDtmfTone(digit[0])

        // WebRTC SIP DTMF transmission
        pbxService?.engine?.sendDtmf(digit)
    }

    private fun playDtmfTone(digit: Char) {
        val tone = when (digit) {
            '1' -> ToneGenerator.TONE_DTMF_1
            '2' -> ToneGenerator.TONE_DTMF_2
            '3' -> ToneGenerator.TONE_DTMF_3
            '4' -> ToneGenerator.TONE_DTMF_4
            '5' -> ToneGenerator.TONE_DTMF_5
            '6' -> ToneGenerator.TONE_DTMF_6
            '7' -> ToneGenerator.TONE_DTMF_7
            '8' -> ToneGenerator.TONE_DTMF_8
            '9' -> ToneGenerator.TONE_DTMF_9
            '0' -> ToneGenerator.TONE_DTMF_0
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> ToneGenerator.TONE_DTMF_0
        }
        try {
            toneGenerator?.startTone(tone, 120)
        } catch (e: Exception) {
            // Ignored
        }
    }

    private fun showTransferDialog() {
        val editText = EditText(this).apply {
            hint = getString(R.string.transfer_hint)
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 18f
            setPadding(40, 24, 40, 24)
        }

        val container = FrameLayout(this).apply {
            setPadding(40, 16, 40, 0)
            addView(editText)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.transfer_dialog_title)
            .setMessage(R.string.transfer_dialog_msg)
            .setView(container)
            .setPositiveButton(R.string.btn_transfer) { _, _ ->
                val target = editText.text.toString().trim()
                if (target.isNotEmpty()) {
                    val domain = prefs.domain?.ifEmpty { null } ?: try {
                        android.net.Uri.parse(prefs.serverUrl).host?.ifEmpty { null } ?: ""
                    } catch (e: Exception) { "" }
                    pbxService?.engine?.transferCall(target, domain)
                    Toast.makeText(
                        this,
                        getString(R.string.transfer_in_progress, target),
                        Toast.LENGTH_SHORT
                    ).show()
                    binding.tvCallState.text = getString(R.string.transferring_to, target)
                } else {
                    Toast.makeText(this, getString(R.string.err_enter_extension), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateButtonState(imageView: View, active: Boolean) {
        val color = if (active) {
            ContextCompat.getColor(this, R.color.primary)
        } else {
            ContextCompat.getColor(this, R.color.dialpad_letters)
        }
        imageView.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (active) ContextCompat.getColor(this, R.color.primary_dark) else 0xFF1E293B.toInt()
        )
    }

    private fun updateCallStateUI(status: CallStatus) {
        when (status) {
            CallStatus.CONNECTING -> {
                binding.tvCallState.text = getString(R.string.call_connecting)
                startRingback()
            }
            CallStatus.RINGING_OUTGOING -> {
                binding.tvCallState.text = getString(R.string.call_ringing)
                startRingback()
            }
            CallStatus.ACTIVE -> {
                cancelPendingFinish()
                setupRoute.stop()
                stopRingback()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // Let pending manual changes finish. Do not replay the output that
                    // happened to be reported by Android at the moment of answer.
                    protectActiveVoice()
                    if (voice.requestedSpeaker && manualOutput.speaker == null) applyAudioRouting(true)
                } else if (manualOutput.speaker == null) {
                    applyAudioRouting(voice.requestedSpeaker)
                }
                if (isHold) {
                    binding.tvCallState.text = getString(R.string.call_on_hold)
                } else {
                    binding.tvCallState.text = getString(R.string.call_ongoing)
                }
                startCallTimer()
            }
            CallStatus.ON_HOLD -> {
                pauseGuard()
                stopOutputChecks()
                stopRingback()
                binding.tvCallState.text = getString(R.string.call_on_hold)
            }
            CallStatus.ENDED, CallStatus.IDLE -> {
                pauseGuard()
                stopOutputChecks()
                setupRoute.stop()
                stopRingback()
                binding.tvCallState.text = getString(R.string.call_ended)
                stopCallTimer()
                if (finishRunnable == null) {
                    val runnable = Runnable {
                        finishRunnable = null
                        finish()
                    }
                    finishRunnable = runnable
                    timerHandler.postDelayed(runnable, 1000)
                }
            }
            else -> {}
        }
    }

    private fun startCallTimer() {
        if (timerRunnable != null) return
        binding.tvCallDuration.visibility = View.VISIBLE
        callSeconds = 0

        timerRunnable = object : Runnable {
            override fun run() {
                callSeconds++
                val mins = callSeconds / 60
                val secs = callSeconds % 60
                binding.tvCallDuration.text = String.format("%02d:%02d", mins, secs)
                timerHandler.postDelayed(this, 1000)
            }
        }
        timerHandler.post(timerRunnable!!)
    }

    private fun stopCallTimer() {
        timerRunnable?.let { timerHandler.removeCallbacks(it) }
        timerRunnable = null
    }

    // --- SipEngineListener ---

    override fun onConnectionStatusChanged(status: ConnectionStatus) {}

    override fun onCallStatusChanged(status: CallStatus) {
        runOnUiThread { updateCallStateUI(status) }
    }

    override fun onIncomingCall(callerName: String, callerNumber: String) {}

    override fun onVideoActiveChanged(active: Boolean) {
        runOnUiThread { if (active) enterVideoMode() else exitVideoMode() }
    }

    /** Video call: the engine's WebView fills the screen under the controls, speaker on. */
    private fun enterVideoMode() {
        val engine = pbxService?.engine ?: return
        engine.attachVideoView(binding.videoContainer)
        if (isVideoMode) return
        pauseGuard()
        isVideoMode = true
        binding.videoContainer.visibility = View.VISIBLE
        binding.root.setBackgroundColor(android.graphics.Color.BLACK)
        binding.ivCallerAvatar.visibility = View.GONE
        binding.layoutCallerInfo.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        val pad = (16 * resources.displayMetrics.density).toInt()
        binding.layoutCallerInfo.setPadding(pad, pad, pad, pad)
        binding.btnCamera.visibility = View.VISIBLE
        binding.btnSwitchCamera.visibility = View.VISIBLE
        binding.btnToggleControls.visibility = View.VISIBLE
        // Only auto-promote to loud speaker when the active private output is the built-in earpiece
        // (or no headset is connected); never override connected Bluetooth or wired headsets.
        val preferredPrivate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) findPreferredPrivateDevice() else null
        val hasExternalHeadset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            preferredPrivate != null && preferredPrivate.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn || audioManager.isWiredHeadsetOn
        }
        if (!voice.requestedSpeaker && !hasExternalHeadset) setSpeakerphone(true)
    }

    /** Hides or shows the button rows and the caller info; hang up and this toggle stay. */
    private fun setControlsHidden(hidden: Boolean) {
        controlsHidden = hidden
        val v = if (hidden) View.INVISIBLE else View.VISIBLE
        binding.rowButtons1.visibility = v
        binding.rowButtons2.visibility = v
        binding.layoutCallerInfo.visibility = v
        binding.btnToggleControls.setImageResource(if (hidden) R.drawable.ic_visibility else R.drawable.ic_visibility_off)
        binding.btnToggleControls.contentDescription =
            getString(if (hidden) R.string.btn_show_controls else R.string.btn_hide_controls)
    }

    private fun exitVideoMode() {
        if (!isVideoMode) return
        isVideoMode = false
        pbxService?.engine?.detachVideoView(binding.videoContainer)
        binding.videoContainer.visibility = View.GONE
        binding.root.setBackgroundColor(0xFF0F172A.toInt())
        binding.ivCallerAvatar.visibility = View.VISIBLE
        binding.layoutCallerInfo.gravity = android.view.Gravity.CENTER
        binding.layoutCallerInfo.setPadding(0, 0, 0, 0)
        binding.btnCamera.visibility = View.GONE
        binding.btnSwitchCamera.visibility = View.GONE
        binding.btnToggleControls.visibility = View.GONE
        setControlsHidden(false)
    }

    override fun onDestroy() {
        cancelPendingFinish()
        pauseGuard()
        stopOutputChecks()
        setupRoute.stop()
        removeCommunicationListener?.let { runCatching { it() } }
        removeCommunicationListener = null
        if (isVideoMode) pbxService?.engine?.detachVideoView(binding.videoContainer)
        super.onDestroy()
        stopRingback()
        stopCallTimer()
        toneGenerator?.release()
        toneGenerator = null
        try {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (e: Exception) {
            Log.w("CallActivity", "Error unregistering audio device callback", e)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
        }
        abandonCallAudioFocus()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val status = pbxService?.engine?.currentCallStatus
        if (status == CallStatus.ACTIVE || status == CallStatus.ON_HOLD || status == CallStatus.RINGING_OUTGOING) {
            enterPipMode()
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(1, 1))
                    .build()
                enterPictureInPictureMode(params)
            } catch (e: Exception) {
                Log.w("CallActivity", "Failed to enter Picture-in-Picture mode", e)
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            binding.layoutNormalControls.visibility = View.GONE
            binding.layoutKeypadControls.visibility = View.GONE
            val lp = binding.ivCallerAvatar.layoutParams
            lp.width = (48 * resources.displayMetrics.density).toInt()
            lp.height = (48 * resources.displayMetrics.density).toInt()
            binding.ivCallerAvatar.layoutParams = lp
        } else {
            binding.layoutNormalControls.visibility = View.VISIBLE
            val lp = binding.ivCallerAvatar.layoutParams
            lp.width = (84 * resources.displayMetrics.density).toInt()
            lp.height = (84 * resources.displayMetrics.density).toInt()
            binding.ivCallerAvatar.layoutParams = lp
        }
    }
}
