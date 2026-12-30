package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.model.CallStatus

/**
 * Pure policy governing Always-Connected vs. Battery-Friendly (FCM Push-to-Wake) background mode.
 *
 * - Default user preference is [stayConnectedPref] = true (instant ringing, persistent notification).
 * - Battery-friendly Push-to-Wake activates ONLY when the user opts out of [stayConnectedPref]
 *   AND the server has FCM enabled AND this device holds a valid FCM registration token.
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

    fun shouldUsePushWakeMode(
        stayConnectedPref: Boolean,
        fcmConfigured: Boolean,
        hasValidFcmToken: Boolean
    ): Boolean = !stayConnectedPref && isPushWakeAvailable(fcmConfigured, hasValidFcmToken)

    fun isPushWakeAvailable(prefs: AppPreferences): Boolean =
        isPushWakeAvailable(
            fcmConfigured = FcmHelper.isFcmConfigured(prefs.pushConfig),
            hasValidFcmToken = FcmHelper.hasValidToken(prefs.fcmToken)
        )

    fun shouldUsePushWakeMode(prefs: AppPreferences): Boolean =
        shouldUsePushWakeMode(
            stayConnectedPref = prefs.stayConnected,
            fcmConfigured = FcmHelper.isFcmConfigured(prefs.pushConfig),
            hasValidFcmToken = FcmHelper.hasValidToken(prefs.fcmToken)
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
