package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.model.CallStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundModePolicyTest {

    @Test
    fun pushWakeRequiresBothServerFcmAndValidDeviceToken() {
        assertFalse(BackgroundModePolicy.isPushWakeAvailable(fcmConfigured = false, hasValidFcmToken = false))
        assertFalse(BackgroundModePolicy.isPushWakeAvailable(fcmConfigured = true, hasValidFcmToken = false))
        assertFalse(BackgroundModePolicy.isPushWakeAvailable(fcmConfigured = false, hasValidFcmToken = true))
        assertTrue(BackgroundModePolicy.isPushWakeAvailable(fcmConfigured = true, hasValidFcmToken = true))
    }

    @Test
    fun pushWakeActivatesOnlyWhenUserOptsOutAndFcmIsReady() {
        // Default stayConnected = true always keeps service alive.
        assertFalse(BackgroundModePolicy.shouldUsePushWakeMode(stayConnectedPref = true, fcmConfigured = true, hasValidFcmToken = true))
        // User opted into battery-friendly mode, but FCM is missing -> safe fallback to always-connected.
        assertFalse(BackgroundModePolicy.shouldUsePushWakeMode(stayConnectedPref = false, fcmConfigured = false, hasValidFcmToken = true))
        assertFalse(BackgroundModePolicy.shouldUsePushWakeMode(stayConnectedPref = false, fcmConfigured = true, hasValidFcmToken = false))
        // User opted into battery-friendly mode AND FCM is ready -> Push-to-Wake active.
        assertTrue(BackgroundModePolicy.shouldUsePushWakeMode(stayConnectedPref = false, fcmConfigured = true, hasValidFcmToken = true))
    }

    @Test
    fun autoStartInBackgroundSuppressedDuringPushWake() {
        assertFalse(BackgroundModePolicy.shouldAutoStartServiceInBackground(isLoggedIn = false, pushWakeActive = false))
        assertFalse(BackgroundModePolicy.shouldAutoStartServiceInBackground(isLoggedIn = false, pushWakeActive = true))
        assertTrue(BackgroundModePolicy.shouldAutoStartServiceInBackground(isLoggedIn = true, pushWakeActive = false))
        assertFalse(BackgroundModePolicy.shouldAutoStartServiceInBackground(isLoggedIn = true, pushWakeActive = true))
    }

    @Test
    fun canSleepGuardsForegroundCallsAndFcmWakeWindow() {
        val now = 100_000L
        // Cannot sleep in Always-Connected mode.
        assertFalse(BackgroundModePolicy.canSleepNow(pushWakeActive = false, inForeground = false, callStatus = CallStatus.IDLE, nowElapsedMs = now, fcmWakeUntilMs = 0L))
        // Cannot sleep while app UI is visible.
        assertFalse(BackgroundModePolicy.canSleepNow(pushWakeActive = true, inForeground = true, callStatus = CallStatus.IDLE, nowElapsedMs = now, fcmWakeUntilMs = 0L))
        // Cannot sleep during any active/ringing/connecting/held call.
        for (busy in listOf(CallStatus.CONNECTING, CallStatus.RINGING_INCOMING, CallStatus.RINGING_OUTGOING, CallStatus.ACTIVE, CallStatus.ON_HOLD)) {
            assertFalse("Must not sleep during $busy", BackgroundModePolicy.canSleepNow(true, false, busy, now, 0L))
        }
        // Cannot sleep while FCM wake window is still open.
        assertFalse(BackgroundModePolicy.canSleepNow(true, false, CallStatus.IDLE, now, now + 10_000L))
        // Allowed to sleep in background once idle/ended and wake window elapsed.
        assertTrue(BackgroundModePolicy.canSleepNow(true, false, CallStatus.IDLE, now, now))
        assertTrue(BackgroundModePolicy.canSleepNow(true, false, CallStatus.ENDED, now, 0L))
    }

    @Test
    fun nextSleepCheckDelayRespectsRemainingWakeWindow() {
        assertEquals(
            BackgroundModePolicy.IDLE_SLEEP_DELAY_MS,
            BackgroundModePolicy.nextSleepCheckDelayMs(nowElapsedMs = 50_000L, fcmWakeUntilMs = 0L)
        )
        assertEquals(
            BackgroundModePolicy.IDLE_SLEEP_DELAY_MS,
            BackgroundModePolicy.nextSleepCheckDelayMs(nowElapsedMs = 50_000L, fcmWakeUntilMs = 40_000L)
        )
        assertEquals(
            30_000L,
            BackgroundModePolicy.nextSleepCheckDelayMs(nowElapsedMs = 50_000L, fcmWakeUntilMs = 80_000L)
        )
    }
}
