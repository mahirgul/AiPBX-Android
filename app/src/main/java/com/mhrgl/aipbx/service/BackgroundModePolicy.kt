package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.model.CallStatus

/**
 * Pure policy governing Always-Connected vs. Battery-Friendly (FCM Push-to-Wake) background mode.
 *
 * - Push-to-Wake is the default: a connection held open in the background dies with Doze and
 *   manufacturer battery managers, and the PBX keeps calling the dead contact until it expires.
 * - It activates ONLY when the server has FCM enabled AND has confirmed this device's current
 *   FCM registration token, and the user did not choose [stayConnectedPref].
 * - If FCM is disabled or unavailable (e.g. non-GMS device), the policy falls back to
 *   Always-Connected automatically so incoming calls are never silently lost.
 */
object BackgroundModePolicy {

    /** Grace period after leaving foreground or finishing a call before sleeping the FGS. */
    const val IDLE_SLEEP_DELAY_MS = 25_000L

    /** Minimum wake window after an FCM incoming_call push so Asterisk's INVITE can arrive. */
    const val FCM_WAKE_HOLD_MS = 45_000L

    fun isPushWakeAvailable(fcmConfigured: Boolean, hasValidFcmToken: Boolean): Boolean =
        fcmConfigured && hasValidFcmToken

    /** A token counts only after the server accepted it; until then no push can reach this device. */
    fun isTokenConfirmed(fcmToken: String?, serverFcmToken: String?): Boolean =
        FcmHelper.hasValidToken(fcmToken) && fcmToken?.trim() == serverFcmToken?.trim()

    fun shouldUsePushWakeMode(
        stayConnectedPref: Boolean,
        fcmConfigured: Boolean,
        hasValidFcmToken: Boolean
    ): Boolean = !stayConnectedPref && isPushWakeAvailable(fcmConfigured, hasValidFcmToken)

    fun isPushWakeAvailable(prefs: AppPreferences): Boolean =
        isPushWakeAvailable(
            fcmConfigured = FcmHelper.isFcmConfigured(prefs.pushConfig),
            hasValidFcmToken = isTokenConfirmed(prefs.fcmToken, prefs.serverFcmToken)
        )

    fun shouldUsePushWakeMode(prefs: AppPreferences): Boolean =
        shouldUsePushWakeMode(
            stayConnectedPref = prefs.stayConnected,
            fcmConfigured = FcmHelper.isFcmConfigured(prefs.pushConfig),
            hasValidFcmToken = isTokenConfirmed(prefs.fcmToken, prefs.serverFcmToken)
        )

    fun shouldAutoStartServiceInBackground(
        isLoggedIn: Boolean,
        pushWakeActive: Boolean
    ): Boolean = isLoggedIn && !pushWakeActive

    fun isCallBusy(callStatus: CallStatus): Boolean =
        callStatus != CallStatus.IDLE && callStatus != CallStatus.ENDED

    fun canSleepNow(
        pushWakeActive: Boolean,
        inForeground: Boolean,
        callStatus: CallStatus,
        nowElapsedMs: Long,
        fcmWakeUntilMs: Long
    ): Boolean {
        if (!pushWakeActive) return false
        if (inForeground) return false
        if (isCallBusy(callStatus)) return false
        if (nowElapsedMs < fcmWakeUntilMs) return false
        return true
    }

    fun nextSleepCheckDelayMs(
        nowElapsedMs: Long,
        fcmWakeUntilMs: Long
    ): Long {
        val remainingWake = fcmWakeUntilMs - nowElapsedMs
        return if (remainingWake > 0L) remainingWake else IDLE_SLEEP_DELAY_MS
    }
}
