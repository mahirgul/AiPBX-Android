package com.mhrgl.aipbx.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mhrgl.aipbx.BuildConfig
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.AuthSession
import com.mhrgl.aipbx.engine.VideoLimits
import com.mhrgl.aipbx.service.BackgroundModePolicy
import com.mhrgl.aipbx.service.FcmHelper
import com.mhrgl.aipbx.service.PbxForegroundService
import com.mhrgl.aipbx.util.AppLogManager
import com.mhrgl.aipbx.util.FullScreenCallPrompt
import com.mhrgl.aipbx.util.L10n
import com.mhrgl.aipbx.util.BatteryOptimizationHelper
import kotlinx.coroutines.launch

/** Features tab (DND, call forwarding, FCM sync, diagnostics, badges) extracted from DialerActivity. */
internal fun DialerActivity.setupFeaturesTab() {
    // 1. Version and system info
    binding.tvAppVersion.text = getString(R.string.app_version_info, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString())
    binding.tvDeviceInfo.text = getString(R.string.device_info, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT.toString())
    val serverUrl = prefs.serverUrl
    binding.tvServerVersion.text = getString(R.string.pbx_info_url, serverUrl)

    // FCM status
    updateFcmStatusUI()

    // Fetch the current version/brand info from the server with ping and show it
    if (serverUrl.isNotEmpty()) {
        lifecycleScope.launch {
            val pingRes = apiClient.ping(serverUrl)
            pingRes.onSuccess { info ->
                val brand = info.brandTitle ?: "AI PBX"
                val ver = info.version ?: "1.0"
                binding.tvServerVersion.text = getString(R.string.pbx_info_full, brand, ver, serverUrl)
            }
        }
    }

    // 2. Duration dropdown
    val timeoutAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, timeoutOptions.map { getString(R.string.seconds_short, it.toString()) })
    binding.actvNoAnswerTimeout.setAdapter(timeoutAdapter)
    binding.actvNoAnswerTimeout.setOnItemClickListener { _, _, position, _ ->
        currentNoAnswerTimeout = timeoutOptions.getOrElse(position) { 20 }
    }

    // 3. DND Switch
    binding.switchDnd.setOnCheckedChangeListener { _, isChecked ->
        if (isChecked != isDndEnabled) {
            updateFeaturesOnServer(dnd = isChecked)
        }
    }

    // 3.1 Keep '+' Prefix Switch
    binding.switchSendPlusPrefix.isChecked = prefs.sendPlusPrefix
    binding.switchSendPlusPrefix.setOnCheckedChangeListener { _, isChecked ->
        prefs.sendPlusPrefix = isChecked
    }

    // 3.2 Stay Always Connected vs. Battery-Friendly FCM Push-to-Wake Switch
    binding.switchStayConnected.setOnCheckedChangeListener { _, isChecked ->
        if (!BackgroundModePolicy.isPushWakeAvailable(prefs)) return@setOnCheckedChangeListener
        if (prefs.stayConnected != isChecked) {
            prefs.stayConnected = isChecked
            updateStayConnectedUI()
            PbxForegroundService.onBackgroundModeChanged()
        }
    }
    updateStayConnectedUI()

    // 4. Save the forwarding settings
    binding.btnSaveForward.setOnClickListener {
        val fwdAlways = binding.etForwardAlways.text?.toString()?.trim() ?: ""
        val fwdBusy = binding.etForwardBusy.text?.toString()?.trim() ?: ""
        val fwdNoAns = binding.etForwardNoAnswer.text?.toString()?.trim() ?: ""

        val timeoutStr = binding.actvNoAnswerTimeout.text?.toString()?.replace(Regex("[^0-9]"), "") ?: ""
        val timeout = timeoutStr.toIntOrNull() ?: currentNoAnswerTimeout

        updateFeaturesOnServer(
            dnd = isDndEnabled,
            forwardAlways = fwdAlways,
            forwardBusy = fwdBusy,
            forwardNoAnswer = fwdNoAns,
            noAnswerTimeout = timeout
        )
    }

    // 5. Clear the forwarding settings
    binding.btnClearForward.setOnClickListener {
        binding.etForwardAlways.setText("")
        binding.etForwardBusy.setText("")
        binding.etForwardNoAnswer.setText("")
        binding.actvNoAnswerTimeout.setText(getString(R.string.seconds_short, "20"), false)
        currentNoAnswerTimeout = 20

        updateFeaturesOnServer(
            dnd = isDndEnabled,
            forwardAlways = "",
            forwardBusy = "",
            forwardNoAnswer = "",
            noAnswerTimeout = 20
        )
    }

    binding.btnSyncDevice.setOnClickListener {
        syncDeviceToken(manual = true)
    }

    binding.btnLanguage.text = getString(R.string.language_current, L10n.displayName())
    binding.btnLanguage.setOnClickListener { L10n.showPicker(this) }
    binding.btnBatteryOptimization.setOnClickListener {
        BatteryOptimizationHelper.showBatteryDialog(this)
    }
    updateBatteryOptimizationButton()

    binding.btnFullScreenCalls.setOnClickListener {
        if (FullScreenCallPrompt.isAllowed(this)) {
            FullScreenCallPrompt.openSettings(this)
        } else {
            FullScreenCallPrompt.showExplanation(this)
        }
    }

    binding.btnPrivacyPolicy.setOnClickListener {
        try {
            val url = getString(R.string.privacy_policy_url)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (e: Exception) {
            // Browser not available
        }
    }

    binding.btnViewLogs.setOnClickListener {
        LogViewerActivity.start(this)
    }

    binding.btnDownloadShareLogs.setOnClickListener {
        lifecycleScope.launch {
            Toast.makeText(this@setupFeaturesTab, getString(R.string.msg_logs_collecting), Toast.LENGTH_SHORT).show()
            val uri = AppLogManager.exportLogsToDownloads(this@setupFeaturesTab)
            val file = AppLogManager.saveLogsToFile(this@setupFeaturesTab)
            if (uri != null) {
                Toast.makeText(this@setupFeaturesTab, getString(R.string.msg_logs_saved), Toast.LENGTH_SHORT).show()
            }
            AppLogManager.shareLogs(this@setupFeaturesTab, file)
        }
    }
}

/** Settings: live Android battery optimization status + OEM guidance trigger. */
internal fun DialerActivity.updateBatteryOptimizationButton() {
    val exempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
    val extraOem = BatteryOptimizationHelper.hasExtraOemRestrictions()
    binding.btnBatteryOptimization.text = getString(
        when {
            !exempt -> R.string.battery_status_restricted
            extraOem -> R.string.battery_status_unrestricted_oem
            else -> R.string.battery_status_unrestricted
        }
    )
    val color = ContextCompat.getColor(this, if (exempt) R.color.primary else R.color.status_disconnected)
    binding.btnBatteryOptimization.setTextColor(color)
    binding.btnBatteryOptimization.strokeColor = ColorStateList.valueOf(color)
}

/** Settings: full-screen incoming calls status (Android 14+ only, see #7). */
internal fun DialerActivity.updateFullScreenCallButton() {
    if (!FullScreenCallPrompt.isRelevant) {
        binding.btnFullScreenCalls.visibility = View.GONE
        return
    }
    val allowed = FullScreenCallPrompt.isAllowed(this)
    binding.btnFullScreenCalls.visibility = View.VISIBLE
    binding.btnFullScreenCalls.text = getString(if (allowed) R.string.full_screen_status_on else R.string.full_screen_status_off)
    val color = ContextCompat.getColor(this, if (allowed) R.color.primary else R.color.status_disconnected)
    binding.btnFullScreenCalls.setTextColor(color)
    binding.btnFullScreenCalls.strokeColor = ColorStateList.valueOf(color)
}

internal fun DialerActivity.updateFcmStatusUI() {
    if (FcmHelper.hasValidToken(prefs.fcmToken)) {
        binding.tvFcmStatus.text = getString(R.string.fcm_status_active)
        binding.tvFcmStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connected))
    } else {
        binding.tvFcmStatus.text = getString(R.string.fcm_status_local)
        binding.tvFcmStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
    }
    updateStayConnectedUI()
}

internal fun DialerActivity.updateStayConnectedUI() {
    val pushAvailable = BackgroundModePolicy.isPushWakeAvailable(prefs)
    val effectiveStayConnected = !pushAvailable || prefs.stayConnected
    binding.switchStayConnected.isEnabled = pushAvailable
    if (binding.switchStayConnected.isChecked != effectiveStayConnected) {
        binding.switchStayConnected.isChecked = effectiveStayConnected
    }
    binding.tvStayConnectedDesc.text = getString(
        when {
            !pushAvailable -> R.string.pref_stay_connected_desc_no_fcm
            prefs.stayConnected -> R.string.pref_stay_connected_desc_on
            else -> R.string.pref_stay_connected_desc_push
        }
    )
}

internal fun DialerActivity.updateHeaderBadges() {
    binding.tvDndBadge.visibility = if (isDndEnabled) View.VISIBLE else View.GONE

    val hasAnyCf = currentForwardAlways.isNotEmpty() || currentForwardBusy.isNotEmpty() || currentForwardNoAnswer.isNotEmpty()
    binding.tvCfBadge.visibility = if (hasAnyCf) View.VISIBLE else View.GONE
    binding.tvCfBadge.text = when {
        currentForwardAlways.isNotEmpty() -> getString(R.string.cf_always)
        currentForwardBusy.isNotEmpty() && currentForwardNoAnswer.isNotEmpty() -> getString(R.string.cf_busy_noanswer)
        currentForwardBusy.isNotEmpty() -> getString(R.string.cf_busy)
        currentForwardNoAnswer.isNotEmpty() -> getString(R.string.cf_noanswer)
        else -> getString(R.string.ui_cf_active)
    }
}

internal fun DialerActivity.syncFeatures() {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl

    lifecycleScope.launch {
        val result = apiClient.getFeatures(baseUrl, token)
        result.onSuccess { res ->
            val f = res.features ?: return@onSuccess
            isDndEnabled = f.dndEnabled
            currentForwardAlways = f.callForwardNumber ?: ""
            currentForwardBusy = f.cfBusyNumber ?: ""
            currentForwardNoAnswer = f.cfNoAnswerNumber ?: ""
            currentNoAnswerTimeout = f.cfNoAnswerTimeout ?: 20
            // Video calls (server 1.22+): stored for the call screens, offered in the dialogs.
            prefs.videoLimits = f.video?.takeIf { it.enabled }?.let { v ->
                val p = (v.resolution ?: "1280x720").split("x").mapNotNull { it.toIntOrNull() }
                if (p.size == 2) VideoLimits(p[0], p[1], v.fps ?: 24) else null
            }
            prefs.chatCallsEnabled = f.chatCalls
            applyVideoEnabled()
            applyExternalChannels(f.externalChannels ?: emptyList())
            if (isChatRoomOpen()) {
                updateChatRoomHeader()
                updateChatActiveCallBanner()
            }

            binding.switchDnd.isChecked = isDndEnabled
            binding.etForwardAlways.setText(currentForwardAlways)
            binding.etForwardBusy.setText(currentForwardBusy)
            binding.etForwardNoAnswer.setText(currentForwardNoAnswer)
            binding.actvNoAnswerTimeout.setText(getString(R.string.seconds_short, currentNoAnswerTimeout.toString()), false)

            updateHeaderBadges()
        }
    }
    syncAgentStatus()
}

internal fun DialerActivity.updateFeaturesOnServer(
    dnd: Boolean = isDndEnabled,
    forwardAlways: String = currentForwardAlways,
    forwardBusy: String = currentForwardBusy,
    forwardNoAnswer: String = currentForwardNoAnswer,
    noAnswerTimeout: Int = currentNoAnswerTimeout
) {
    val token = prefs.token ?: return
    val baseUrl = prefs.serverUrl

    lifecycleScope.launch {
        val result = apiClient.updateFeatures(
            baseUrl = baseUrl,
            token = token,
            dndEnabled = dnd,
            callForwardNumber = forwardAlways,
            cfBusyNumber = forwardBusy,
            cfNoAnswerNumber = forwardNoAnswer,
            cfNoAnswerTimeout = noAnswerTimeout
        )
        result.onSuccess { res ->
            val f = res.features
            isDndEnabled = f?.dndEnabled ?: dnd
            currentForwardAlways = f?.callForwardNumber ?: forwardAlways
            currentForwardBusy = f?.cfBusyNumber ?: forwardBusy
            currentForwardNoAnswer = f?.cfNoAnswerNumber ?: forwardNoAnswer
            currentNoAnswerTimeout = f?.cfNoAnswerTimeout ?: noAnswerTimeout

            binding.switchDnd.isChecked = isDndEnabled
            binding.etForwardAlways.setText(currentForwardAlways)
            binding.etForwardBusy.setText(currentForwardBusy)
            binding.etForwardNoAnswer.setText(currentForwardNoAnswer)
            binding.actvNoAnswerTimeout.setText(getString(R.string.seconds_short, currentNoAnswerTimeout.toString()), false)

            updateHeaderBadges()

            val msg = if (currentForwardAlways.isEmpty() && currentForwardBusy.isEmpty() && currentForwardNoAnswer.isEmpty()) {
                getString(R.string.msg_settings_updated_no_cf)
            } else {
                getString(R.string.msg_cf_saved)
            }
            Toast.makeText(this@updateFeaturesOnServer, msg, Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this@updateFeaturesOnServer, getString(R.string.err_setting_update, err.message), Toast.LENGTH_SHORT).show()
        }
    }
}

@Volatile
private var lastPushConfigRefreshElapsedMs: Long = 0L
private const val PUSH_CONFIG_REFRESH_INTERVAL_MS = 6 * 3600_000L

internal fun DialerActivity.syncDeviceToken(manual: Boolean = false) {
    val initialSession = prefs.sessionSnapshot() ?: return

    lifecycleScope.launch {
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val needsConfigRefresh = manual ||
            !FcmHelper.isFcmConfigured(prefs.pushConfig) ||
            lastPushConfigRefreshElapsedMs == 0L ||
            (nowElapsed - lastPushConfigRefreshElapsedMs) >= PUSH_CONFIG_REFRESH_INTERVAL_MS
        if (needsConfigRefresh) {
            // Pull fresh server config (e.g. newly enabled Push Relay / Google FCM) without requiring re-login/QR.
            if (apiClient.refreshSavedSession(initialSession)) {
                lastPushConfigRefreshElapsedMs = nowElapsed
            }
        }

        val session = prefs.sessionSnapshot() ?: return@launch
        val pushConfig = prefs.pushConfig

        if (FcmHelper.isFcmConfigured(pushConfig)) {
            // Wait for Firebase token acquisition before registering so startup does not race
            // ahead with an empty token and leave tvFcmStatus frozen on "FCM off".
            FcmHelper.initIfConfigured(
                context = this@syncDeviceToken,
                pushConfig = pushConfig,
                registerWithServer = !manual,
                onTokenResult = { acquiredToken ->
                    if (isFinishing || isDestroyed) return@initIfConfigured
                    if (FcmHelper.hasValidToken(acquiredToken)) {
                        if (manual) {
                            postDeviceRegistration(session, acquiredToken!!, showToast = true)
                        } else {
                            updateFcmStatusUI()
                        }
                    } else {
                        // Firebase unavailable (e.g. no Google Play Services): register device without FCM.
                        postDeviceRegistration(session, "", showToast = manual)
                    }
                }
            )
            return@launch
        }

        // Server does not use FCM: clear stale local Firebase state and register device only.
        FcmHelper.initIfConfigured(this@syncDeviceToken, pushConfig, registerWithServer = false)
        postDeviceRegistration(session, "", showToast = manual)
    }
}

private fun DialerActivity.postDeviceRegistration(
    session: AuthSession,
    fcmToken: String,
    showToast: Boolean
) {
    val hasRealFcm = FcmHelper.hasValidToken(fcmToken)
    val tokenToSend = if (hasRealFcm) fcmToken.trim() else ""

    lifecycleScope.launch {
        val result = apiClient.registerFcmToken(
            baseUrl = session.serverUrl,
            token = session.token,
            fcmToken = tokenToSend,
            deviceId = prefs.deviceUuid,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
        )
        if (isFinishing || isDestroyed) return@launch
        result.onSuccess {
            FcmHelper.markRegistered(session, tokenToSend)
            // The account may have changed while the request ran; the new server has not confirmed anything yet.
            if (prefs.sessionSnapshot() == session) prefs.serverFcmToken = tokenToSend
            PbxForegroundService.onBackgroundModeChanged()
            updateFcmStatusUI()
            if (hasRealFcm) {
                if (showToast) {
                    Toast.makeText(this@postDeviceRegistration, getString(R.string.msg_device_updated), Toast.LENGTH_SHORT).show()
                }
            } else {
                binding.tvFcmStatus.text = getString(R.string.fcm_status_registered_off)
                binding.tvFcmStatus.setTextColor(ContextCompat.getColor(this@postDeviceRegistration, R.color.text_secondary))
                if (showToast) {
                    Toast.makeText(this@postDeviceRegistration, getString(R.string.msg_device_sent), Toast.LENGTH_SHORT).show()
                }
            }
        }.onFailure {
            binding.tvFcmStatus.text = getString(R.string.fcm_status_sync_failed)
            binding.tvFcmStatus.setTextColor(ContextCompat.getColor(this@postDeviceRegistration, R.color.hangup_red))
            if (showToast) {
                Toast.makeText(this@postDeviceRegistration, getString(R.string.err_sync, it.message), Toast.LENGTH_SHORT).show()
            }
        }
    }
}
