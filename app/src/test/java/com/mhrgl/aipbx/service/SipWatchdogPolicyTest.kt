package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipWatchdogPolicyTest {

    private val connectingTimeout = PbxForegroundService.CONNECTING_TIMEOUT_MS
    private val answerTimeout = PbxForegroundService.REGISTER_ANSWER_TIMEOUT_MS

    @Test
    fun watchdogSkipsRedundantRefreshWhenRegistrationWasRecentlyConfirmed() {
        val action = SipWatchdogPolicy.decideAction(
            isEngineReady = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            nowElapsedMs = 130_000L,
            notRegisteredSinceMs = 0L,
            lastRegisteredMs = 100_000L, // 30s ago (< 60s cooldown)
            refreshForcedAtMs = 0L,
            connectingTimeoutMs = connectingTimeout,
            registerAnswerTimeoutMs = answerTimeout
        )
        assertEquals(SipWatchdogPolicy.WatchdogAction.SKIP_RECENT_REGISTER, action)
    }

    @Test
    fun watchdogSkipsOverlappingRefreshWhileOneIsInFlight() {
        val action = SipWatchdogPolicy.decideAction(
            isEngineReady = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            nowElapsedMs = 210_000L,
            notRegisteredSinceMs = 0L,
            lastRegisteredMs = 100_000L,
            refreshForcedAtMs = 200_000L, // 10s ago (< 20s answer timeout)
            connectingTimeoutMs = connectingTimeout,
            registerAnswerTimeoutMs = answerTimeout
        )
        assertEquals(SipWatchdogPolicy.WatchdogAction.SKIP_REFRESH_IN_FLIGHT, action)
    }

    @Test
    fun watchdogForcesRegisterAfterCooldownExpires() {
        val action = SipWatchdogPolicy.decideAction(
            isEngineReady = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            nowElapsedMs = 220_000L,
            notRegisteredSinceMs = 0L,
            lastRegisteredMs = 100_000L, // 120s ago (>= 60s cooldown)
            refreshForcedAtMs = 99_000L,
            connectingTimeoutMs = connectingTimeout,
            registerAnswerTimeoutMs = answerTimeout
        )
        assertEquals(SipWatchdogPolicy.WatchdogAction.FORCE_REGISTER, action)
    }

    @Test
    fun watchdogHandlesUnreadyDisconnectedAndStuckConnectingStates() {
        assertEquals(
            SipWatchdogPolicy.WatchdogAction.CONNECT,
            SipWatchdogPolicy.decideAction(false, ConnectionStatus.CONNECTED, 100_000L, 0L, 90_000L, 0L, connectingTimeout, answerTimeout)
        )
        assertEquals(
            SipWatchdogPolicy.WatchdogAction.CONNECT,
            SipWatchdogPolicy.decideAction(true, ConnectionStatus.DISCONNECTED, 100_000L, 50_000L, 0L, 0L, connectingTimeout, answerTimeout)
        )
        assertEquals(
            SipWatchdogPolicy.WatchdogAction.WAIT_CONNECTING,
            SipWatchdogPolicy.decideAction(true, ConnectionStatus.CONNECTING, 120_000L, 100_000L, 0L, 0L, connectingTimeout, answerTimeout)
        )
        assertEquals(
            SipWatchdogPolicy.WatchdogAction.CONNECT,
            SipWatchdogPolicy.decideAction(true, ConnectionStatus.CONNECTING, 150_000L, 100_000L, 0L, 0L, connectingTimeout, answerTimeout)
        )
    }

    @Test
    fun scheduledReconnectNeverInterruptsConnectingConnectedOrRestartingEngine() {
        assertTrue(SipWatchdogPolicy.shouldRunScheduledReconnect(true, true, ConnectionStatus.DISCONNECTED, isRestarting = false))
        assertFalse(SipWatchdogPolicy.shouldRunScheduledReconnect(true, true, ConnectionStatus.CONNECTING, isRestarting = false))
        assertFalse(SipWatchdogPolicy.shouldRunScheduledReconnect(true, true, ConnectionStatus.CONNECTED, isRestarting = false))
        assertFalse(SipWatchdogPolicy.shouldRunScheduledReconnect(true, true, ConnectionStatus.DISCONNECTED, isRestarting = true))
        assertFalse(SipWatchdogPolicy.shouldRunScheduledReconnect(true, false, ConnectionStatus.DISCONNECTED, isRestarting = false))
        assertFalse(SipWatchdogPolicy.shouldRunScheduledReconnect(false, true, ConnectionStatus.DISCONNECTED, isRestarting = false))
    }

    @Test
    fun restartOnUnansweredRegisterRespectsConfirmedRefreshAndActiveCalls() {
        // Forced at 200s, lastRegistered still at 100s -> unanswered -> restart.
        assertTrue(
            SipWatchdogPolicy.shouldRestartOnUnansweredRegister(
                isLoggedIn = true,
                isNetworkAvailable = true,
                callStatus = CallStatus.IDLE,
                connectionStatus = ConnectionStatus.CONNECTED,
                lastRegisteredMs = 100_000L,
                refreshForcedAtMs = 200_000L
            )
        )
        // Refresh confirmed at 200_150ms -> do NOT restart.
        assertFalse(
            SipWatchdogPolicy.shouldRestartOnUnansweredRegister(
                isLoggedIn = true,
                isNetworkAvailable = true,
                callStatus = CallStatus.IDLE,
                connectionStatus = ConnectionStatus.CONNECTED,
                lastRegisteredMs = 200_150L,
                refreshForcedAtMs = 200_000L
            )
        )
        // Never restart during an active call.
        assertFalse(
            SipWatchdogPolicy.shouldRestartOnUnansweredRegister(
                isLoggedIn = true,
                isNetworkAvailable = true,
                callStatus = CallStatus.ACTIVE,
                connectionStatus = ConnectionStatus.CONNECTED,
                lastRegisteredMs = 100_000L,
                refreshForcedAtMs = 200_000L
            )
        )
    }
}
