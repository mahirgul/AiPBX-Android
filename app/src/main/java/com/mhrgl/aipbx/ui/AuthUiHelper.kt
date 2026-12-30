package com.mhrgl.aipbx.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanOptions
import com.mhrgl.aipbx.BuildConfig
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.ChatWebSocketManager
import com.mhrgl.aipbx.data.parseQrServerHost
import com.mhrgl.aipbx.model.LoginResponse
import com.mhrgl.aipbx.service.FcmHelper
import com.mhrgl.aipbx.service.PbxForegroundService
import com.mhrgl.aipbx.service.SessionExpiry
import com.mhrgl.aipbx.util.BatteryPrompt
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Shared UI-layer helper for pre-authentication screens ([ServerSetupActivity], [LoginActivity]).
 * Keeps QR login, server-spoofing confirmation dialogs, and post-login session startup in one place
 * while preserving a strictly lower-triangular dependency graph (`ui/` -> `service/`, `data/`, `util/`).
 */
internal object AuthUiHelper {

    data class QrLoginPayload(val serverUrl: String, val qrToken: String)

    fun formatVersionLabel(activity: BaseActivity): String {
        val pInfo = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val vName = pInfo?.versionName ?: BuildConfig.VERSION_NAME
        val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pInfo?.longVersionCode ?: BuildConfig.VERSION_CODE.toLong()
        } else {
            @Suppress("DEPRECATION")
            (pInfo?.versionCode?.toLong() ?: BuildConfig.VERSION_CODE.toLong())
        }
        return activity.getString(R.string.app_version_short, vName, vCode.toString())
    }

    fun buildQrScanOptions(activity: BaseActivity, @StringRes promptResId: Int): ScanOptions =
        ScanOptions().apply {
            setCaptureActivity(QrCaptureActivity::class.java)
            setPrompt(activity.getString(promptResId))
            setBeepEnabled(true)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        }

    fun parseQrLoginPayload(
        activity: BaseActivity,
        qrData: String,
        onError: (String) -> Unit
    ): QrLoginPayload? {
        return try {
            val json = JSONObject(qrData)
            if (json.optString("type") != "aipbx_qr_login") {
                onError(activity.getString(R.string.err_qr_invalid))
                return null
            }
            val serverUrl = json.optString("server").trim().trimEnd('/')
            val qrToken = json.optString("qr_token")
            if (parseQrServerHost(serverUrl) == null || qrToken.isEmpty()) {
                onError(activity.getString(R.string.err_qr_missing_params))
                return null
            }
            QrLoginPayload(serverUrl, qrToken)
        } catch (e: Exception) {
            onError(activity.getString(R.string.err_qr_decode, e.message))
            null
        }
    }

    /**
     * Confirmation before signing in to a server through a link or QR code.
     * Displays the canonical host (plus any non-root path) so a crafted link cannot silently
     * redirect credentials or hijack an active extension session.
     */
    fun confirmServerThen(
        activity: BaseActivity,
        prefs: AppPreferences,
        serverUrl: String,
        onError: (String) -> Unit,
        onConfirmed: (replaceSession: Boolean) -> Unit
    ) {
        val host = parseQrServerHost(serverUrl)
        if (host == null) {
            onError(activity.getString(R.string.err_qr_missing_params))
            return
        }
        val parsed = runCatching { Uri.parse(serverUrl) }.getOrNull()
        val displayTarget = buildString {
            append(host)
            val p = parsed?.encodedPath?.trimEnd('/').orEmpty()
            if (p.isNotEmpty()) append(p)
        }
        val loggedIn = prefs.isLoggedIn
        val message = StringBuilder(activity.getString(R.string.confirm_server_login, displayTarget))
        if (loggedIn) {
            message.append("\n\n")
                .append(activity.getString(R.string.confirm_server_replace_session, prefs.extension ?: ""))
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.mobile_login_title))
            .setMessage(message.toString())
            .setCancelable(false)
            .setPositiveButton(activity.getString(R.string.btn_login)) { _, _ ->
                onConfirmed(loggedIn)
            }
            .setNegativeButton(activity.getString(R.string.btn_cancel)) { _, _ ->
                if (loggedIn) {
                    activity.startActivity(Intent(activity, DialerActivity::class.java))
                    activity.finish()
                }
            }
            .show()
    }

    /**
     * Executes QR / one-time-token login. When [replaceSession] is true, the existing session is
     * signed out only AFTER the new sign-in succeeds so a failed attempt preserves the user's session.
     */
    fun performQrLogin(
        activity: BaseActivity,
        prefs: AppPreferences,
        apiClient: ApiClient,
        serverUrl: String,
        qrToken: String,
        replaceSession: Boolean = false,
        setLoading: (Boolean) -> Unit,
        onServerUpdated: ((String) -> Unit)? = null,
        onError: (String) -> Unit
    ) {
        setLoading(true)
        activity.lifecycleScope.launch {
            val result = apiClient.qrLogin(serverUrl, qrToken)
            setLoading(false)
            result.onSuccess { response ->
                if (replaceSession) {
                    signOutCurrentSession(activity, prefs)
                }
                prefs.serverUrl = serverUrl
                onServerUpdated?.invoke(serverUrl)
                completeLoginSession(activity, prefs, response)
            }.onFailure { error ->
                onError(error.localizedMessage ?: activity.getString(R.string.err_qr_login))
            }
        }
    }

    private fun signOutCurrentSession(activity: BaseActivity, prefs: AppPreferences) {
        FcmHelper.unregisterTokenFromServer(activity)
        prefs.clearAuth()
        ChatWebSocketManager.instance.disconnect()
        SessionExpiry.clearSensitiveCaches(activity)
    }

    fun completeLoginSession(
        activity: BaseActivity,
        prefs: AppPreferences,
        response: LoginResponse
    ) {
        prefs.saveLogin(response)
        FcmHelper.initIfConfigured(activity, response.pushConfig)
        BatteryPrompt.askOnce(activity)

        if (PbxForegroundService.isServiceRunning) {
            PbxForegroundService.startWithAction(activity, PbxForegroundService.ACTION_RELOAD_ACCOUNT)
        } else {
            PbxForegroundService.start(activity)
        }

        activity.startActivity(Intent(activity, DialerActivity::class.java))
        activity.finish()
    }
}
